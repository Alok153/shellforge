package com.termfold.app

import android.app.Application
import android.os.Build
import java.io.File

class TermFoldApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // The two experimental sandbox slots and the Local Models engine run this Application in
        // their own processes. They must not start session notifications, the keep-alive service,
        // the terminal host or the local-model monitor; only their own service should run there.
        if (isIsolatedProcess()) return

        // The emulator reads its colour table from a static, so it has to be in place before the
        // first session is created or the terminal renders in the library's own palette.
        com.termfold.app.shell.ShellTheme.init(this)

        // Notifications for work that finishes while the user is elsewhere.
        com.termfold.app.notify.AppPresence.register(this)
        com.termfold.app.notify.SessionWatcher.start(this)
        com.termfold.app.llm.LocalLlmMonitor.start(this)
        // Remove cached updates that are not newer than this build before any screen opens.
        com.termfold.app.update.UpdateManager.cleanStaleOnStartup(this)
        com.termfold.app.shell.TerminalHost.onBellRung = { key, title ->
            com.termfold.app.notify.SessionWatcher.onBell(this, key, title)
        }
    }

    private fun isIsolatedProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            runCatching { File("/proc/self/cmdline").readText().trim('\u0000') }.getOrNull()
        }.orEmpty()
        return name.endsWith(":sandbox_p0") || name.endsWith(":sandbox_p1") ||
            name.endsWith(":local_llm")
    }
}
