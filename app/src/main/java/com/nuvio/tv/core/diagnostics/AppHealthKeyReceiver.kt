package com.nuvio.tv.core.diagnostics

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Sets the app-health ingest key per device, so it never ships in the repo or an APK.
 * Guarded by android.permission.DUMP in the manifest: only the adb shell or the system can send it
 * (family/app-health-key.sh). Never logs the key.
 */
class AppHealthKeyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val app = context.applicationContext as? Application
        val raw = intent.getStringExtra(EXTRA_KEY)
        val action = AppHealthKey.classify(raw)
        val code = if (app == null || action == AppHealthKey.Action.REFUSE) {
            AppHealthKey.RESULT_REFUSED
        } else if (!AppHealthReporter.setKey(app, if (action == AppHealthKey.Action.STORE) raw!! else "")) {
            AppHealthKey.RESULT_REFUSED
        } else if (action == AppHealthKey.Action.STORE) {
            AppHealthKey.RESULT_STORED
        } else {
            AppHealthKey.RESULT_CLEARED
        }
        val word = when (code) {
            AppHealthKey.RESULT_STORED -> "stored"
            AppHealthKey.RESULT_CLEARED -> "cleared"
            else -> "refused"
        }
        Log.i("AppHealth", "key broadcast: $word")
        if (isOrderedBroadcast) setResult(code, word, null)
    }

    companion object {
        const val ACTION = "com.nuvio.tv.action.SET_APP_HEALTH_KEY"
        const val EXTRA_KEY = "key"
    }
}
