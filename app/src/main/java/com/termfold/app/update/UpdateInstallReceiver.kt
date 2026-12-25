package com.termfold.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat

/**
 * Dedicated, non-exported callback receiver for [UpdateManager]'s PackageInstaller session.
 * The session is committed with an explicit package + receiver [android.app.PendingIntent], so
 * Android's installer can ask for the final confirmation or report the exact failure message.
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = IntentCompat.getParcelableExtra(
                intent,
                Intent.EXTRA_INTENT,
                Intent::class.java,
            )
            if (confirmation != null) {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirmation) }
                    .onFailure { error ->
                        Log.w(TAG, "Installer confirmation launch failed", error)
                        UpdateManager.onInstallStatus(
                            context,
                            PackageInstaller.STATUS_FAILURE,
                            error.message,
                        )
                    }
            } else {
                UpdateManager.onInstallStatus(
                    context,
                    PackageInstaller.STATUS_FAILURE,
                    "The installer did not provide a confirmation screen.",
                )
            }
            return
        }
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        UpdateManager.onInstallStatus(context, status, statusMessage)
    }

    private companion object {
        const val TAG = "UpdateInstallReceiver"
    }
}
