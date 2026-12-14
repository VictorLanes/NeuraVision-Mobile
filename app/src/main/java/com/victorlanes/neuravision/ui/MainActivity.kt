package com.victorlanes.neuravision.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.text.format.Formatter
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.TextViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.victorlanes.neuravision.R
import com.victorlanes.neuravision.data.AuthStore
import com.victorlanes.neuravision.data.BackupError
import com.victorlanes.neuravision.data.BackupManager
import com.victorlanes.neuravision.data.DeviceStore
import com.victorlanes.neuravision.data.License
import com.victorlanes.neuravision.data.Session
import com.victorlanes.neuravision.databinding.ActivityMainBinding
import com.victorlanes.neuravision.download.DownloadService
import com.victorlanes.neuravision.download.Downloads
import com.victorlanes.neuravision.model.Device
import com.victorlanes.neuravision.player.MediaSaver
import com.victorlanes.neuravision.player.Rtsp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Tela inicial: abas Equipamentos, Downloads e Ajustes. */
@SuppressLint("SetTextI18n", "NotifyDataSetChanged")
class MainActivity : BaseActivity() {

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_DEVICES = 0
        const val TAB_RECORDINGS = 1
        const val TAB_SETTINGS = 2
    }

    private lateinit var b: ActivityMainBinding
    private lateinit var store: DeviceStore
    private val devices = mutableListOf<Device>()
    private lateinit var devAdapter: DeviceAdapter
    private lateinit var recAdapter: RecAdapter
    private var tab = TAB_DEVICES

    /** Situação de cada equipamento (local / remoto / fora do ar). */
    enum class Net { CHECKING, LOCAL, REMOTE, OFFLINE }
    private val status = ConcurrentHashMap<String, Net>()
    private val pool = Executors.newFixedThreadPool(4)

    private var pendingExportPassword = ""
    private var pendingImportBytes: ByteArray? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> if (uri != null) writeBackup(uri) }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) readBackup(uri) }

    private val downloadsListener: () -> Unit = { if (tab == TAB_RECORDINGS) reloadRecordings(scanGallery = false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = DeviceStore(this)

        b.hello.text = "Olá, ${AuthStore(this).name().ifBlank { "bem-vindo" }} 👋"
        b.btnLock.setOnClickListener { Session.lock(); startActivity(Intent(this, LockActivity::class.java)); finish() }

        devAdapter = DeviceAdapter()
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = devAdapter
        b.pageDevices.setColorSchemeColors(ContextCompat.getColor(this, R.color.accent))
        b.pageDevices.setProgressBackgroundColorSchemeColor(ContextCompat.getColor(this, R.color.card))
        b.pageDevices.setOnRefreshListener { checkAll(); b.pageDevices.isRefreshing = false }

        recAdapter = RecAdapter()
        b.recList.layoutManager = LinearLayoutManager(this)
        b.recList.adapter = recAdapter

        b.fab.setOnClickListener { addDevice() }
        b.emptyAdd.setOnClickListener { addDevice() }
        b.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 6) b.fab.shrink() else if (dy < -6) b.fab.extend()
            }
        })

        b.nav.setOnItemSelectedListener { item ->
            showTab(when (item.itemId) {
                R.id.nav_recordings -> TAB_RECORDINGS
                R.id.nav_settings -> TAB_SETTINGS
                else -> TAB_DEVICES
            })
            true
        }
        buildSettings()
        val start = intent.getIntExtra(EXTRA_TAB, TAB_DEVICES)
        b.nav.selectedItemId = navId(start)
        showTab(start)
        Downloads.addListener(downloadsListener)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(EXTRA_TAB)) b.nav.selectedItemId = navId(intent.getIntExtra(EXTRA_TAB, TAB_DEVICES))
    }

    private fun navId(t: Int) = when (t) {
        TAB_RECORDINGS -> R.id.nav_recordings
        TAB_SETTINGS -> R.id.nav_settings
        else -> R.id.nav_devices
    }

    override fun onResume() {
        super.onResume()
        // Teste vencido / licença vencida: trava o app na tela de ativação.
        if (License.isLocked(this)) {
            startActivity(Intent(this, ActivationActivity::class.java).putExtra("blocking", true))
            finish()
            return
        }
        reloadDevices()
        updateBanner()
        buildSettings()
        if (tab == TAB_RECORDINGS) reloadRecordings(scanGallery = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        Downloads.removeListener(downloadsListener)
        pool.shutdownNow()
    }

    private fun showTab(t: Int) {
        tab = t
        b.pageDevices.visibility = if (t == TAB_DEVICES) View.VISIBLE else View.GONE
        b.pageRecordings.visibility = if (t == TAB_RECORDINGS) View.VISIBLE else View.GONE
        b.pageSettings.visibility = if (t == TAB_SETTINGS) View.VISIBLE else View.GONE
        if (t == TAB_DEVICES) b.fab.show() else b.fab.hide()
        b.pageTitle.text = when (t) {
            TAB_RECORDINGS -> "Downloads"
            TAB_SETTINGS -> "Ajustes"
            else -> "Equipamentos"
        }
        if (t == TAB_RECORDINGS) reloadRecordings(scanGallery = true)
    }

    private fun updateBanner() {
        val s = License.state(this)
        val text = when (s.status) {
            License.Status.TRIAL -> "Versão gratuita · ${s.daysLeft} dia(s) restantes. Toque para ativar a versão completa."
            License.Status.LICENSED ->
                if (s.expiry != 0L && s.daysLeft in 0..7) "Licença vence em ${s.daysLeft} dia(s) (${License.dateStr(s.expiry)}). Renove com o administrador." else null
            else -> null
        }
        b.banner.visibility = if (text != null) View.VISIBLE else View.GONE
        if (text != null) {
            b.banner.text = text
            b.banner.setOnClickListener { startActivity(Intent(this, ActivationActivity::class.java)) }
        }
    }

    // ================================================================ equipamentos

    private fun addDevice() {
        if (store.all().isNotEmpty() && !License.isPro(this)) {
            ProGate.allowed(this, "Cadastrar mais de um equipamento")
        } else edit(null)
    }

    private fun reloadDevices() {
        devices.clear()
        devices.addAll(store.all())
        devAdapter.notifyDataSetChanged()
        b.empty.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
        b.fab.visibility = if (devices.isEmpty() || tab != TAB_DEVICES) View.GONE else View.VISIBLE
        checkAll()
    }

    /** Testa (em segundo plano) se cada equipamento responde no local ou pelo DDNS. */
    private fun checkAll() {
        for (d in devices.toList()) {
            if (status[d.id] == null) status[d.id] = Net.CHECKING
            pool.execute {
                val s = when {
                    d.hasLocal() && Rtsp.reachable(d.hostLocal, d.portFor(false), 1200) -> Net.LOCAL
                    d.hasRemote() && Rtsp.reachable(d.hostRemote, d.portFor(true), 4000) -> Net.REMOTE
                    else -> Net.OFFLINE
                }
                status[d.id] = s
                runOnUiThread {
                    val i = devices.indexOfFirst { it.id == d.id }
                    if (i >= 0 && !isDestroyed) devAdapter.notifyItemChanged(i)
                }
            }
        }
    }

    private fun edit(id: String?) {
        startActivity(Intent(this, DeviceEditActivity::class.java).apply { if (id != null) putExtra("id", id) })
    }

    private fun openLive(d: Device) {
        startActivity(Intent(this, LiveActivity::class.java).putExtra("id", d.id))
    }

    private fun openRecordings(d: Device) {
        startActivity(Intent(this, RecordingsBrowserActivity::class.java).putExtra("id", d.id))
    }

    private fun confirmDelete(d: Device) {
        AlertDialog.Builder(this)
            .setTitle(d.name)
            .setMessage("Remover este equipamento do app?")
            .setPositiveButton("Remover") { _, _ -> store.delete(d.id); reloadDevices() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private inner class DeviceAdapter : RecyclerView.Adapter<DeviceAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.name)
            val detail: TextView = v.findViewById(R.id.detail)
            val status: TextView = v.findViewById(R.id.status)
            val cams: TextView = v.findViewById(R.id.cams)
            val menu: View = v.findViewById(R.id.menu)
            val live: View = v.findViewById(R.id.btnLive)
            val rec: View = v.findViewById(R.id.btnRec)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_device, parent, false))

        override fun getItemCount() = devices.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val d = devices[position]
            h.name.text = d.name
            val addr = when {
                d.hasRemote() -> d.hostRemote
                d.hasLocal() -> d.hostLocal
                else -> "sem endereço"
            }
            h.detail.text = if (d.model.isNotBlank()) "${d.model} · $addr" else addr
            h.cams.text = if (d.channels == 1) "1 câmera" else "${d.channels} câmeras"
            val (txt, color) = when (status[d.id] ?: Net.CHECKING) {
                Net.CHECKING -> "Verificando…" to R.color.muted
                Net.LOCAL -> "Online · rede local" to R.color.ok
                Net.REMOTE -> "Online · acesso externo" to R.color.ok
                Net.OFFLINE -> "Sem resposta" to R.color.danger
            }
            h.status.text = txt
            val c = ContextCompat.getColor(h.itemView.context, color)
            h.status.setTextColor(c)
            TextViewCompat.setCompoundDrawableTintList(h.status, ColorStateList.valueOf(c))

            h.itemView.setOnClickListener { openLive(d) }
            h.live.setOnClickListener { openLive(d) }
            h.rec.setOnClickListener { openRecordings(d) }
            h.menu.setOnClickListener { v ->
                androidx.appcompat.widget.PopupMenu(v.context, v).apply {
                    menu.add("Ao vivo").setOnMenuItemClickListener { openLive(d); true }
                    menu.add("Gravações").setOnMenuItemClickListener { openRecordings(d); true }
                    menu.add("Editar").setOnMenuItemClickListener { edit(d.id); true }
                    menu.add("Remover").setOnMenuItemClickListener { confirmDelete(d); true }
                    show()
                }
            }
        }
    }

    // ================================================================ downloads + vídeos salvos

    private sealed class Row {
        data class Header(val text: String) : Row()
        data class JobRow(val job: Downloads.Job) : Row()
        data class Video(val rec: MediaSaver.Rec) : Row()
    }

    private val rows = mutableListOf<Row>()
    private var videos: List<MediaSaver.Rec> = emptyList()
    private val thumbs = ConcurrentHashMap<String, Bitmap>()

    private fun reloadRecordings(scanGallery: Boolean) {
        if (scanGallery) {
            pool.execute {
                val list = try { MediaSaver.listRecordings(this) } catch (e: Exception) { emptyList() }
                runOnUiThread { videos = list; buildRows() }
            }
        } else buildRows()
    }

    private fun buildRows() {
        if (isDestroyed) return
        // um download que acabou de terminar aparece na lista da galeria
        if (Downloads.jobs.any { it.state == Downloads.State.DONE && it.savedUri != null && videos.none { v -> v.uri == it.savedUri } }) {
            pool.execute {
                val list = try { MediaSaver.listRecordings(this) } catch (e: Exception) { emptyList() }
                runOnUiThread { if (list.size != videos.size) { videos = list; buildRows() } }
            }
        }
        rows.clear()
        val jobs = Downloads.jobs.filter { it.state != Downloads.State.DONE }
        if (jobs.isNotEmpty()) {
            rows.add(Row.Header(if (jobs.any { it.active }) "Baixando agora" else "Downloads"))
            jobs.forEach { rows.add(Row.JobRow(it)) }
        }
        if (videos.isNotEmpty()) {
            rows.add(Row.Header("Vídeos salvos · ${videos.size}"))
            videos.forEach { rows.add(Row.Video(it)) }
        }
        recAdapter.notifyDataSetChanged()
        b.recEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun shareableUri(rec: MediaSaver.Rec): Uri =
        if (rec.uri.scheme == "file") FileProvider.getUriForFile(this, "$packageName.fileprovider", File(rec.uri.path!!))
        else rec.uri

    private fun openVideo(rec: MediaSaver.Rec) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(shareableUri(rec), "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            toast("Nenhum app para abrir o vídeo")
        }
    }

    private fun shareVideo(rec: MediaSaver.Rec) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, shareableUri(rec))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Compartilhar vídeo"))
    }

    private fun deleteVideo(rec: MediaSaver.Rec) {
        AlertDialog.Builder(this)
            .setTitle("Apagar vídeo")
            .setMessage("Apagar \"${rec.name}\" do celular? Não dá para desfazer.")
            .setPositiveButton("Apagar") { _, _ ->
                if (MediaSaver.delete(this, rec)) reloadRecordings(true) else toast("Não consegui apagar")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun loadThumb(rec: MediaSaver.Rec, into: ImageView) {
        val key = rec.uri.toString()
        into.tag = key
        thumbs[key]?.let { into.setImageBitmap(it); return }
        into.setImageDrawable(null)
        pool.execute {
            val bmp: Bitmap? = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && rec.uri.scheme != "file") {
                    contentResolver.loadThumbnail(rec.uri, Size(320, 180), null)
                } else {
                    @Suppress("DEPRECATION")
                    android.media.ThumbnailUtils.createVideoThumbnail(rec.uri.path ?: "", MediaStore.Images.Thumbnails.MINI_KIND)
                }
            } catch (e: Exception) { null }
            if (bmp != null) {
                thumbs[key] = bmp
                runOnUiThread { if (into.tag == key) into.setImageBitmap(bmp) }
            }
        }
    }

    private inner class RecAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val fmtDay = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        private val fmtH = SimpleDateFormat("HH:mm", Locale.getDefault())

        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Row.Header -> 0
            is Row.JobRow -> 1
            is Row.Video -> 2
        }

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            val layout = when (viewType) { 0 -> R.layout.item_header; 1 -> R.layout.item_job; else -> R.layout.item_video }
            return object : RecyclerView.ViewHolder(inf.inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val v = h.itemView
            when (val row = rows[position]) {
                is Row.Header -> (v as TextView).text = row.text
                is Row.JobRow -> bindJob(v, row.job)
                is Row.Video -> {
                    val rec = row.rec
                    v.findViewById<TextView>(R.id.name).text = rec.name
                    v.findViewById<TextView>(R.id.detail).text =
                        "${fmtDay.format(Date(rec.date))} · ${Formatter.formatShortFileSize(v.context, rec.size)} · MP4"
                    loadThumb(rec, v.findViewById(R.id.thumb))
                    v.setOnClickListener { openVideo(rec) }
                    v.findViewById<View>(R.id.share).setOnClickListener { shareVideo(rec) }
                    v.findViewById<View>(R.id.del).setOnClickListener { deleteVideo(rec) }
                }
            }
        }

        private fun bindJob(v: View, job: Downloads.Job) {
            v.findViewById<TextView>(R.id.title).text = "${job.cameraName} · ${job.deviceName}"
            v.findViewById<TextView>(R.id.detail).text =
                "${fmtDay.format(Date(job.start))} até ${fmtH.format(Date(job.end))} · ${DownloadService.fmtDur(job.duration)}"
            val bar = v.findViewById<LinearProgressIndicator>(R.id.progress)
            val state = v.findViewById<TextView>(R.id.state)
            val action = v.findViewById<ImageView>(R.id.action)
            val icon = v.findViewById<ImageView>(R.id.icon)
            when (job.state) {
                Downloads.State.QUEUED -> {
                    bar.visibility = View.VISIBLE; bar.isIndeterminate = false; bar.progress = 0
                    state.text = "Na fila"
                    state.setTextColor(ContextCompat.getColor(v.context, R.color.muted))
                }
                Downloads.State.RUNNING -> {
                    bar.visibility = View.VISIBLE
                    if (job.progress <= 0f) bar.isIndeterminate = true
                    else { bar.isIndeterminate = false; bar.setProgressCompat((job.progress * 1000).toInt(), true) }
                    val size = Formatter.formatShortFileSize(v.context, job.bytes)
                    state.text = "${(job.progress * 100).toInt()}% · $size · o DVR envia em tempo real"
                    state.setTextColor(ContextCompat.getColor(v.context, R.color.accent))
                }
                Downloads.State.FAILED -> {
                    bar.visibility = View.GONE
                    state.text = "Falhou: ${job.error ?: "erro desconhecido"}"
                    state.setTextColor(ContextCompat.getColor(v.context, R.color.danger))
                }
                Downloads.State.CANCELED -> {
                    bar.visibility = View.GONE
                    state.text = "Cancelado"
                    state.setTextColor(ContextCompat.getColor(v.context, R.color.muted))
                }
                Downloads.State.DONE -> {
                    bar.visibility = View.GONE
                    state.text = "Salvo"
                }
            }
            icon.setColorFilter(ContextCompat.getColor(v.context,
                if (job.state == Downloads.State.FAILED) R.color.danger else R.color.accent))
            if (job.active) {
                action.setImageResource(R.drawable.ic_close)
                action.contentDescription = "Cancelar"
                action.setOnClickListener { Downloads.cancel(job) }
            } else {
                action.setImageResource(if (job.state == Downloads.State.FAILED) R.drawable.ic_refresh else R.drawable.ic_close)
                action.contentDescription = if (job.state == Downloads.State.FAILED) "Tentar de novo" else "Remover"
                action.setOnClickListener {
                    if (job.state == Downloads.State.FAILED) {
                        Downloads.remove(job)
                        Downloads.enqueue(this@MainActivity,
                            Downloads.Job(job.deviceId, job.deviceName, job.channel, job.cameraName, job.start, job.end))
                    } else Downloads.remove(job)
                }
            }
        }
    }

    // ================================================================ ajustes

    private fun buildSettings() {
        val box = b.settingsBox
        box.removeAllViews()
        val s = License.state(this)
        val lic = when (s.status) {
            License.Status.TRIAL -> "Versão gratuita · ${s.daysLeft} dia(s) restantes"
            License.Status.LICENSED -> if (s.expiry == 0L) "Versão completa ativada" else "Ativada até ${License.dateStr(s.expiry)}"
            else -> "Ativar a versão completa"
        }
        section(box, "Segurança")
        row(box, R.drawable.ic_fingerprint, "Digital e PIN", "Desbloqueio do app com biometria ou senha") {
            startActivity(Intent(this, SecurityActivity::class.java))
        }
        row(box, R.drawable.ic_lock, "Bloquear agora", "Pede a digital ou a senha para entrar de novo") {
            Session.lock(); startActivity(Intent(this, LockActivity::class.java)); finish()
        }
        section(box, "Dados")
        row(box, R.drawable.ic_backup, "Fazer backup", "Salva os equipamentos num arquivo protegido por senha") {
            if (ProGate.allowed(this, "Fazer backup")) startExport()
        }
        row(box, R.drawable.ic_import, "Importar backup", "Restaura equipamentos de um arquivo") {
            if (ProGate.allowed(this, "Importar backup"))
                importLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
        }
        section(box, "Licença")
        row(box, R.drawable.ic_key, "Licença", lic) { startActivity(Intent(this, ActivationActivity::class.java)) }
        section(box, "Sobre")
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "" }
        row(box, R.drawable.ic_info, "NeuraVision", "Versão $ver · DVR/NVR Intelbras") {}
    }

    private fun section(box: LinearLayout, title: String) {
        val tv = LayoutInflater.from(this).inflate(R.layout.item_header, box, false) as TextView
        tv.text = title
        tv.setPadding(6, tv.paddingTop, 6, tv.paddingBottom)
        box.addView(tv)
    }

    private fun row(box: LinearLayout, icon: Int, title: String, subtitle: String, onClick: () -> Unit) {
        val v = LayoutInflater.from(this).inflate(R.layout.item_setting, box, false)
        v.findViewById<ImageView>(R.id.icon).setImageResource(icon)
        v.findViewById<TextView>(R.id.title).text = title
        v.findViewById<TextView>(R.id.subtitle).text = subtitle
        v.setOnClickListener { onClick() }
        box.addView(v)
    }

    // ================================================================ backup

    private fun startExport() {
        if (store.all().isEmpty()) { toast("Não há equipamentos para salvar"); return }
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Senha do backup (recomendado)"
        }
        AlertDialog.Builder(this)
            .setTitle("Fazer backup")
            .setMessage("O backup guarda os seus equipamentos (inclui usuário e senha das câmeras). "
                + "Proteja com uma senha — ela será pedida ao importar.")
            .setView(LinearLayout(this).apply { setPadding(48, 16, 48, 0); addView(field) })
            .setPositiveButton("Salvar arquivo") { _, _ ->
                pendingExportPassword = field.text.toString()
                exportLauncher.launch("neuravision_backup.nvbackup.json")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun writeBackup(uri: Uri) {
        try {
            val bytes = BackupManager.build(store.all(), pendingExportPassword)
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            toast("Backup salvo com ${store.all().size} equipamento(s)")
        } catch (e: Exception) {
            toast("Não consegui salvar o backup: ${e.message}")
        } finally {
            pendingExportPassword = ""
        }
    }

    private fun readBackup(uri: Uri) {
        val bytes = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
        } catch (e: Exception) {
            toast("Não consegui abrir o arquivo"); return
        }
        try {
            applyImport(BackupManager.read(bytes, ""))
        } catch (e: BackupError) {
            if (e.message?.contains("senha", ignoreCase = true) == true) {
                pendingImportBytes = bytes
                askImportPassword()
            } else {
                toast(e.message ?: "Arquivo inválido")
            }
        }
    }

    private fun askImportPassword() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Senha do backup"
        }
        AlertDialog.Builder(this)
            .setTitle("Importar backup")
            .setMessage("Este backup tem senha. Informe para restaurar.")
            .setView(LinearLayout(this).apply { setPadding(48, 16, 48, 0); addView(field) })
            .setPositiveButton("Importar") { _, _ ->
                val bytes = pendingImportBytes ?: return@setPositiveButton
                try {
                    applyImport(BackupManager.read(bytes, field.text.toString()))
                } catch (e: BackupError) {
                    toast(e.message ?: "Senha incorreta")
                } finally {
                    pendingImportBytes = null
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun applyImport(list: List<Device>) {
        if (list.isEmpty()) { toast("O backup não tinha equipamentos"); return }
        for (d in list) store.save(d)
        reloadDevices()
        toast("${list.size} equipamento(s) importado(s)")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
