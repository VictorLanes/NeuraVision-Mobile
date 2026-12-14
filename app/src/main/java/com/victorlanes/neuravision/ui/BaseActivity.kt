package com.victorlanes.neuravision.ui

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import com.victorlanes.neuravision.data.Session

/**
 * Base das telas internas: se o app ficou em segundo plano mais que o tempo limite (ou foi reaberto),
 * pede a digital/senha de novo e volta exatamente para a tela onde a pessoa estava.
 * O "foi para segundo plano" é registrado pelo [com.victorlanes.neuravision.NeuraApp].
 */
open class BaseActivity : AppCompatActivity() {

    override fun onStart() {
        super.onStart()
        if (!Session.unlocked || Session.shouldRelock()) {
            Session.lock()
            startActivity(Intent(this, LockActivity::class.java).putExtra(LockActivity.EXTRA_RESUME, true))
            overridePendingTransition(android.R.anim.fade_in, 0)
        } else {
            Session.pausedAt = 0
        }
    }
}
