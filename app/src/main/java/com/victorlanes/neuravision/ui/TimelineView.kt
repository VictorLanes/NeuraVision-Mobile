package com.victorlanes.neuravision.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import com.victorlanes.neuravision.player.RecordingSearch.Segment
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Linha do tempo das gravações (estilo app Intelbras):
 * - o cursor fica fixo no centro; arraste para voltar/avançar no tempo; pinça para dar zoom;
 * - uma faixa por câmera (mosaico) ou uma faixa só (câmera selecionada);
 * - verde = gravação contínua, laranja = gravação por movimento/alarme.
 */
class TimelineView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Row(val label: String, val segments: List<Segment>, val loading: Boolean = false)

    /** Chamado enquanto o usuário arrasta (para mostrar a hora). */
    var onScrubbing: ((Long) -> Unit)? = null
    /** Chamado quando o usuário solta a linha do tempo numa hora. */
    var onScrubEnd: ((Long) -> Unit)? = null
    /** Chamado quando o zoom muda (pinça). */
    var onSpanChanged: ((Long) -> Unit)? = null

    var rows: List<Row> = emptyList()
        set(v) { field = v; invalidate() }

    /** Hora no cursor (centro), em ms. */
    var cursor: Long = System.currentTimeMillis()
        private set

    /** Quanto tempo cabe na largura da faixa (ms). */
    var spanMs: Long = 30 * 60_000L
        private set

    var userTouching = false
        private set

    private val dp = resources.displayMetrics.density
    private val labelW = 34 * dp
    private val axisH = 22 * dp
    private val topH = 18 * dp

    private val pBg = Paint().apply { color = 0xFF101A24.toInt() }
    private val pRowBg = Paint().apply { color = 0xFF16212E.toInt() }
    private val pFuture = Paint().apply { color = 0x33000000 }
    private val pRec = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2FBF71.toInt() }
    private val pEvent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF5A623.toInt() }
    private val pTick = Paint().apply { color = 0xFF3A4C5E.toInt(); strokeWidth = 1 * dp }
    private val pTickTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8AA0B6.toInt(); textSize = 10 * dp; textAlign = Paint.Align.CENTER
    }
    private val pLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6EDF4.toInt(); textSize = 10 * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val pCursor = Paint().apply { color = 0xFF17B0E8.toInt(); strokeWidth = 2 * dp }
    private val pCursorTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF17B0E8.toInt(); textSize = 11 * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val pLoading = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF5D7186.toInt(); textSize = 9 * dp; textAlign = Paint.Align.LEFT
    }

    private val rect = RectF()
    private val fmtCursor = SimpleDateFormat("HH:mm:ss  dd/MM/yyyy", Locale.getDefault())
    private val fmtHm = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val fmtHms = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val fmtDay = SimpleDateFormat("dd/MM", Locale.getDefault())

    private val scroller = OverScroller(context)
    private var flingLastX = 0
    private var flinging = false

    private val minSpan = 60_000L
    private val maxSpan = 24 * 3_600_000L

    // ------------------------------------------------------------------ API

    fun showTime(t: Long) {
        if (userTouching || flinging) return
        cursor = min(t, System.currentTimeMillis())
        invalidate()
    }

    fun setSpan(ms: Long) {
        spanMs = ms.coerceIn(minSpan, maxSpan)
        invalidate()
    }

    /** Intervalo de tempo visível na tela (ms). */
    fun visibleRange(): Pair<Long, Long> = Pair(cursor - spanMs / 2, cursor + spanMs / 2)

    // ------------------------------------------------------------------ desenho

    private fun trackW() = max(1f, width - labelW)
    private fun msPerPx() = spanMs / trackW()
    private fun xOf(t: Long): Float = labelW + trackW() / 2f + (t - cursor) / msPerPx()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRect(0f, 0f, w, h, pBg)

        val now = System.currentTimeMillis()
        val (from, to) = visibleRange()
        val rowsTop = topH
        val rowsBottom = h - axisH

        // faixas
        val n = max(1, rows.size)
        val gap = 3 * dp
        val rowH = min(34 * dp, (rowsBottom - rowsTop - gap * (n - 1)) / n)
        val totalH = rowH * n + gap * (n - 1)
        var y = rowsTop + max(0f, (rowsBottom - rowsTop - totalH) / 2f)

        for (row in rows) {
            rect.set(labelW, y, w, y + rowH)
            c.drawRect(rect, pRowBg)
            c.drawText(row.label, labelW / 2f, y + rowH / 2f + pLabel.textSize / 3f, pLabel)
            for (s in row.segments) {
                if (s.end < from || s.start > to) continue
                val x1 = max(labelW, xOf(s.start))
                val x2 = min(w, max(xOf(s.end), x1 + 1.5f * dp))
                rect.set(x1, y + rowH * 0.18f, x2, y + rowH * 0.82f)
                c.drawRect(rect, if (s.event) pEvent else pRec)
            }
            if (row.loading) c.drawText("carregando…", labelW + 4 * dp, y + rowH / 2f + 3 * dp, pLoading)
            y += rowH + gap
        }

        // futuro (depois de agora) escurecido
        val xNow = xOf(now)
        if (xNow < w) c.drawRect(max(labelW, xNow), rowsTop, w, rowsBottom, pFuture)

        // eixo de horas
        val step = tickStep()
        val cal = Calendar.getInstance()
        var t = (from / step) * step
        // alinhar a hora local (fuso) quando o passo é de horas
        cal.timeInMillis = t
        val off = cal.get(Calendar.ZONE_OFFSET) + cal.get(Calendar.DST_OFFSET)
        t = ((from + off) / step) * step - off
        while (t <= to + step) {
            val x = xOf(t)
            if (x >= labelW) {
                c.drawLine(x, rowsBottom, x, rowsBottom + 4 * dp, pTick)
                cal.timeInMillis = t
                val midnight = cal.get(Calendar.HOUR_OF_DAY) == 0 && cal.get(Calendar.MINUTE) == 0 &&
                    cal.get(Calendar.SECOND) == 0
                val txt = when {
                    midnight && step >= 3_600_000L -> fmtDay.format(t)
                    step < 60_000L -> fmtHms.format(t)
                    else -> fmtHm.format(t)
                }
                c.drawText(txt, x, h - 6 * dp, pTickTxt)
            }
            t += step
        }

        // cursor
        val xc = labelW + trackW() / 2f
        c.drawLine(xc, rowsTop - 2 * dp, xc, rowsBottom + 2 * dp, pCursor)
        c.drawText(fmtCursor.format(cursor), xc, topH - 5 * dp, pCursorTxt)
    }

    private fun tickStep(): Long {
        val steps = longArrayOf(
            10_000, 30_000, 60_000, 5 * 60_000L, 10 * 60_000L, 30 * 60_000L,
            3_600_000L, 2 * 3_600_000L, 3 * 3_600_000L, 6 * 3_600_000L
        )
        val minPx = 64 * dp
        for (s in steps) if (s / msPerPx() >= minPx) return s
        return steps.last()
    }

    // ------------------------------------------------------------------ toque

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            if (!scroller.isFinished) scroller.forceFinished(true)
            flinging = false
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaler.isInProgress || scaled) return true
            moveBy((dx * msPerPx()).roundToLong())
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaled) return true
            flinging = true
            flingLastX = 0
            scroller.fling(0, 0, -vx.toInt(), 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2, 0, 0)
            postInvalidateOnAnimation()
            return true
        }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            scaled = true
            if (d.scaleFactor > 0f) {
                spanMs = (spanMs / d.scaleFactor).toLong().coerceIn(minSpan, maxSpan)
                onSpanChanged?.invoke(spanMs)
                invalidate()
            }
            return true
        }
    })

    private fun moveBy(deltaMs: Long) {
        cursor = min(cursor + deltaMs, System.currentTimeMillis())
        onScrubbing?.invoke(cursor)
        invalidate()
    }

    override fun computeScroll() {
        if (!flinging) return
        if (scroller.computeScrollOffset()) {
            val x = scroller.currX
            moveBy(((x - flingLastX) * msPerPx()).roundToLong())
            flingLastX = x
            if (cursor >= System.currentTimeMillis()) scroller.forceFinished(true)
            postInvalidateOnAnimation()
        } else {
            flinging = false
            onScrubEnd?.invoke(cursor)
        }
    }

    private var downX = 0f
    private var moved = false
    private var scaled = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { userTouching = true; downX = e.x; moved = false; scaled = false }
            MotionEvent.ACTION_MOVE -> if (abs(e.x - downX) > 6 * dp || scaler.isInProgress) moved = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                userTouching = false
                if (scaled) { /* só zoom: não muda a reprodução */ }
                else if (!flinging && moved) onScrubEnd?.invoke(cursor)
                else if (!flinging && !moved && e.actionMasked == MotionEvent.ACTION_UP) {
                    // toque simples: pula para a hora tocada
                    val x = e.x
                    if (x > labelW) {
                        val t = cursor + ((x - (labelW + trackW() / 2f)) * msPerPx()).roundToLong()
                        cursor = min(t, System.currentTimeMillis())
                        invalidate()
                        onScrubEnd?.invoke(cursor)
                    }
                }
            }
        }
        return true
    }
}
