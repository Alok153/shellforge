package com.termfold.app.linux

/**
 * Assembles the generated graphical launcher from its two assets.
 *
 * The fragile X11/GTK/ALSA and logging helpers live in `assets/termfold-launch-prelude.sh` so
 * they can be read, diffed and tested as shell code without Kotlin escaping. At launch time
 * [LinuxApps.process] injects that prelude into `assets/termfold-display.sh` right after its
 * shebang. Keeping [assemble] pure means JVM tests cover the exact runtime script text.
 */
internal object LinuxLaunchScript {
    const val PRELUDE_ASSET = "termfold-launch-prelude.sh"
    const val SCRIPT_ASSET = "termfold-display.sh"

    /** Guest path of the ALSA null-device config used when no PulseAudio bridge exists. */
    const val ALSA_NULL_CONF = LinuxLaunchEnvironment.ALSA_NULL_CONF

    /** ALSA null config written into the guest's home so apps cannot probe Android audio. */
    const val ALSA_NULL_BODY = "pcm.!default { type null }\nctl.!default { type null }\n"

    /**
     * Injects [prelude] into [script]. The shebang stays on line 1 so the result remains a
     * valid standalone shell script; line endings are normalised to LF for the guest.
     */
    fun assemble(prelude: String, script: String): String {
        val helper = prelude.replace("\r\n", "\n").trim()
        val body = script.replace("\r\n", "\n").trimEnd()
        if (helper.isEmpty()) return body + "\n"
        val firstLine = body.lineSequence().firstOrNull().orEmpty()
        val hasShebang = firstLine.startsWith("#!")
        val rest = if (hasShebang) body.substringAfter('\n', "").trimStart('\n') else body
        return buildString {
            if (hasShebang) append(firstLine).append('\n')
            append(helper).append('\n')
            append('\n')
            append(rest).append('\n')
        }
    }
}
