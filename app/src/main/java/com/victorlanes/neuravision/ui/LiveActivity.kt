package com.victorlanes.neuravision.ui

import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.victorlanes.neuravision.R
import com.victorlanes.neuravision.data.DeviceStore
import com.victorlanes.neuravision.data.License
import com.victorlanes.neuravision.databinding.ActivityLiveBinding
import com.victorlanes.neuravision.model.Device
import com.victorlanes.neuravision.player.CameraTile
import com.victorlanes.neuravision.player.RecordingSearch
import com.victorlanes.neuravision.player.Rtsp
import com.victorlanes.neuravision.player.VlcEngine
import org.videolan.libvlc.LibVLC
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Tela de visualização (estilo app Intelbras):
 * - em cima, o mosaico das câmeras (ao vivo ou gravação);
 * - embaixo, a linha do tempo com as gravações:
 *     · mosaico → uma faixa por câmera visível, uma embaixo da outra;
 *     · toque numa câmera → ela fica selecionada e a linha do tempo mostra só as gravações dela.
 * - arraste a linha do tempo para trás → as câmeras passam a tocar a gravação daquele horário;
 *   botão "Ao vivo" (ou arrastar até agora) volta para o ao vivo.
 */
@SuppressLint("SetTextI18n")
class LiveActivity : BaseActivity() {

    private lateinit var b: ActivityLiveBinding
    private lateinit var device: Device
    private var libVlc: LibVLC? = null

    private var host = ""
    private var port = 554
    private var remote = false
    private var resolved = false

    private var layout = 4          // 1, 4 ou 9 câmeras por tela
    private var page = 0
    private var single: Int? = null // canal sozinho na área de vídeo (null = mosaico)
    private var selected: Int? = null // canal selecionado (linha do tempo só dele)
    private var hd = false
    private var fullscreen = false

    private val tiles = mutableListOf<CameraTile>()
    private lateinit var channels: List<Int>

    // ---- reprodução: ao vivo x gravação
    private var live = true
    private var paused = false
    private var anchorTime = 0L     // hora (da gravação) no último ponto de sincronia
    private var anchorClock = 0L    // relógio do celular nesse ponto
    private var running = false     // o vídeo já começou a tocar (o cursor anda)

    // ---- lista de gravações (por canal e dia)
    private var search: RecordingSearch? = null
    private val pool = Executors.newSingleThreadExecutor()
    private val cache = ConcurrentHashMap<String, List<RecordingSearch.Segment>>()
    private val cacheAt = ConcurrentHashMap<String, Long>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private var searchError: String? = null

    private val zooms = listOf(5L to "5 min", 30L to "30 min", 60L to "1 hora", 360L to "6 horas", 1440L to "24 horas")
    private var zoomIdx = 1

    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            tick()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLiveBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val d = intent.getStringExtra("id")?.let { DeviceStore(this).get(it) }
        if (d == null) {
            Toast.makeText(this, "Equipamento não encontrado", Toast.LENGTH_LONG).show()
            finish(); return
        }
        device = d
        channels = (0 until device.channels).map { device.startChannel + it }
        layout = if (device.channels <= 1) 1 else 4

        b.title.text = device.name
        b.back.setOnClickListener { handleBack() }
        b.btnLayout.setOnClickListener { cycleLayout() }
        b.btnPrev.setOnClickListener { if (single == null && page > 0) { page--; selected = null; render() } }
        b.btnNext.setOnClickListener { if (single == null && (page + 1) * layout < channels.size) { page++; selected = null; render() } }
        b.btnHd.setOnClickListener { hd = !hd; updateHdLabel(); render() }
        b.btnFull.setOnClickListener { setFullscreen(!fullscreen) }
        b.btnPlay.setOnClickListener { togglePause() }
        b.btnLive.setOnClickListener { goLive() }
        b.btnDownload.setOnClickListener { onDownloadClicked() }
        b.btnRecordings.setOnClickListener { openRecordings(single ?: selected ?: visibleChannels().firstOrNull() ?: device.startChannel) }
        b.chipZoom.setOnClickListener { cycleZoom() }
        b.chipDate.setOnClickListener { pickDate() }

        b.timeline.setSpan(zooms[zoomIdx].first * 60_000L)
        b.timeline.onScrubbing = { updateDateChip(it) }
        b.timeline.onScrubEnd = { t -> onTimelineReleased(t) }
        b.timeline.onSpanChanged = { span -> updateZoomChip(span); loadVisible() }

        b.videoBox.post { applyVideoSize() }
        updateHdLabel()
        updateLiveUi()

        libVlc = VlcEngine.create(this)
        resolveThenRender()
    }

    // ================================================================== conexão

    private fun resolveThenRender() {
        b.status.text = "Procurando o equipamento…"
        b.status.visibility = View.VISIBLE
        Thread {
            val r = Rtsp.resolve(device)
            runOnUiThread {
                if (r == null) {
                    b.status.text = "Nenhum endereço cadastrado."
                    return@runOnUiThread
                }
                host = r.first; port = r.second; remote = r.third; resolved = true
                b.addr.text = (if (remote) "Acesso externo · " else "Rede local · ") + host
                b.status.visibility = View.GONE
                search = RecordingSearch(host, device.httpPortFor(remote), device.user, device.pass)
                render()
            }
        }.start()
    }

    // ================================================================== área de vídeo

    private fun applyVideoSize() {
        val lp = b.videoBox.layoutParams as LinearLayout.LayoutParams
        if (fullscreen) {
            lp.height = 0; lp.weight = 1f
        } else {
            lp.height = b.root.width * 9 / 16; lp.weight = 0f
        }
        b.videoBox.layoutParams = lp
        b.panel.visibility = if (fullscreen) View.GONE else View.VISIBLE
        b.topBar.visibility = if (fullscreen) View.GONE else View.VISIBLE
        b.btnFull.setImageResource(if (fullscreen) R.drawable.ic_collapse else R.drawable.ic_expand)
    }

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        applyVideoSize()
    }

    private fun cycleLayout() {
        layout = when (layout) { 1 -> 4; 4 -> 9; else -> 1 }
        single = null
        selected = null
        page = 0
        render()
    }

    private fun updateHdLabel() {
        b.btnHd.text = if (hd) "HD" else "SD"
    }

    /** Canais que estão na área de vídeo agora. */
    private fun visibleChannels(): List<Int> {
        single?.let { return listOf(it) }
        return channels.drop(page * layout).take(layout)
    }

    private fun render() {
        if (!resolved) return
        if (!live) anchorTime = currentTime()   // continua a gravação de onde estava
        stopTiles()
        b.grid.removeAllViews()
        tiles.clear()
        running = false

        val engine = libVlc ?: return
        val one = single
        val list = visibleChannels()
        val cols = if (one != null) 1 else when (layout) { 1 -> 1; 4 -> 2; else -> 3 }
        b.grid.rowCount = cols
        b.grid.columnCount = cols
        for (ch in list) addTile(engine, ch, sub = if (one != null) !hd else true)

        val pages = (channels.size + layout - 1) / layout
        b.pageLabel.text = if (one != null) "Câm. $one" else "${page + 1}/$pages"
        b.btnPrev.alpha = if (one == null && page > 0) 1f else 0.3f
        b.btnNext.alpha = if (one == null && page + 1 < pages) 1f else 0.3f
        b.btnHd.alpha = if (one != null) 1f else 0.3f

        refreshSelection()
        updateLiveUi()
    }

    private fun addTile(engine: LibVLC, channel: Int, sub: Boolean) {
        val tile = CameraTile(this)
        val lp = GridLayout.LayoutParams().apply {
            width = 0; height = 0
            columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            rowSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            setMargins(1, 1, 1, 1)
        }
        tile.layoutParams = lp
        tile.onInfo = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        tile.proEnabled = { License.isPro(this) }
        tile.onProRequired = { feat -> ProGate.allowed(this, feat) }
        tile.onExpand = { toggleSingle(channel) }
        tile.onMenu = { showTileMenu(channel) }
        tile.onPlaying = { runOnUiThread { onVideoStarted() } }
        tile.setOnClickListener { onTileTapped(channel) }
        tile.setExpanded(single != null)
        b.grid.addView(tile)
        tiles.add(tile)
        startTile(engine, tile, channel, sub)
    }

    private fun startTile(engine: LibVLC, tile: CameraTile, channel: Int, sub: Boolean) {
        tile.onError = null
        if (live) {
            tile.errorText = "Sem sinal"
            val url = Rtsp.url(host, port, device.user, device.pass, channel, sub, device.path)
            tile.play(engine, url, channel, device.cameraName(channel), sub)
        } else {
            tile.errorText = "Sem gravação neste horário"
            val start = Date(anchorTime)
            val end = Date(anchorTime + 3 * 3_600_000L)
            // no mosaico pede a gravação na qualidade leve (substream); se o DVR não tiver, usa a principal
            val light = sub
            val url = Rtsp.playbackUrl(host, port, device.user, device.pass, channel, start, end,
                subtype = if (light) 1 else null)
            var retried = false
            tile.onError = {
                if (light && !retried && tile.isAttachedToWindow && !live) {
                    retried = true
                    val again = Rtsp.playbackUrl(host, port, device.user, device.pass, channel,
                        Date(currentTime()), end, subtype = null)
                    tile.post { tile.play(engine, again, channel, device.cameraName(channel), sub = false) }
                    true
                } else false
            }
            tile.play(engine, url, channel, device.cameraName(channel), sub = light)
        }
        if (paused) tile.postDelayed({ tile.pause() }, 1500)
    }

    /** Toque numa câmera: seleciona (linha do tempo só dela); tocar de novo volta para todas. */
    private fun onTileTapped(channel: Int) {
        selected = if (selected == channel && single == null) null else channel
        refreshSelection()
    }

    private fun refreshSelection() {
        val sel = single ?: selected
        for (t in tiles) {
            val on = sel != null && t.channel == sel && single == null
            t.highlight(on)
            t.showControls(t.channel == sel)
        }
        b.rowsLabel.text = if (sel != null) device.cameraName(sel) else
            (if (visibleChannels().size > 1) "Todas as câmeras da tela" else visibleChannels().firstOrNull()?.let { device.cameraName(it) } ?: "")
        updateRows()
        loadVisible()
    }

    private fun toggleSingle(channel: Int) {
        single = if (single == null) channel else null
        selected = single ?: channel
        render()
    }

    private fun showTileMenu(channel: Int) {
        val emTela = single != null
        val opcoes = arrayOf(
            "Ver gravações desta câmera",
            "Baixar trecho em MP4",
            "Meus downloads",
            if (emTela) "Voltar para o mosaico" else "Ver só esta câmera"
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(device.cameraName(channel))
            .setItems(opcoes) { _, i ->
                when (i) {
                    0 -> openRecordings(channel)
                    1 -> downloadFor(channel)
                    2 -> startActivity(android.content.Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_RECORDINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    3 -> toggleSingle(channel)
                }
            }
            .show()
    }

    private fun openRecordings(channel: Int) {
        val i = android.content.Intent(this, RecordingsBrowserActivity::class.java)
            .putExtra("id", device.id).putExtra("channel", channel)
        if (!live) i.putExtra("time", currentTime())
        startActivity(i)
    }

    /** Baixar: na gravação começa no ponto que está passando; ao vivo, sugere os últimos 5 minutos. */
    private fun downloadFor(channel: Int) {
        val start = if (live) System.currentTimeMillis() - 5 * 60_000L else currentTime()
        DownloadSheet.show(this, device, channel, start)
    }

    private fun onDownloadClicked() {
        val sel = single ?: selected
        if (sel != null) { downloadFor(sel); return }
        val chans = visibleChannels()
        if (chans.size == 1) { downloadFor(chans[0]); return }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Baixar de qual câmera?")
            .setItems(chans.map { device.cameraName(it) }.toTypedArray()) { _, i -> downloadFor(chans[i]) }
            .show()
    }

    private fun stopTiles() {
        for (t in tiles) t.stop()
    }

    // ================================================================== ao vivo x gravação

    private fun currentTime(): Long =
        if (live) System.currentTimeMillis()
        else if (running && !paused) anchorTime + (SystemClock.elapsedRealtime() - anchorClock)
        else anchorTime

    private fun onVideoStarted() {
        if (live) return
        if (!running) {
            anchorClock = SystemClock.elapsedRealtime()
            running = true
        }
    }

    private fun onTimelineReleased(t: Long) {
        val now = System.currentTimeMillis()
        if (t >= now - 15_000) { goLive(); return }
        if (!ProGate.allowed(this, "Ver gravações pela linha do tempo")) {
            b.timeline.showTime(currentTime())
            return
        }
        startPlayback(t)
    }

    private fun startPlayback(t: Long) {
        live = false
        paused = false
        anchorTime = t
        running = false
        updateLiveUi()
        render()
        b.timeline.showTime(t)
    }

    private fun goLive() {
        if (live && !paused) { b.timeline.showTime(System.currentTimeMillis()); return }
        live = true
        paused = false
        running = false
        updateLiveUi()
        render()
        b.timeline.showTime(System.currentTimeMillis())
    }

    private fun togglePause() {
        if (!paused) {
            anchorTime = currentTime()
            paused = true
            for (t in tiles) t.pause()
        } else {
            paused = false
            anchorClock = SystemClock.elapsedRealtime()
            for (t in tiles) t.resume()
        }
        updateLiveUi()
    }

    private fun updateLiveUi() {
        b.btnPlay.setImageResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
        b.btnPlay.contentDescription = if (paused) "Continuar" else "Pausar"
        if (live) {
            b.btnLive.setBackgroundResource(R.drawable.live_on)
            b.btnLive.setTextColor(0xFF2FBF71.toInt())
            b.btnLive.text = "● Ao vivo"
            b.modeBadge.visibility = View.GONE
        } else {
            b.btnLive.setBackgroundResource(R.drawable.live_off)
            b.btnLive.setTextColor(0xFFE6EDF4.toInt())
            b.btnLive.text = "Ir para ao vivo"
            b.modeBadge.visibility = View.VISIBLE
        }
    }

    /** Roda a cada segundo: anda o cursor e recarrega a lista de hoje de tempos em tempos. */
    private fun tick() {
        val t = currentTime()
        if (!b.timeline.userTouching) {
            b.timeline.showTime(t)
            updateDateChip(t)
        }
        if (!live) {
            val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
            b.modeBadge.text = "GRAVAÇÃO · ${fmt.format(Date(t))}"
        }
        b.timeline.invalidate()
        loadVisible()
    }

    // ================================================================== linha do tempo

    private fun cycleZoom() {
        zoomIdx = (zoomIdx + 1) % zooms.size
        b.timeline.setSpan(zooms[zoomIdx].first * 60_000L)
        b.chipZoom.text = zooms[zoomIdx].second
        loadVisible()
    }

    private fun updateZoomChip(span: Long) {
        val mins = span / 60_000.0
        val i = zooms.indices.minByOrNull { kotlin.math.abs(zooms[it].first - mins) } ?: zoomIdx
        zoomIdx = i
        b.chipZoom.text = if (mins < 60) "${mins.toInt()} min" else
            String.format(Locale.getDefault(), "%.1f h", mins / 60).replace(",0", "").replace(".0", "")
    }

    private fun updateDateChip(t: Long) {
        val today = dayStart(System.currentTimeMillis())
        val day = dayStart(t)
        b.chipDate.text = when (day) {
            today -> "Hoje"
            today - 86_400_000L -> "Ontem"
            else -> SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date(t))
        }
    }

    private fun pickDate() {
        val cal = Calendar.getInstance().apply { timeInMillis = currentTime() }
        val dlg = DatePickerDialog(this, { _, y, m, d ->
            val c = Calendar.getInstance().apply {
                timeInMillis = currentTime()
                set(Calendar.YEAR, y); set(Calendar.MONTH, m); set(Calendar.DAY_OF_MONTH, d)
            }
            val t = minOf(c.timeInMillis, System.currentTimeMillis())
            updateDateChip(t)
            onTimelineReleased(t)
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
        dlg.datePicker.maxDate = System.currentTimeMillis()
        dlg.show()
    }

    /** Canais que aparecem na linha do tempo: a câmera selecionada, ou todas as da tela. */
    private fun timelineChannels(): List<Int> {
        val sel = single ?: selected
        return if (sel != null) listOf(sel) else visibleChannels()
    }

    private fun dayStart(t: Long): Long = Calendar.getInstance().apply {
        timeInMillis = t
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun daysInView(): List<Long> {
        val (from, to) = b.timeline.visibleRange()
        val out = mutableListOf<Long>()
        var d = dayStart(from)
        val last = dayStart(minOf(to, System.currentTimeMillis()))
        while (d <= last && out.size < 3) { out.add(d); d = dayStart(d + 26 * 3_600_000L) }
        return out
    }

    private fun key(ch: Int, day: Long) = "$ch|$day"

    private fun updateRows() {
        val days = daysInView()
        b.timeline.rows = timelineChannels().map { ch ->
            val segs = days.flatMap { cache[key(ch, it)] ?: emptyList() }
            val loading = days.any { pending.contains(key(ch, it)) }
            TimelineView.Row("C$ch", segs, loading)
        }
        val rows = b.timeline.rows
        val allLoaded = rows.isNotEmpty() && rows.none { it.loading } &&
            timelineChannels().all { ch -> days.all { cacheAt.containsKey(key(ch, it)) } }
        val msg = searchError ?: if (allLoaded && rows.all { it.segments.isEmpty() })
            "O DVR não informou gravações neste dia para estas câmeras." else null
        if (msg != null) {
            b.tlInfo.text = msg
            b.tlInfo.visibility = View.VISIBLE
        } else b.tlInfo.visibility = View.GONE
    }

    /** Busca no DVR (em segundo plano) as gravações dos dias/câmeras que estão na tela. */
    private fun loadVisible() {
        val s = search ?: return
        val today = dayStart(System.currentTimeMillis())
        val now = System.currentTimeMillis()
        for (ch in timelineChannels()) for (day in daysInView()) {
            val k = key(ch, day)
            val at = cacheAt[k]
            val stale = at == null || (day == today && now - at > 120_000)
            if (!stale || pending.contains(k)) continue
            pending.add(k)
            pool.execute {
                try {
                    val segs = s.find(ch, day, minOf(day + 86_400_000L - 1000, System.currentTimeMillis()))
                    cache[k] = segs
                    searchError = null
                } catch (e: com.victorlanes.neuravision.player.DahuaHttp.AuthException) {
                    searchError = "O DVR recusou usuário/senha ao buscar as gravações."
                } catch (e: Exception) {
                    val why = when (e) {
                        is java.net.SocketTimeoutException, is java.net.ConnectException ->
                            "a porta HTTP ${device.httpPortFor(remote)} não respondeu" +
                                (if (remote) " (redirecione essa porta no roteador)" else "")
                        else -> e.message ?: e.javaClass.simpleName
                    }
                    searchError = "Não consegui ler a lista de gravações: $why. " +
                        "Arrastar a linha do tempo ainda toca a gravação."
                } finally {
                    cacheAt[k] = System.currentTimeMillis()
                    pending.remove(k)
                    runOnUiThread { if (!isDestroyed) updateRows() }
                }
            }
        }
        updateRows()
    }

    // ================================================================== ciclo de vida

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // celular deitado = só as câmeras, ocupando a tela toda
        fullscreen = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        b.videoBox.post { applyVideoSize() }
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacks(ticker)
        if (!live) anchorTime = currentTime()
        stopTiles()
        tiles.clear()
        b.grid.removeAllViews()
    }

    override fun onStart() {
        super.onStart()
        ui.removeCallbacks(ticker)
        ui.post(ticker)
        if (resolved && tiles.isEmpty()) render()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        when {
            fullscreen -> setFullscreen(false)
            single != null -> { single = null; render() }
            else -> finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacks(ticker)
        pool.shutdownNow()
        stopTiles()
        libVlc?.release()
        libVlc = null
    }
}
