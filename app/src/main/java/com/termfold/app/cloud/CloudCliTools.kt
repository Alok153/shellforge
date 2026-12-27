package com.termfold.app.cloud

import android.content.Context
import com.termfold.app.shell.GuestProcess

data class CloudHelperScript(val path: String, val script: String)

data class CloudCliTool(
    val id: String,
    val name: String,
    val useCase: String,
    val iconKey: String,
    val statusCommand: String,
    val installCommand: String,
    val updateCommand: String,
    val helpers: List<CloudHelperScript> = emptyList(),
)

data class CloudCliStatus(
    val installed: Boolean = false,
    val version: String = "",
    val error: String? = null,
)

data class CloudCliResult(
    val ok: Boolean,
    val output: String,
)

/**
 * Catalogue and on-demand installation recipes for cloud CLIs and agent skills inside the
 * bundled Ubuntu PRoot. Nothing is bundled as an APK binary; every tool is installed into the
 * guest only when the user taps Install/Update.
 */
object CloudCliTools {

    private fun pipBootstrap(): String = """
        set -e
        export DEBIAN_FRONTEND=noninteractive
        if ! command -v python3 >/dev/null 2>&1 || ! python3 -m pip --version >/dev/null 2>&1; then
          apt-get update -qq
          apt-get install -y -qq python3 python3-pip ca-certificates curl >/dev/null
        fi
    """.trimIndent()

    private fun pipInstall(vararg packages: String): String {
        val quoted = packages.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        return pipBootstrap() + "\n" +
            "python3 -m pip install --upgrade --break-system-packages $quoted " +
            "2>/dev/null || python3 -m pip install --upgrade $quoted"
    }

    private fun writeHelpers(helpers: List<CloudHelperScript>): String =
        if (helpers.isEmpty()) "" else helpers.joinToString("\n") { helper ->
            val path = helper.path
            val escaped = helper.script.replace("__HELPER_EOF__", "HELPER_END")
            "mkdir -p \"$(dirname '$path')\"\ncat > '$path' <<'__HELPER_EOF__'\n$escaped\n__HELPER_EOF__\nchmod +x '$path'"
        }

    private val colabHelper = CloudHelperScript(
        path = "/usr/local/bin/colab-t4",
        script = """
            #!/usr/bin/env bash
            # ShellForge remote T4 helper: wraps google-colab-cli with T4 defaults.
            set -euo pipefail
            export COLAB_GPU="T4"
            if ! command -v colab >/dev/null 2>&1; then
              echo "google-colab-cli is not installed. Install it from ShellForge -> Cloud CLI Tools." >&2
              exit 127
            fi
            if [ "${'$'}{1:-}" = "help" ] || [ "${'$'}{1:-}" = "-h" ] || [ "${'$'}{1:-}" = "--help" ]; then
              echo "colab-t4 — Google Colab remote T4 helper"
              echo "Usage: colab-t4 [colab arguments]"
              echo "Requests a T4 GPU runtime (COLAB_GPU=T4) and delegates to the colab CLI."
              exit 0
            fi
            exec colab "${'$'}@"
        """.trimIndent(),
    )

    private val hfSkillsHelper = CloudHelperScript(
        path = "/usr/local/bin/hf-skills",
        script = """
            #!/usr/bin/env bash
            # ShellForge Hugging Face skills helper: auth check, model search and downloads.
            set -euo pipefail
            if ! command -v hf >/dev/null 2>&1 && ! python3 -c "import huggingface_hub" >/dev/null 2>&1; then
              echo "huggingface_hub[cli] is not installed. Install it from ShellForge -> Cloud CLI Tools." >&2
              exit 127
            fi
            cmd="${'$'}{1:-help}"
            shift || true
            case "${'$'}cmd" in
              help|-h|--help)
                echo "hf-skills — Hugging Face Hub helper"
                echo "  hf-skills whoami                 Show signed-in account"
                echo "  hf-skills download <repo> ...    Download a model or dataset"
                echo "  hf-skills search <query>         Search models"
                ;;
              whoami)
                if command -v hf >/dev/null 2>&1; then hf auth whoami "${'$'}@"; else python3 -c "import huggingface_hub as h; print(h.whoami())" "${'$'}@"; fi
                ;;
              download)
                if command -v hf >/dev/null 2>&1; then hf download "${'$'}@"; else python3 -c "import sys, huggingface_hub as h; print(h.snapshot_download(*sys.argv[1:]))" "${'$'}@"; fi
                ;;
              search)
                python3 - "${'$'}@" <<'PY'
import sys
from huggingface_hub import HfApi
query = " ".join(sys.argv[1:]).strip()
for m in HfApi().list_models(search=query or None, limit=20):
    print(m.id)
PY
                ;;
              *)
                echo "Unknown command: ${'$'}cmd (try hf-skills help)" >&2
                exit 2
                ;;
            esac
        """.trimIndent(),
    )

    val all: List<CloudCliTool> = listOf(
        CloudCliTool(
            id = "google-colab-cli",
            name = "Google Colab CLI",
            useCase = "Run notebooks and connect a remote T4 GPU runtime.",
            iconKey = "colab",
            statusCommand = """
                v=${'$'}( (command -v colab >/dev/null 2>&1 && colab --version 2>/dev/null | head -n1) || true )
                [ -n "${'$'}v" ] || v=${'$'}(python3 -m pip show google-colab-cli 2>/dev/null | sed -n 's/^Version: //p' | head -n1)
                if [ -n "${'$'}v" ]; then echo "INSTALLED:${'$'}v"; else echo MISSING; fi
            """.trimIndent(),
            installCommand = pipInstall("google-colab-cli", "keyrings.alt") + "\n" + writeHelpers(listOf(colabHelper)),
            updateCommand = pipInstall("google-colab-cli", "keyrings.alt") + "\n" + writeHelpers(listOf(colabHelper)),
            helpers = listOf(colabHelper),
        ),
        CloudCliTool(
            id = "kaggle",
            name = "Kaggle CLI",
            useCase = "Download datasets, notebooks and competition data.",
            iconKey = "kaggle",
            statusCommand = """
                v=${'$'}( (command -v kaggle >/dev/null 2>&1 && kaggle --version 2>/dev/null | head -n1) || true )
                [ -n "${'$'}v" ] || v=${'$'}(python3 -m pip show kaggle 2>/dev/null | sed -n 's/^Version: //p' | head -n1)
                if [ -n "${'$'}v" ]; then echo "INSTALLED:${'$'}v"; else echo MISSING; fi
            """.trimIndent(),
            installCommand = pipInstall("kaggle"),
            updateCommand = pipInstall("kaggle"),
        ),
        CloudCliTool(
            id = "huggingface_hub",
            name = "Hugging Face Hub",
            useCase = "Search and download models with hf + the hf-skills helper.",
            iconKey = "huggingface",
            statusCommand = """
                v=${'$'}( (command -v hf >/dev/null 2>&1 && hf version 2>/dev/null | head -n1) || true )
                [ -n "${'$'}v" ] || v=${'$'}(python3 -m pip show huggingface_hub 2>/dev/null | sed -n 's/^Version: //p' | head -n1)
                if [ -n "${'$'}v" ]; then echo "INSTALLED:${'$'}v"; else echo MISSING; fi
            """.trimIndent(),
            installCommand = pipInstall("huggingface_hub[cli]") + "\n" + writeHelpers(listOf(hfSkillsHelper)),
            updateCommand = pipInstall("huggingface_hub[cli]") + "\n" + writeHelpers(listOf(hfSkillsHelper)),
            helpers = listOf(hfSkillsHelper),
        ),
        CloudCliTool(
            id = "modal",
            name = "Modal",
            useCase = "Run serverless GPU jobs and Python functions in the cloud.",
            iconKey = "modal",
            statusCommand = """
                v=${'$'}( (command -v modal >/dev/null 2>&1 && modal --version 2>/dev/null | head -n1) || true )
                [ -n "${'$'}v" ] || v=${'$'}(python3 -m pip show modal 2>/dev/null | sed -n 's/^Version: //p' | head -n1)
                if [ -n "${'$'}v" ]; then echo "INSTALLED:${'$'}v"; else echo MISSING; fi
            """.trimIndent(),
            installCommand = pipInstall("modal"),
            updateCommand = pipInstall("modal"),
        ),
        CloudCliTool(
            id = "cloudflared",
            name = "Cloudflare Tunnel",
            useCase = "Expose a local dev server through a secure trycloudflare URL.",
            iconKey = "cloudflare",
            statusCommand = """
                if command -v cloudflared >/dev/null 2>&1; then
                  echo "INSTALLED:${'$'}(cloudflared --version 2>/dev/null | head -n1)"
                else
                  echo MISSING
                fi
            """.trimIndent(),
            installCommand = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                if ! command -v curl >/dev/null 2>&1; then apt-get update -qq && apt-get install -y -qq ca-certificates curl >/dev/null; fi
                case "${'$'}(uname -m)" in
                  aarch64|arm64) arch=arm64 ;;
                  x86_64|amd64) arch=amd64 ;;
                  armv7l|armhf) arch=arm ;;
                  *) arch=amd64 ;;
                esac
                mkdir -p /usr/local/bin
                curl -fsSL "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-${'$'}arch" -o /usr/local/bin/cloudflared
                chmod +x /usr/local/bin/cloudflared
                cloudflared --version
            """.trimIndent(),
            updateCommand = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                if ! command -v curl >/dev/null 2>&1; then apt-get update -qq && apt-get install -y -qq ca-certificates curl >/dev/null; fi
                case "${'$'}(uname -m)" in
                  aarch64|arm64) arch=arm64 ;;
                  x86_64|amd64) arch=amd64 ;;
                  armv7l|armhf) arch=arm ;;
                  *) arch=amd64 ;;
                esac
                curl -fsSL "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-${'$'}arch" -o /usr/local/bin/cloudflared
                chmod +x /usr/local/bin/cloudflared
                cloudflared --version
            """.trimIndent(),
        ),
        CloudCliTool(
            id = "gh",
            name = "GitHub CLI",
            useCase = "Clone repos, manage PRs and run Actions from the shell.",
            iconKey = "github",
            statusCommand = """
                if command -v gh >/dev/null 2>&1; then
                  echo "INSTALLED:${'$'}(gh --version 2>/dev/null | head -n1)"
                else
                  echo MISSING
                fi
            """.trimIndent(),
            installCommand = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -qq
                apt-get install -y -qq gh >/dev/null
                gh --version | head -n1
            """.trimIndent(),
            updateCommand = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -qq
                apt-get install -y -qq --only-upgrade gh >/dev/null || apt-get install -y -qq gh >/dev/null
                gh --version | head -n1
            """.trimIndent(),
        ),
    )

    fun byId(id: String): CloudCliTool? = all.firstOrNull { it.id == id }

    /** Parses the marker output of each tool's status command. */
    fun parseStatus(output: String): CloudCliStatus {
        val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val installedLine = lines.firstOrNull { it.startsWith("INSTALLED:") }
            ?: return CloudCliStatus(installed = false)
        val version = installedLine.removePrefix("INSTALLED:").trim().take(80)
        return CloudCliStatus(installed = true, version = version.ifBlank { "installed" })
    }

    fun status(context: Context, tool: CloudCliTool): CloudCliStatus {
        val (_, output) = runCatching {
            GuestProcess.run(context, tool.statusCommand, timeoutSeconds = 30)
        }.getOrElse { return CloudCliStatus(error = it.message ?: "Could not inspect the Linux environment") }
        return parseStatus(output)
    }

    fun install(context: Context, tool: CloudCliTool, update: Boolean = false): CloudCliResult {
        val command = if (update) tool.updateCommand else tool.installCommand
        val (code, output) = runCatching {
            GuestProcess.run(context, command, timeoutSeconds = 900)
        }.getOrElse { return CloudCliResult(false, it.message ?: "Install failed") }
        val tail = output.trim().takeLast(4_000)
        return CloudCliResult(code == 0, if (tail.isBlank() && code == 0) "Installed ${tool.name}" else tail)
    }
}
