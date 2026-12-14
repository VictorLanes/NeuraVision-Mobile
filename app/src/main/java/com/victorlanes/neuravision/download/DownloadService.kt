package com.victorlanes.neuravision.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.victorlanes.neuravision.R
import com.victorlanes.neuravision.data.DeviceStore
import com.victorlanes.neuravision.player.MediaSaver
import com.victorlanes.neuravision.player.Rtsp
import com.victorlanes.neuravision.player.VlcEngine
import com.victorlanes.neuravision.ui.MainActivity
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Baixa gravações do DVR e salva em MP4 na galeria (Movies/NeuraVision).
 *
 * O DVR entrega a gravação pelo RTSP de playback em tempo real; o libVLC "remuxa" o vídeo
 * (sem perder qualidade) para um arquivo .mp4 e converte o áudio para AAC.
 * Ou seja: 10 minutos de gravação levam ~10 minutos para baixar — por isso roda em segundo plano.
 */
class DownloadService : Service() {

    private val notifId = 4711
    private val channelId = "downloads"
    @Volatile private var worker: Thread? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(channelId, "Downloads de gravações",
                NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, notifId, build("Preparando download…", 0, true), type)
        if (worker?.isAlive != true) {
            worker = Thread({ loop() }, "nv-download").also { it.start() }
        }
        return START_NOT_STICKY
    }

    private fun loop() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "neuravision:download").apply { acquire(6 * 3_600_000L) }
        val vlc = VlcEngine.create(this)
        try {
            while (true) {
                val job = Downloads.next() ?: break
                runJob(vlc, job)
            }
        } finally {
            try { vlc.release() } catch (e: Throwable) {}
            try { wake?.release() } catch (e: Throwable) {}
            val done = Downloads.jobs.count { it.state == Downloads.State.DONE }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            if (done > 0) finalNotice()
            stopSelf()
            // chegou trabalho novo enquanto encerrava: começa de novo
            if (Downloads.next() != null) Downloads.restart(this)
        }
    }

    private fun runJob(vlc: LibVLC, job: Downloads.Job) {
        job.state = Downloads.State.RUNNING
        job.progress = 0f
        Downloads.changed()

        val device = DeviceStore(this).get(job.deviceId)
        if (device == null) { fail(job, "Equipamento removido"); return }
        val r = Rtsp.resolve(device)
        if (r == null) { fail(job, "Equipamento sem endereço"); return }
        val (host, port, _) = r

        val dir = File(cacheDir, "downloads").apply { mkdirs() }
        val tmp = File(dir, "${job.id}.mp4")
        val url = Rtsp.playbackUrl(host, port, device.user, device.pass, job.channel, Date(job.start), Date(job.end))

        // 1ª tentativa: vídeo + áudio convertido para AAC. Se o conversor de áudio não existir/falhar,
        // 2ª tentativa: só o vídeo (sem perder qualidade).
        var outcome = attempt(vlc, job, url, tmp, withAudio = true)
        if (outcome == Outcome.MUX_FAIL && job.state != Downloads.State.CANCELED) {
            job.progress = 0f
            Downloads.changed()
            outcome = attempt(vlc, job, url, tmp, withAudio = false)
        }
        when {
            job.state == Downloads.State.CANCELED -> { tmp.delete(); Downloads.changed() }
            tmp.length() < 16_000 -> {
                tmp.delete()
                fail(job, when (outcome) {
                    Outcome.NO_DATA -> "O DVR não entregou a gravação deste horário (sem gravação ou porta RTSP fechada)"
                    Outcome.MUX_FAIL -> "Não consegui converter este vídeo para MP4"
                    else -> "Nada foi gravado neste período"
                })
            }
            else -> {
                val name = "NeuraVision_${job.cameraName}_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date(job.start))}.mp4"
                    .replace(Regex("[^A-Za-z0-9_.-]"), "_")
                val uri = MediaSaver.publishFile(this, tmp, name)
                tmp.delete()
                if (uri == null) { fail(job, "Não consegui salvar na galeria"); return }
                job.savedName = name
                job.savedUri = uri
                job.progress = 1f
                job.state = Downloads.State.DONE
                Downloads.changed()
            }
        }
    }

    private enum class Outcome { OK, NO_DATA, MUX_FAIL, CANCELED }

    /** Uma passada de download. Devolve como terminou; o arquivo fica em [tmp]. */
    private fun attempt(vlc: LibVLC, job: Downloads.Job, url: String, tmp: File, withAudio: Boolean): Outcome {
        tmp.delete()
        val media = Media(vlc, Uri.parse(url))
        media.addOption(":rtsp-tcp")
        media.addOption(":network-caching=3000")
        val dst = "std{access=file,mux=mp4,dst='${tmp.absolutePath}'}"
        if (withAudio) {
            media.addOption(":sout=#transcode{acodec=mp4a,ab=64,channels=1,samplerate=16000}:$dst")
        } else {
            media.addOption(":sout=#$dst")
            media.addOption(":no-sout-audio")
        }
        media.addOption(":sout-keep")
        val mp = MediaPlayer(vlc)
        mp.media = media
        media.release()

        val ended = java.util.concurrent.atomic.AtomicBoolean(false)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        mp.setEventListener { ev ->
            when (ev.type) {
                MediaPlayer.Event.EndReached -> ended.set(true)
                MediaPlayer.Event.EncounteredError -> failed.set(true)
            }
        }
        mp.play()

        val total = job.duration.coerceAtLeast(1)
        var lastTime = -1L
        var stuckSince = System.currentTimeMillis()
        val startedAt = System.currentTimeMillis()
        var lastNotif = 0L
        var result = Outcome.OK
        while (true) {
            Thread.sleep(500)
            if (job.state == Downloads.State.CANCELED) { result = Outcome.CANCELED; break }
            if (failed.get()) {
                // queda no meio: fica com o que já baixou
                result = when { tmp.length() >= 16_000 -> Outcome.OK; lastTime > 0 -> Outcome.MUX_FAIL; else -> Outcome.NO_DATA }
                break
            }
            if (ended.get()) break
            val t = mp.time
            if (t > lastTime) { lastTime = t; stuckSince = System.currentTimeMillis() }
            if (t >= total + 1500) break                               // chegou no fim do trecho
            // o vídeo está chegando mas nada é escrito: o conversor falhou
            if (t > 15_000 && tmp.length() < 1024) { result = Outcome.MUX_FAIL; break }
            job.progress = (t.toFloat() / total).coerceIn(0f, 0.99f)
            job.bytes = tmp.length()
            // nada chegando por 45 s (ou 60 s no início): desiste
            val limit = if (lastTime <= 0) 60_000 else 45_000
            if (System.currentTimeMillis() - stuckSince > limit) {
                if (lastTime <= 0) result = Outcome.NO_DATA
                break
            }
            val now = System.currentTimeMillis()
            if (now - lastNotif > 1500) {
                lastNotif = now
                Downloads.changed()
                notifyProgress(job, startedAt)
            }
        }
        try { mp.setEventListener(null); mp.stop() } catch (e: Throwable) {}
        try { mp.release() } catch (e: Throwable) {}
        if (result == Outcome.OK && tmp.length() < 16_000) result = if (lastTime > 0) Outcome.MUX_FAIL else Outcome.NO_DATA
        return result
    }

    private fun fail(job: Downloads.Job, msg: String) {
        job.error = msg
        job.state = Downloads.State.FAILED
        Downloads.changed()
    }

    // ---------------------------------------------------------------- notificações

    private fun openApp(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_RECORDINGS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun build(text: String, pct: Int, indeterminate: Boolean, title: String = "Baixando gravação") =
        NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp())
            .setProgress(100, pct, indeterminate)
            .build()

    private fun notifyProgress(job: Downloads.Job, startedAt: Long) {
        val pct = (job.progress * 100).toInt()
        val left = Downloads.jobs.count { it.state == Downloads.State.QUEUED }
        val fila = if (left > 0) " · +$left na fila" else ""
        val elapsed = System.currentTimeMillis() - startedAt
        val eta = if (job.progress > 0.02f) ((elapsed / job.progress) - elapsed).toLong() else -1L
        val etaTxt = if (eta > 0) " · falta ~${fmtDur(eta)}" else ""
        try {
            NotificationManagerCompat.from(this).notify(notifId,
                build("${job.cameraName} · $pct%$etaTxt$fila", pct, job.progress <= 0f))
        } catch (e: SecurityException) { /* sem permissão de notificação */ }
    }

    private fun finalNotice() {
        val ok = Downloads.jobs.count { it.state == Downloads.State.DONE }
        try {
            NotificationManagerCompat.from(this).notify(notifId + 1,
                NotificationCompat.Builder(this, channelId)
                    .setSmallIcon(R.drawable.ic_download)
                    .setContentTitle("Download concluído")
                    .setContentText("$ok gravação(ões) salvas em MP4 na galeria (álbum NeuraVision)")
                    .setAutoCancel(true)
                    .setContentIntent(openApp())
                    .build())
        } catch (e: SecurityException) {}
    }

    companion object {
        fun fmtDur(ms: Long): String {
            val s = ms / 1000
            return when {
                s >= 3600 -> String.format(Locale.getDefault(), "%dh%02d", s / 3600, (s % 3600) / 60)
                s >= 60 -> "${s / 60} min"
                else -> "$s s"
            }
        }
    }
}
