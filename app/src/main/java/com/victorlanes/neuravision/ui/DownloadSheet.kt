package com.victorlanes.neuravision.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.victorlanes.neuravision.R
import com.victorlanes.neuravision.download.DownloadService
import com.victorlanes.neuravision.download.Downloads
import com.victorlanes.neuravision.model.Device
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Janela "Baixar em MP4": escolhe início e duração e coloca na fila de downloads.
 * [maxEnd] limita o fim (ex.: fim do trecho gravado); null = sem limite além de "agora".
 */
object DownloadSheet {

    private val options = listOf(1L to "1 min", 5L to "5 min", 10L to "10 min", 15L to "15 min",
        30L to "30 min", 60L to "1 hora")

    @SuppressLint("SetTextI18n")
    fun show(activity: AppCompatActivity, device: Device, channel: Int, start: Long, maxEnd: Long? = null,
             suggestedMinutes: Long = 5) {
        if (!ProGate.allowed(activity, "Baixar gravações em MP4")) return
        askNotificationPermission(activity)

        val v = LayoutInflater.from(activity).inflate(R.layout.sheet_download, null)
        val dlg = BottomSheetDialog(activity)
        dlg.setContentView(v)

        val cal = Calendar.getInstance().apply { timeInMillis = start; set(Calendar.MILLISECOND, 0) }
        var minutes = suggestedMinutes
        var untilEnd = false

        val camera = v.findViewById<TextView>(R.id.camera)
        val btnDate = v.findViewById<MaterialButton>(R.id.btnDate)
        val btnTime = v.findViewById<MaterialButton>(R.id.btnTime)
        val group = v.findViewById<ChipGroup>(R.id.durations)
        val summary = v.findViewById<TextView>(R.id.summary)
        val go = v.findViewById<MaterialButton>(R.id.btnGo)
        camera.text = "${device.cameraName(channel)} · ${device.name}"

        fun end(): Long {
            val now = System.currentTimeMillis()
            var e = if (untilEnd && maxEnd != null) maxEnd else cal.timeInMillis + minutes * 60_000L
            if (maxEnd != null) e = minOf(e, maxEnd)
            return minOf(e, now)
        }

        fun refresh() {
            btnDate.text = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(cal.time)
            btnTime.text = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(cal.time)
            val e = end()
            val dur = e - cal.timeInMillis
            if (dur < 5_000) {
                summary.text = "Escolha um horário no passado (com gravação)."
                go.isEnabled = false
            } else {
                val h = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                val fila = Downloads.activeCount()
                summary.text = "Trecho: ${h.format(cal.time)} até ${h.format(Date(e))} (${DownloadService.fmtDur(dur)}).\n" +
                    "O DVR envia a gravação em tempo real: leva cerca de ${DownloadService.fmtDur(dur)} para baixar, " +
                    "em segundo plano. Você pode sair desta tela." +
                    (if (fila > 0) "\n$fila download(s) na frente." else "")
                go.isEnabled = true
                go.text = "Baixar ${DownloadService.fmtDur(dur)} em MP4"
            }
        }

        // chips de duração
        val chips = mutableListOf<Pair<Chip, Long?>>()
        for ((m, label) in options) chips.add(chip(activity, label) to m)
        if (maxEnd != null) chips.add(chip(activity, "Até o fim do trecho") to null)
        for ((c, m) in chips) {
            group.addView(c)
            c.setOnClickListener {
                if (m == null) untilEnd = true else { untilEnd = false; minutes = m }
                refresh()
            }
        }
        (chips.firstOrNull { it.second == suggestedMinutes } ?: chips[1]).first.isChecked = true

        btnDate.setOnClickListener {
            DatePickerDialog(activity, { _, y, m, d ->
                cal.set(Calendar.YEAR, y); cal.set(Calendar.MONTH, m); cal.set(Calendar.DAY_OF_MONTH, d); refresh()
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).apply {
                datePicker.maxDate = System.currentTimeMillis()
            }.show()
        }
        btnTime.setOnClickListener {
            TimePickerDialog(activity, { _, h, min ->
                cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, min); cal.set(Calendar.SECOND, 0); refresh()
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
        }
        go.setOnClickListener {
            val e = end()
            if (e - cal.timeInMillis < 5_000) return@setOnClickListener
            Downloads.enqueue(activity, Downloads.Job(device.id, device.name, channel, device.cameraName(channel),
                cal.timeInMillis, e))
            dlg.dismiss()
            com.google.android.material.snackbar.Snackbar.make(activity.findViewById(android.R.id.content),
                "Download iniciado. Acompanhe em Downloads.", com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                .setAction("Ver") {
                    activity.startActivity(Intent(activity, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_RECORDINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                .show()
        }
        refresh()
        dlg.show()
    }

    private fun chip(activity: AppCompatActivity, label: String) =
        Chip(activity, null, com.google.android.material.R.attr.chipStyle).apply {
            text = label
            isCheckable = true
            isCheckedIconVisible = false
            setChipBackgroundColorResource(R.color.chip_bg)
            setTextColor(ContextCompat.getColorStateList(activity, R.color.nav_item))
            chipStrokeWidth = 0f
        }

    private fun askNotificationPermission(activity: AppCompatActivity) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 78)
        }
    }

    @Suppress("unused")
    private fun toast(a: AppCompatActivity, s: String) = Toast.makeText(a, s, Toast.LENGTH_SHORT).show()
}
