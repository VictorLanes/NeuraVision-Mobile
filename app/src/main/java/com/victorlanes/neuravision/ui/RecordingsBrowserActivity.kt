package com.victorlanes.neuravision.ui

import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.victorlanes.neuravision.R
import com.victorlanes.neuravision.data.DeviceStore
import com.victorlanes.neuravision.databinding.ActivityRecordingsBrowserBinding
import com.victorlanes.neuravision.model.Device
import com.victorlanes.neuravision.player.DahuaHttp
import com.victorlanes.neuravision.player.RecordingSearch
import com.victorlanes.neuravision.player.RecordingSearch.Segment
import com.victorlanes.neuravision.player.Rtsp
import com.victorlanes.neuravision.player.VlcEngine
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Gravações de um equipamento: escolhe câmera e dia, vê os trechos gravados (lista + linha do tempo),
 * assiste com barra de busca e baixa qualquer trecho em MP4.
 */
@SuppressLint("SetTextI18n", "NotifyDataSetChanged")
class RecordingsBrowserActivity : BaseActivity() {

    private lateinit var b: ActivityRecordingsBrowserBinding
    private lateinit var device: Device
    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null

    private var host = ""
    private var rtspPort = 554
    private var remote = false
    private var search: RecordingSearch? = null
    private val io = Executors.newSingleThreadExecutor()
    private val releaser = Executors.newCachedThreadPool()

    private var channel = 1
    private var day = startOfDay(System.currentTimeMillis())
    private var segments: List<Segment> = emptyList()
    private var onlyMotion = false
    private var loadToken = 0

    // reprodução
    private var current: Segment? = null
    private var anchorTime = 0L
    private var anchorClock = 0L
    private var running = false
    private var paused = false
    private var seeking = false
    private var fullscreen = false

    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { tick(); ui.postDelayed(this, 500) }
    }
    private val hideControls = Runnable { if (player != null && !paused && !seeking) b.controls.visibility = View.GONE }

    private val fmtH = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val fmtHms = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityRecordingsBrowserBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val d = intent.getStringExtra("id")?.let { DeviceStore(this).get(it) }
        if (d == null) { Toast.makeText(this, "Equipamento não encontrado", Toast.LENGTH_LONG).show(); finish(); return }
        device = d
        channel = intent.getIntExtra("channel", device.startChannel)
        val startAt = intent.getLongExtra("time", 0L)
        if (startAt > 0) day = startOfDay(startAt)

        b.title.text = "Gravações"
        b.subtitle.text = device.name
        b.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        b.btnLive.setOnClickListener {
            startActivity(Intent(this, LiveActivity::class.java).putExtra("id", device.id)); finish()
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (fullscreen) setFullscreen(false) else finish() }
        })

        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = SegAdapter()

        b.timeline.setSpan(24 * 3_600_000L)
        b.timeline.onScrubEnd = { t -> playAt(t) }

        b.onlyMotion.setOnCheckedChangeListener { _, on -> onlyMotion = on; renderSegments() }
        b.btnCalendar.setOnClickListener { pickDate() }

        b.btnPlay.setOnClickListener { togglePause() }
        b.btnFull.setOnClickListener { setFullscreen(!fullscreen) }
        b.btnDl.setOnClickListener {
            val seg = current ?: return@setOnClickListener
            DownloadSheet.show(this, device, channel, currentTime(), maxEnd = seg.end)
        }
        b.playerBox.setOnClickListener {
            if (player == null) { if (current != null) playAt(anchorTime); return@setOnClickListener }
            if (b.controls.visibility == View.VISIBLE) b.controls.visibility = View.GONE else showControls()
        }
        b.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                val seg = current ?: return
                if (fromUser) b.posLabel.text = fmtHms.format(Date(seg.start + p * 1000L))
            }
            override fun onStartTrackingTouch(s: SeekBar) { seeking = true; ui.removeCallbacks(hideControls) }
            override fun onStopTrackingTouch(s: SeekBar) {
                seeking = false
                val seg = current ?: return
                playAt(seg.start + s.progress * 1000L)
            }
        })

        buildCameraChips()
        buildDayChips()
        b.playerBox.post { applyPlayerSize() }

        libVlc = VlcEngine.create(this)
        showMessage(null, loading = true)
        Thread {
            val r = Rtsp.resolve(device)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (r == null) { showMessage("Equipamento sem endereço cadastrado.", false); return@runOnUiThread }
                host = r.first; rtspPort = r.second; remote = r.third
                b.subtitle.text = device.name + if (remote) " · acesso externo" else " · rede local"
                search = RecordingSearch(host, device.httpPortFor(remote), device.user, device.pass)
                loadDay()
                if (startAt > 0) playAt(startAt)
            }
        }.start()
    }

    override fun onStart() { super.onStart(); ui.post(ticker) }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacks(ticker)
        if (player != null) {
            anchorTime = currentTime(); stopPlayer(); paused = true; updatePlayIcon()
            b.placeholder.visibility = View.VISIBLE
            b.playerMsg.text = "Pausado. Toque para continuar."
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopPlayer()
        io.shutdownNow()
        libVlc?.release(); libVlc = null
    }

    // ============================================================ câmeras e dias

    private fun chip(text: String) = Chip(this, null, com.google.android.material.R.attr.chipStyle).apply {
        this.text = text
        isCheckable = true
        isCheckedIconVisible = false
        setChipBackgroundColorResource(R.color.chip_bg)
        setTextColor(ContextCompat.getColorStateList(this@RecordingsBrowserActivity, R.color.nav_item))
        chipStrokeWidth = 0f
    }

    private fun buildCameraChips() {
        b.cameras.removeAllViews()
        for (ch in device.channelList()) {
            val c = chip(device.cameraName(ch))
            c.isChecked = ch == channel
            c.setOnClickListener {
                if (channel != ch) { channel = ch; stopPlayer(); resetPlayerUi(); loadDay() }
                c.isChecked = true
            }
            b.cameras.addView(c)
        }
    }

    private fun buildDayChips() {
        b.days.removeAllViews()
        val today = startOfDay(System.currentTimeMillis())
        val f = SimpleDateFormat("EEE dd/MM", Locale("pt", "BR"))
        val list = (0 until 14).map { today - it * 86_400_000L }.toMutableList()
        if (day !in list.map { startOfDay(it) }) list.add(day)
        for (t in list) {
            val d0 = startOfDay(t)
            val label = when (d0) {
                today -> "Hoje"
                startOfDay(today - 3_600_000L) -> "Ontem"
                else -> f.format(Date(d0)).replaceFirstChar { it.uppercase() }
            }
            val c = chip(label)
            c.isChecked = d0 == day
            c.setOnClickListener {
                if (day != d0) { day = d0; stopPlayer(); resetPlayerUi(); loadDay() }
                c.isChecked = true
            }
            b.days.addView(c)
        }
    }

    private fun pickDate() {
        val cal = Calendar.getInstance().apply { timeInMillis = day }
        DatePickerDialog(this, { _, y, m, d ->
            val c = Calendar.getInstance().apply { set(y, m, d, 0, 0, 0); set(Calendar.MILLISECOND, 0) }
            day = c.timeInMillis
            buildDayChips()
            stopPlayer(); resetPlayerUi(); loadDay()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).apply {
            datePicker.maxDate = System.currentTimeMillis()
        }.show()
    }

    // ============================================================ busca no DVR

    private fun loadDay() {
        val s = search ?: return
        val token = ++loadToken
        segments = emptyList()
        renderSegments()
        showMessage(null, loading = true)
        b.timeline.showTime(day + 12 * 3_600_000L)
        val ch = channel
        val from = day
        val to = minOf(day + 86_400_000L - 1000, System.currentTimeMillis())
        io.execute {
            val result: Result<List<Segment>> = try { Result.success(s.find(ch, from, to)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                if (isDestroyed || token != loadToken) return@runOnUiThread
                result.onSuccess { list ->
                    segments = list
                    renderSegments()
                    if (list.isNotEmpty() && player == null) b.timeline.showTime(list.last().start)
                }.onFailure { e ->
                    segments = emptyList()
                    renderSegments()
                    val why = when (e) {
                        is DahuaHttp.AuthException -> "O DVR recusou o usuário/senha."
                        is java.net.SocketTimeoutException, is java.net.ConnectException ->
                            "A porta HTTP ${device.httpPortFor(remote)} do DVR não respondeu" +
                                (if (remote) ". Redirecione essa porta no roteador para ver as gravações de fora." else ".")
                        else -> "Não consegui ler as gravações: ${e.message ?: e.javaClass.simpleName}"
                    }
                    showMessage(why + "\n\nVocê ainda pode tocar na linha do tempo acima para tentar assistir um horário.", false)
                }
            }
        }
    }

    private fun visibleSegments() = if (onlyMotion) segments.filter { it.event } else segments

    private fun renderSegments() {
        val list = visibleSegments()
        b.list.adapter?.notifyDataSetChanged()
        b.timeline.rows = listOf(TimelineView.Row("C$channel", segments))
        val total = segments.sumOf { it.duration }
        val motion = segments.count { it.event }
        b.summary.text = if (segments.isEmpty()) "" else
            "${segments.size} trecho(s) · ${fmtTotal(total)} gravados" + if (motion > 0) " · $motion com movimento" else ""
        if (segments.isNotEmpty() && list.isEmpty()) showMessage("Nenhuma gravação por movimento neste dia.", false)
        else if (segments.isEmpty()) showMessage("Nenhuma gravação nesta câmera neste dia.", false)
        else showMessage(null, false)
    }

    private fun showMessage(text: String?, loading: Boolean) {
        b.loading.visibility = if (loading) View.VISIBLE else View.GONE
        b.message.visibility = if (text != null && !loading) View.VISIBLE else View.GONE
        if (text != null) b.message.text = text
    }

    private fun fmtTotal(ms: Long): String {
        val m = ms / 60_000
        return if (m >= 60) "${m / 60}h${String.format(Locale.US, "%02d", m % 60)}" else "$m min"
    }

    // ============================================================ player

    /** Toca a gravação a partir de [t] (no trecho que contém t, ou no próximo). */
    private fun playAt(t: Long) {
        val engine = libVlc ?: return
        if (host.isBlank()) return
        val seg = segments.firstOrNull { t >= it.start && t < it.end }
            ?: segments.firstOrNull { it.start > t }
            ?: Segment(t, minOf(t + 3_600_000L, System.currentTimeMillis()), false)   // sem lista: tenta mesmo assim
        val at = maxOf(t, seg.start)
        current = seg
        stopPlayer()

        anchorTime = at
        running = false
        paused = false
        b.placeholder.visibility = View.VISIBLE
        b.playerMsg.text = "Carregando gravação de ${fmtHms.format(Date(at))}…"
        b.clock.visibility = View.VISIBLE
        b.seek.max = ((seg.end - seg.start) / 1000).toInt().coerceAtLeast(1)
        b.endLabel.text = fmtH.format(Date(seg.end))
        updatePlayIcon()
        showControls()

        val end = minOf(maxOf(seg.end, at + 60_000L), System.currentTimeMillis())
        val url = Rtsp.playbackUrl(host, rtspPort, device.user, device.pass, channel, Date(at), Date(end))
        val mp = MediaPlayer(engine)
        player = mp
        mp.attachViews(b.videoLayout, null, false, false)
        mp.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
        val media = Media(engine, Uri.parse(url))
        media.addOption(":network-caching=1500")
        media.addOption(":rtsp-tcp")
        mp.media = media
        media.release()
        mp.setEventListener { ev ->
            if (player !== mp) return@setEventListener
            when (ev.type) {
                MediaPlayer.Event.Playing -> {
                    b.placeholder.visibility = View.GONE
                    if (!running) { running = true; anchorClock = SystemClock.elapsedRealtime() }
                }
                MediaPlayer.Event.EncounteredError -> {
                    b.placeholder.visibility = View.VISIBLE
                    b.playerMsg.text = "O DVR não entregou a gravação deste horário."
                    running = false
                }
                MediaPlayer.Event.EndReached -> {
                    running = false
                    anchorTime = seg.end
                    // continua no próximo trecho, se houver
                    val next = segments.firstOrNull { it.start >= seg.end }
                    if (next != null) ui.post { playAt(next.start) }
                    else { b.placeholder.visibility = View.VISIBLE; b.playerMsg.text = "Fim das gravações deste dia." }
                }
            }
        }
        mp.play()
        b.list.adapter?.notifyDataSetChanged()
    }

    private fun currentTime(): Long =
        if (running && !paused) anchorTime + (SystemClock.elapsedRealtime() - anchorClock) else anchorTime

    private fun togglePause() {
        val mp = player
        if (mp == null) {                       // voltou para a tela: retoma de onde parou
            if (current != null) playAt(anchorTime)
            return
        }
        if (!paused) {
            anchorTime = currentTime()
            paused = true
            try { mp.pause() } catch (e: Exception) {}
        } else {
            paused = false
            anchorClock = SystemClock.elapsedRealtime()
            try { mp.play() } catch (e: Exception) {}
        }
        updatePlayIcon()
        showControls()
    }

    private fun updatePlayIcon() {
        b.btnPlay.setImageResource(if (paused || player == null) R.drawable.ic_play else R.drawable.ic_pause)
    }

    private fun showControls() {
        b.controls.visibility = View.VISIBLE
        ui.removeCallbacks(hideControls)
        ui.postDelayed(hideControls, 4000)
    }

    private fun tick() {
        val seg = current ?: return
        val t = currentTime()
        b.clock.text = SimpleDateFormat("dd/MM/yyyy  HH:mm:ss", Locale.getDefault()).format(Date(t))
        if (!seeking) {
            b.seek.progress = ((t - seg.start) / 1000).toInt()
            b.posLabel.text = fmtHms.format(Date(t))
        }
        if (!b.timeline.userTouching) b.timeline.showTime(t)
    }

    private fun stopPlayer() {
        val mp = player ?: return
        player = null
        running = false
        try { mp.setEventListener(null); mp.detachViews() } catch (e: Exception) {}
        releaser.execute {
            try { mp.stop() } catch (e: Throwable) {}
            try { mp.release() } catch (e: Throwable) {}
        }
    }

    private fun resetPlayerUi() {
        current = null
        b.controls.visibility = View.GONE
        b.clock.visibility = View.GONE
        b.placeholder.visibility = View.VISIBLE
        b.playerMsg.text = "Escolha um trecho abaixo para assistir"
        updatePlayIcon()
    }

    // ============================================================ tela cheia

    private fun applyPlayerSize() {
        val lp = b.playerBox.layoutParams as LinearLayout.LayoutParams
        if (fullscreen) { lp.height = 0; lp.weight = 1f } else { lp.height = b.root.width * 9 / 16; lp.weight = 0f }
        b.playerBox.layoutParams = lp
        b.below.visibility = if (fullscreen) View.GONE else View.VISIBLE
        b.topBar.visibility = if (fullscreen) View.GONE else View.VISIBLE
        b.btnFull.setImageResource(if (fullscreen) R.drawable.ic_collapse else R.drawable.ic_expand)
    }

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                               else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        b.root.post { applyPlayerSize() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fullscreen = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        b.root.post { applyPlayerSize() }
    }

    // ============================================================ lista de trechos

    private inner class SegAdapter : RecyclerView.Adapter<SegAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val row: View = v.findViewById(R.id.row)
            val bar: View = v.findViewById(R.id.bar)
            val range: TextView = v.findViewById(R.id.range)
            val info: TextView = v.findViewById(R.id.info)
            val play: View = v.findViewById(R.id.play)
            val dl: View = v.findViewById(R.id.download)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_segment, parent, false))

        override fun getItemCount() = visibleSegments().size

        override fun onBindViewHolder(h: VH, position: Int) {
            // mais recentes primeiro
            val list = visibleSegments()
            val s = list[list.size - 1 - position]
            h.range.text = "${fmtH.format(Date(s.start))} – ${fmtH.format(Date(s.end))}"
            h.info.text = "${fmtTotal(s.duration)} · " + if (s.event) "movimento / alarme" else "gravação contínua"
            val color = ContextCompat.getColor(h.itemView.context, if (s.event) R.color.warn else R.color.ok)
            h.bar.backgroundTintList = ColorStateList.valueOf(color)
            val playing = current == s
            h.row.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(h.itemView.context,
                if (playing) R.color.card2 else R.color.card))
            h.range.setTextColor(ContextCompat.getColor(h.itemView.context, if (playing) R.color.accent else R.color.text))
            h.row.setOnClickListener { playAt(s.start) }
            h.play.setOnClickListener { playAt(s.start) }
            h.dl.setOnClickListener {
                DownloadSheet.show(this@RecordingsBrowserActivity, device, channel, s.start, maxEnd = s.end,
                    suggestedMinutes = minOf(60L, maxOf(1L, s.duration / 60_000)).let { m ->
                        listOf(1L, 5L, 10L, 15L, 30L, 60L).lastOrNull { it <= m } ?: 1L
                    })
            }
        }
    }

    private fun startOfDay(t: Long): Long = Calendar.getInstance().apply {
        timeInMillis = t
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}
