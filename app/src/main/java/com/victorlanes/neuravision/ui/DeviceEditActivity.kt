package com.victorlanes.neuravision.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.victorlanes.neuravision.R
import com.victorlanes.neuravision.data.DeviceStore
import com.victorlanes.neuravision.databinding.ActivityDeviceEditBinding
import com.victorlanes.neuravision.model.Device
import com.victorlanes.neuravision.player.DvrProbe

/** Cadastro/edição de equipamento, com teste de conexão e detecção automática das câmeras. */
@SuppressLint("SetTextI18n")
class DeviceEditActivity : BaseActivity() {

    private lateinit var b: ActivityDeviceEditBinding
    private lateinit var store: DeviceStore
    private var device = Device()
    private val names = mutableListOf<String>()     // nomes das câmeras (posição 0 = canal inicial)
    private var testing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityDeviceEditBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = DeviceStore(this)

        val id = intent.getStringExtra("id")
        if (id != null) {
            store.get(id)?.let { device = it }
            b.title.text = "Editar equipamento"
        } else {
            b.title.text = "Novo equipamento"
        }
        fill()

        b.back.setOnClickListener { finish() }
        b.portsToggle.setOnClickListener { toggle(b.ports, b.portsToggle, "Portas") }
        b.advancedToggle.setOnClickListener { toggle(b.advanced, b.advancedToggle, "Opções avançadas") }
        b.btnTest.setOnClickListener { runTest() }
        b.save.setOnClickListener { save() }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun afterTextChanged(s: Editable?) { renderNames() }
        }
        b.channels.addTextChangedListener(watcher)
        b.startChannel.addTextChangedListener(watcher)
    }

    private fun toggle(box: View, label: TextView, title: String) {
        val show = box.visibility != View.VISIBLE
        box.visibility = if (show) View.VISIBLE else View.GONE
        label.text = if (show) "$title ▲" else (if (title == "Portas") "Portas (${portsSummary()}) ▼" else "$title ▼")
    }

    private fun portsSummary(): String {
        val r = b.port.text.toString().ifBlank { "554" }
        val h = b.httpPort.text.toString().ifBlank { "80" }
        return "$r / $h"
    }

    private fun fill() {
        b.name.setText(device.name)
        b.hostLocal.setText(device.hostLocal)
        b.hostRemote.setText(device.hostRemote)
        b.port.setText(device.port.toString())
        b.portRemote.setText(if (device.portRemote > 0) device.portRemote.toString() else "")
        b.httpPort.setText(device.httpPort.toString())
        b.httpPortRemote.setText(if (device.httpPortRemote > 0) device.httpPortRemote.toString() else "")
        b.user.setText(device.user)
        b.pass.setText(device.pass)
        b.channels.setText(device.channels.toString())
        b.startChannel.setText(device.startChannel.toString())
        b.path.setText(device.path)
        b.portsToggle.text = "Portas (${portsSummary()}) ▼"
        names.clear()
        device.channelNames?.let { names.addAll(it) }
        renderNames()
    }

    // ------------------------------------------------------------ nomes das câmeras

    private fun channelCount() = b.channels.text.toString().toIntOrNull()?.coerceIn(1, 64) ?: 4
    private fun firstChannel() = b.startChannel.text.toString().toIntOrNull()?.coerceIn(0, 64) ?: 1

    private fun renderNames() {
        val box = b.namesBox
        box.removeAllViews()
        val n = channelCount()
        val first = firstChannel()
        for (i in 0 until n) {
            val ch = first + i
            val v = LayoutInflater.from(this).inflate(R.layout.item_cam_name, box, false)
            v.findViewById<TextView>(R.id.num).text = "C$ch"
            val label = names.getOrNull(i)?.takeIf { it.isNotBlank() } ?: "Câmera $ch"
            v.findViewById<TextView>(R.id.label).text = label
            v.setOnClickListener { renameCamera(i, ch) }
            box.addView(v)
        }
    }

    private fun renameCamera(index: Int, ch: Int) {
        val field = EditText(this).apply {
            setText(names.getOrNull(index) ?: "")
            hint = "Câmera $ch"
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Nome da câmera C$ch")
            .setView(FrameLayout(this).apply { setPadding(56, 16, 56, 0); addView(field) })
            .setPositiveButton("OK") { _, _ ->
                while (names.size <= index) names.add("")
                names[index] = field.text.toString().trim()
                renderNames()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ------------------------------------------------------------ teste de conexão

    private fun runTest() {
        if (testing) return
        val local = b.hostLocal.text.toString().trim()
        val remote = b.hostRemote.text.toString().trim()
        if (local.isEmpty() && remote.isEmpty()) {
            b.hostLocal.error = "Informe o IP local e/ou o DDNS"
            return
        }
        val user = b.user.text.toString().trim().ifEmpty { "admin" }
        val pass = b.pass.text.toString()
        val rtsp = b.port.text.toString().toIntOrNull() ?: 554
        val rtspExt = b.portRemote.text.toString().toIntOrNull()?.takeIf { it > 0 } ?: rtsp
        val http = b.httpPort.text.toString().toIntOrNull() ?: 80
        val httpExt = b.httpPortRemote.text.toString().toIntOrNull()?.takeIf { it > 0 } ?: http

        testing = true
        b.btnTest.isEnabled = false
        b.btnTest.text = "Testando…"
        b.testProgress.visibility = View.VISIBLE
        b.testBox.visibility = View.GONE

        Thread {
            val results = mutableListOf<DvrProbe.Result>()
            if (local.isNotEmpty()) results.add(DvrProbe.run(local, false, rtsp, http, user, pass))
            if (remote.isNotEmpty()) results.add(DvrProbe.run(remote, true, rtspExt, httpExt, user, pass))
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                testing = false
                b.btnTest.isEnabled = true
                b.btnTest.text = "Testar de novo"
                b.testProgress.visibility = View.GONE
                showResults(results)
            }
        }.start()
    }

    private fun showResults(results: List<DvrProbe.Result>) {
        val box = b.testBox
        box.removeAllViews()
        box.visibility = View.VISIBLE
        for (r in results) {
            line(box, (if (r.remote) "Acesso externo · " else "Rede local · ") + r.host, null, bold = true)
            line(box, "Vídeo (RTSP)", r.rtspOk)
            line(box, "Porta web (HTTP)", r.httpOk)
            if (r.httpOk) line(box, "Usuário e senha", r.loginOk)
            if (r.message.isNotBlank()) line(box, r.message, null)
        }
        // usa os dados do primeiro teste que conseguiu ler o DVR
        val best = results.firstOrNull { it.loginOk && it.channels > 0 }
        if (best != null) {
            if (best.model.isNotBlank()) device.model = best.model
            b.channels.setText(best.channels.toString())
            b.startChannel.setText("1")
            names.clear()
            names.addAll(best.channelNames)
            renderNames()
            line(box, "Encontrei ${best.channels} câmera(s)" +
                (if (best.model.isNotBlank()) " · ${best.model}" else "") + ". Nomes preenchidos abaixo.", true)
        }
    }

    private fun line(box: LinearLayout, text: String, ok: Boolean?, bold: Boolean = false) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, if (bold && box.childCount > 0) 14 else 4, 0, 4)
        }
        if (ok != null) {
            row.addView(ImageView(this).apply {
                setImageResource(if (ok) R.drawable.ic_check else R.drawable.ic_close)
                setColorFilter(ContextCompat.getColor(context, if (ok) R.color.ok else R.color.danger))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8); topMargin = dp(1) }
            })
        }
        row.addView(TextView(this).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(context, if (bold) R.color.text else R.color.muted))
            textSize = if (bold) 14f else 13f
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        box.addView(row)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------ salvar

    private fun save() {
        val name = b.name.text.toString().trim()
        val local = b.hostLocal.text.toString().trim()
        val remote = b.hostRemote.text.toString().trim()
        if (name.isEmpty()) {
            b.name.error = "Dê um nome (ex.: Loja da Ana)"
            b.scroll.smoothScrollTo(0, 0)
            return
        }
        if (local.isEmpty() && remote.isEmpty()) {
            b.hostRemote.error = "Informe o endereço local e/ou o DDNS"
            return
        }
        val n = channelCount()
        device.apply {
            this.name = name
            hostLocal = local
            hostRemote = remote
            port = b.port.text.toString().toIntOrNull() ?: 554
            portRemote = b.portRemote.text.toString().toIntOrNull() ?: 0
            httpPort = b.httpPort.text.toString().toIntOrNull() ?: 80
            httpPortRemote = b.httpPortRemote.text.toString().toIntOrNull() ?: 0
            user = b.user.text.toString().trim().ifEmpty { "admin" }
            pass = b.pass.text.toString()
            channels = n
            startChannel = firstChannel()
            path = b.path.text.toString().trim()
            channelNames = (0 until n).map { names.getOrNull(it)?.trim() ?: "" }
        }
        store.save(device)
        Toast.makeText(this, "Equipamento salvo", Toast.LENGTH_SHORT).show()
        finish()
    }
}
