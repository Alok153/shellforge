package com.termfold.app.shell

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs one-off commands inside the bundled Debian environment and captures their output. */
object GuestProcess {

    fun run(
        context: Context,
        shellCommand: String,
        timeoutSeconds: Long = 600,
    ): Pair<Int, String> {
        val command = ProotCommand.buildCommand(context = context, shellCommand = shellCommand)
        // Output goes to a file rather than a pipe: Android closes the child's pipe when the
        // process exits, which can drop the tail of the error that explains a failure.
        val log = File.createTempFile("run-", ".log", context.cacheDir)
        try {
            val process = ProcessBuilder(command)
                .apply {
                    environment().clear()
                    environment().putAll(ProotCommand.hostEnvironment(context))
                }
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start()
            runCatching { process.outputStream.close() }
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroy()
                return 124 to log.readText()
            }
            return process.exitValue() to log.readText()
        } finally {
            log.delete()
        }
    }
}
