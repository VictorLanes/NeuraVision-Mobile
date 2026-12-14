package com.victorlanes.neuravision

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.victorlanes.neuravision.data.Session
import com.victorlanes.neuravision.download.Downloads

class NeuraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Downloads.init(this)
        // marca quando o app inteiro vai para segundo plano (para pedir a digital ao voltar)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                if (Session.unlocked) Session.pausedAt = System.currentTimeMillis()
            }
        })
    }
}
