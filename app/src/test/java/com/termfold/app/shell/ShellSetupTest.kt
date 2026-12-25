package com.termfold.app.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pure JVM checks for the guest setup script and its generated command wrappers. */
class ShellSetupTest {

    private fun file(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.isFile }
            ?: error("None of ${candidates.toList()} exist from ${File(".").absolutePath}")

    private fun asset(name: String): String = file(
        "src/main/assets/$name",
        "app/src/main/assets/$name",
    ).readText()

    private fun source(path: String): String = file(
        "src/main/java/$path",
        "app/src/main/java/$path",
    ).readText()

    @Test
    fun `user facing setup command is shellforge-setup with a quiet compatibility alias`() {
        val script = asset("termfold-setup.sh")
        assertTrue(script.contains("shellforge-setup"))
        assertFalse("user-facing script must not mention the old command", script.contains("termfold-setup"))

        val setup = source("com/termfold/app/shell/ShellSetup.kt")
        assertTrue(setup.contains("\"usr/local/bin/shellforge-setup\""))
        assertTrue(setup.contains("\"usr/local/bin/termfold-setup\""))
        assertTrue(setup.contains("createSymbolicLink("))
        assertTrue(setup.contains("Paths.get(\"shellforge-setup\")"))
        assertTrue("terminal stand-in error points at shellforge-setup", setup.contains("Run: shellforge-setup"))
        assertFalse(setup.contains("Run: termfold-setup"))

        val js = asset("shellforge-android-test.js")
        assertTrue(js.contains("run shellforge-setup"))
        assertFalse(js.contains("termfold-setup"))

        val migration = source("com/termfold/app/shell/DistroMigration.kt")
        assertFalse(migration.contains("termfold-setup"))
    }

    @Test
    fun `Node download resumes with persistent part fallback retry and integrity verification`() {
        val script = asset("termfold-setup.sh")
        assertTrue(
            "resumable curl flags are exact",
            script.contains(
                "curl -fL -C - --retry 5 --retry-delay 3 --connect-timeout 20 " +
                    "--speed-limit 8192 --speed-time 30",
            ),
        )
        val curlLines = script.lines().filter { it.contains("curl -fL") }
        assertTrue("there is a resume attempt and a plain retry", curlLines.size >= 2)
        assertTrue(curlLines[0].contains("-C -"))
        assertTrue("fallback curl retries without -C -", curlLines.drop(1).any { !it.contains("-C -") })
        assertTrue(curlLines.all { it.contains("--retry 5 --retry-delay 3 --connect-timeout 20") })
        assertTrue(script.contains("STATE=/var/lib/termfold"))
        assertTrue(script.contains("part=\"\$STATE/node-\$NODE_VERSION-linux-\$arch.tar.xz.part\""))
        assertTrue(script.contains("xz -t \"\$part\""))
        assertTrue(script.contains("tar -tJf \"\$part\""))
        val integrity = script.indexOf("xz -t \"\$part\"")
        val extract = script.indexOf("tar -xJf \"\$part\"")
        assertTrue("integrity check must precede extraction", integrity > 0 && extract > integrity)
    }

    @Test
    fun `setup installs native aapt2 when available and writes idempotent Gradle override`() {
        val script = asset("termfold-setup.sh")
        assertTrue(script.contains("dpkg --print-architecture"))
        assertTrue(script.contains("apt-cache show aapt2"))
        assertTrue(script.contains("install --no-install-recommends aapt2"))
        assertTrue(script.contains("[ -x /usr/bin/aapt2 ]"))
        assertTrue(script.contains("android.aapt2FromMavenOverride=/usr/bin/aapt2"))
        assertTrue(script.contains("grep -qE '^[[:space:]]*android\\.aapt2FromMavenOverride"))
        assertTrue(script.contains("awk 'BEGIN { kept = 0 }"))
        assertTrue(script.contains("\"\$props.shellforge.tmp\""))
    }
}
