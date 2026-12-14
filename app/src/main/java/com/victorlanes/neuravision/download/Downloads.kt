package com.victorlanes.neuravision.download

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Fila de downloads de gravações do DVR (convertidas para MP4).
 * Os trabalhos rodam no [DownloadService], um por vez; a tela observa com [addListener].
 */
object Downloads {

    enum class State { QUEUED, RUNNING, DONE, FAILED, CANCELED }

    class Job(
        val deviceId: String,
        val deviceName: String,
        val channel: Int,
        val cameraName: String,
        val start: Long,
        val end: Long
    ) {
        val id: String = UUID.randomUUID().toString()
        @Volatile var state: State = State.QUEUED
        @Volatile var progress: Float = 0f          // 0..1
        @Volatile var savedName: String? = null
        @Volatile var savedUri: android.net.Uri? = null
        @Volatile var error: String? = null
        @Volatile var bytes: Long = 0
        val duration get() = end - start
        val active get() = state == State.QUEUED || state == State.RUNNING
    }

    val jobs = CopyOnWriteArrayList<Job>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    fun init(context: Context) { app = context.applicationContext }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    internal fun changed() { main.post { listeners.forEach { it() } } }

    fun activeCount() = jobs.count { it.active }

    /** Coloca um trecho na fila e garante que o serviço esteja rodando. */
    fun enqueue(context: Context, job: Job) {
        jobs.add(0, job)
        changed()
        restart(context)
    }

    internal fun restart(context: Context) {
        val i = Intent(context, DownloadService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ContextCompat.startForegroundService(context, i)
        else context.startService(i)
    }

    fun cancel(job: Job) {
        if (!job.active) return
        job.state = State.CANCELED
        changed()
    }

    fun remove(job: Job) {
        if (job.active) cancel(job)
        jobs.remove(job)
        changed()
    }

    fun clearFinished() {
        jobs.removeAll { !it.active }
        changed()
    }

    internal fun next(): Job? = jobs.lastOrNull { it.state == State.QUEUED }
}
