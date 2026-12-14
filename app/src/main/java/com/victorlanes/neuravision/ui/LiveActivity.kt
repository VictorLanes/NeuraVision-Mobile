package com.victorlanes.neuravision.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.victorlanes.neuravision.R
import com.victorlanes.neuravision.data.DeviceStore
import com.victorlanes.neuravision.data.License
import com.victorlanes.neuravision.databinding.ActivityLiveBinding
import com.victorlanes.neuravision.model.Device
import com.victorlanes.neuravision.player.CameraTile
import com.victorlanes.neuravision.player.Rtsp
import com.victorlanes.neuravision.player.VlcEngine
import org.videolan.libvlc.LibVLC

/**
 * Visualização ao vivo:
 * - em cima, o mosaico das câmeras (1 / 4 / 9 por tela, páginas, SD/HD, tela cheia);
 * - embaixo, ações rápidas (foto, gravar, gravações, baixar MP4) e a lista de câmeras do equipamento.
 * As gravações do DVR ficam na tela própria (RecordingsBrowserActivity).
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
    private var single: Int? = null   // canal sozinho na área de vídeo (null = mosaico)
    private var selected: Int? = null // canal selecionado (alvo das ações rápidas)
    private var hd = false
    private var fullscreen = false

    private val tiles = mutableListOf<CameraTile>()
    private lateinit var channels: List<Int>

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
        channels = device.channelList()
        layout = if (device.channels <= 1) 1 else 4

        b.title.text = device.name
        b.back.setOnClickListener { handleBack() }
        b.btnLayout.setOnClickListener { cycleLayout() }
        b.btnPrev.setOnClickListener { if (single == null && page > 0) { page--; render() } }
        b.btnNext.setOnClickListener { if (single == null && (page + 1) * layout < channels.size) { page++; render() } }
        b.btnHd.setOnClickListener { hd = !hd; b.btnHd.text = if (hd) "HD" else "SD"; render() }
        b.btnFull.setOnClickListener { setFullscreen(!fullscreen) }

        b.actSnap.setOnClickListener { withTarget("tirar a foto") { tileOf(it)?.takeSnapshot() } }
        b.actRec.setOnClickListener {
            withTarget("gravar") { ch ->
                val t = tileOf(ch) ?: return@withTarget
                t.toggleRecord()
                b.actRec.postDelayed({ refreshPanel() }, 300)
            }
        }
        b.actHistory.setOnClickListener { withTarget("ver as gravações", allowFirst = true) { openRecordings(it) } }
        b.actDownload.setOnClickListener { withTarget("baixar") { downloadFor(it) } }

        b.videoBox.post { applyVideoSize() }
        b.btnHd.text = "SD"
        buildCamList()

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
                if (isDestroyed) return@runOnUiThread
                if (r == null) {
                    b.status.text = "Nenhum endereço cadastrado."
                    return@runOnUiThread
                }
                host = r.first; port = r.second; remote = r.third; resolved = true
                b.addr.text = (if (remote) "Acesso externo · " else "Rede local · ") + host
                b.status.visibility = View.GONE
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
        page = (channels.indexOf(selected ?: -1).takeIf { it >= 0 } ?: 0) / layout
        render()
    }

    /** Canais que estão na área de vídeo agora. */
    private fun visibleChannels(): List<Int> {
        single?.let { return listOf(it) }
        return channels.drop(page * layout).take(layout)
    }

    private fun render() {
        if (!resolved) { refreshPanel(); return }
        stopTiles()
        b.grid.removeAllViews()
        tiles.clear()

        val engine = libVlc ?: return
        val one = single
        val list = visibleChannels()
        val cols = if (one != null) 1 else when (layout) { 1 -> 1; 4 -> 2; else -> 3 }
        b.grid.rowCount = cols
        b.grid.columnCount = cols
        for (ch in list) addTile(engine, ch, sub = if (one != null) !hd else true)

        val pages = (channels.size + layout - 1) / layout
        b.pageLabel.text = if (one != null) "C$one" else "${page + 1}/$pages"
        b.btnPrev.alpha = if (one == null && page > 0) 1f else 0.3f
        b.btnNext.alpha = if (one == null && page + 1 < pages) 1f else 0.3f
        b.btnHd.alpha = if (one != null) 1f else 0.3f
        if (selected != null && selected !in list) selected = null
        refreshSelection()
    }

    private fun addTile(engine: LibVLC, channel: Int, sub: Boolean) {
        val tile = CameraTile(this)
        tile.layoutParams = GridLayout.LayoutParams().apply {
            width = 0; height = 0
            columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            rowSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            setMargins(1, 1, 1, 1)
        }
        tile.onInfo = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); refreshPanel() }
        tile.proEnabled = { License.isPro(this) }
        tile.onProRequired = { feat -> ProGate.allowed(this, feat) }
        tile.onExpand = { toggleSingle(channel) }
        tile.onMenu = { showTileMenu(channel) }
        tile.setOnClickListener { onTileTapped(channel) }
        tile.setExpanded(single != null)
        b.grid.addView(tile)
        tiles.add(tile)
        tile.errorText = "Sem sinal"
        tile.play(engine, Rtsp.url(host, port, device.user, device.pass, channel, sub, device.path),
            channel, device.cameraName(channel), sub)
    }

    private fun tileOf(ch: Int): CameraTile? = tiles.firstOrNull { it.channel == ch }

    /** Toque numa câmera: seleciona; tocar de novo tira a seleção. */
    private fun onTileTapped(channel: Int) {
        selected = if (selected == channel && single == null) null else channel
        refreshSelection()
    }

    private fun refreshSelection() {
        val sel = single ?: selected
        for (t in tiles) {
            t.highlight(sel != null && t.channel == sel && single == null)
            t.showControls(t.channel == sel)
        }
        refreshPanel()
    }

    private fun toggleSingle(channel: Int) {
        if (single == null) {
            single = channel
            selected = channel
        } else {
            single = null
            page = channels.indexOf(channel).coerceAtLeast(0) / layout
        }
        render()
    }

    /** Leva uma câmera para a tela (muda de página se preciso) e seleciona. */
    private fun focusCamera(channel: Int) {
        if (single != null && single != channel) single = channel
        val onScreen = channel in visibleChannels()
        selected = channel
        if (!onScreen) {
            page = channels.indexOf(channel).coerceAtLeast(0) / layout
            render()
        } else refreshSelection()
    }

    private fun showTileMenu(channel: Int) {
        val emTela = single != null
        val opcoes = arrayOf(
            "Ver gravações desta câmera",
            "Baixar trecho em MP4",
            "Meus downloads",
            if (emTela) "Voltar para o mosaico" else "Ver só esta câmera"
        )
        AlertDialog.Builder(this)
            .setTitle(device.cameraName(channel))
            .setItems(opcoes) { _, i ->
                when (i) {
                    0 -> openRecordings(channel)
                    1 -> downloadFor(channel)
                    2 -> startActivity(Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_RECORDINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    3 -> toggleSingle(channel)
                }
            }
            .show()
    }

    private fun stopTiles() {
        for (t in tiles) t.stop()
    }

    // ================================================================== painel de baixo

    /**
     * Executa uma ação rápida na câmera selecionada. Sem seleção: se só há uma na tela, usa ela;
     * senão pergunta qual (ou usa a primeira, quando [allowFirst]).
     */
    private fun withTarget(what: String, allowFirst: Boolean = false, action: (Int) -> Unit) {
        val sel = single ?: selected
        if (sel != null) { action(sel); return }
        val chans = visibleChannels()
        if (chans.size == 1) { action(chans[0]); return }
        if (allowFirst && chans.isEmpty()) { action(device.startChannel); return }
        AlertDialog.Builder(this)
            .setTitle("Qual câmera para $what?")
            .setItems(chans.map { device.cameraName(it) }.toTypedArray()) { _, i ->
                selected = chans[i]
                refreshSelection()
                action(chans[i])
            }
            .show()
    }

    private fun buildCamList() {
        val box = b.camList
        box.removeAllViews()
        for (ch in channels) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_live_cam, box, false)
            v.tag = ch
            v.findViewById<TextView>(R.id.num).text = "C$ch"
            v.findViewById<TextView>(R.id.name).text = device.cameraName(ch)
            v.setOnClickListener { focusCamera(ch) }
            v.findViewById<View>(R.id.rec).setOnClickListener { openRecordings(ch) }
            v.findViewById<View>(R.id.solo).setOnClickListener {
                if (single == ch) toggleSingle(ch) else { single = ch; selected = ch; render() }
            }
            box.addView(v)
        }
        b.camsTitle.text = "CÂMERAS · ${channels.size}"
    }

    private fun refreshPanel() {
        val sel = single ?: selected
        val visible = visibleChannels()
        b.targetLabel.text = if (sel != null) device.cameraName(sel) else "toque numa câmera"

        // gravar / parar
        val rec = sel?.let { tileOf(it)?.isRecording() } == true
        b.actRecText.text = if (rec) "Parar" else "Gravar"
        b.actRecIcon.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (rec) R.color.danger else R.color.accent))

        val accent = ContextCompat.getColor(this, R.color.accent)
        val muted = ContextCompat.getColor(this, R.color.muted)
        for (i in 0 until b.camList.childCount) {
            val v = b.camList.getChildAt(i)
            val ch = v.tag as? Int ?: continue
            val isSel = ch == sel
            val onScreen = resolved && ch in visible
            val recording = tileOf(ch)?.isRecording() == true
            v.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this,
                if (isSel) R.color.card2 else R.color.card))
            v.findViewById<TextView>(R.id.name).setTextColor(
                if (isSel) accent else ContextCompat.getColor(this, R.color.text))
            v.findViewById<TextView>(R.id.state).text = when {
                recording -> "● Gravando no celular"
                isSel && single == ch -> "Em tela cheia"
                isSel -> "Selecionada"
                onScreen -> "Na tela agora"
                else -> "Toque para ver"
            }
            v.findViewById<TextView>(R.id.state).setTextColor(when {
                recording -> ContextCompat.getColor(this, R.color.danger)
                onScreen || isSel -> ContextCompat.getColor(this, R.color.ok)
                else -> muted
            })
            (v.findViewById<View>(R.id.solo) as ImageView).setImageResource(
                if (single == ch) R.drawable.ic_collapse else R.drawable.ic_expand)
        }
    }

    private fun openRecordings(channel: Int) {
        startActivity(Intent(this, RecordingsBrowserActivity::class.java)
            .putExtra("id", device.id).putExtra("channel", channel))
    }

    /** Ao vivo: sugere baixar os últimos 5 minutos. */
    private fun downloadFor(channel: Int) {
        DownloadSheet.show(this, device, channel, System.currentTimeMillis() - 5 * 60_000L)
    }

    // ================================================================== ciclo de vida

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // celular deitado = só as câmeras, ocupando a tela toda
        fullscreen = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        b.videoBox.post { applyVideoSize() }
    }

    override fun onStop() {
        super.onStop()
        stopTiles()
        tiles.clear()
        b.grid.removeAllViews()
        refreshPanel()
    }

    override fun onStart() {
        super.onStart()
        if (resolved && tiles.isEmpty()) render()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        when {
            fullscreen -> setFullscreen(false)
            single != null -> toggleSingle(single!!)
            else -> finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTiles()
        libVlc?.release()
        libVlc = null
    }
}
