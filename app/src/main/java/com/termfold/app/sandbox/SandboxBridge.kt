package com.termfold.app.sandbox

import android.content.Context
import android.util.Log
import com.termfold.app.shell.ShellPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64

/**
 * Loopback control channel for `shellforge-sandbox`, the guest command and MCP server.
 *
 * The guest cannot call `am` or start a service directly, so it talks to this small HTTP server
 * instead. As with the preview browser, the listener is bound to 127.0.0.1 and the port plus a
 * random token are written to a file in the app's private rootfs
 * (`~/.shellforge/sandbox/bridge.json`). Every request must present the token. The bridge is
 * started with the shell and is harmless when no guest asks for it.
 */
object SandboxBridge {

    private const val TAG = "SandboxBridge"
    private const val CONFIG = "root/.shellforge/sandbox/bridge.json"

    @Volatile
    private var started = false

    fun start(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val app = context.applicationContext
        SandboxRuntime.initialize(app)
        Thread({ serve(app) }, "shellforge-sandbox").apply { isDaemon = true }.start()
    }

    private fun serve(context: Context) {
        val server = runCatching {
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        }.getOrElse {
            Log.w(TAG, "Could not start the sandbox bridge", it)
            started = false
            return
        }
        val token = ByteArray(24).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        runCatching {
            val file = File(ShellPaths.rootfsDir(context), CONFIG)
            file.parentFile?.mkdirs()
            file.writeText(
                JSONObject()
                    .put("port", server.localPort)
                    .put("token", token)
                    .toString(),
            )
            file.setReadable(false, false)
            file.setReadable(true, true)
        }.onFailure { Log.w(TAG, "Could not write the sandbox config", it) }
        while (true) {
            val socket = runCatching { server.accept() }.getOrNull() ?: continue
            Thread({ handle(context, socket, token) }, "shellforge-sandbox-call")
                .apply { isDaemon = true }
                .start()
        }
    }

    private fun handle(context: Context, socket: Socket, token: String) {
        socket.use { s ->
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream())
            val headers = readHeaders(input)
            if (headers == null) {
                respond(s, JSONObject().put("ok", false).put("error", "Bad request"))
                return
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length > 1_000_000) {
                respond(s, JSONObject().put("ok", false).put("error", "Request too large"))
                return
            }
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n < 0) break
                read += n
            }
            val request = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            if (request == null) {
                respond(s, JSONObject().put("ok", false).put("error", "Bad JSON"))
                return
            }
            if (request.optString("token") != token) {
                respond(s, JSONObject().put("ok", false).put("error", "Wrong key"))
                return
            }
            val result = runCatching {
                execute(
                    context,
                    request.optString("action"),
                    request.optJSONObject("args") ?: JSONObject(),
                )
            }.getOrElse {
                JSONObject()
                    .put("ok", false)
                    .put("error", it.message ?: it.javaClass.simpleName)
            }
            respond(s, result)
        }
    }

    private fun execute(context: Context, action: String, args: JSONObject): JSONObject =
        when (action) {
            "status" -> JSONObject().put("ok", true).put("state", SandboxRuntime.statusJson(context))

            "install" -> {
                val raw = args.optString("path")
                if (raw.isBlank()) error("path is required")
                val direct = File(raw)
                val file = if (direct.isFile) {
                    direct
                } else {
                    File(ShellPaths.rootfsDir(context), raw.trimStart('/'))
                }
                if (!file.isFile) error("APK not found: $raw")
                val apk = SandboxRuntime.install(context, file).getOrThrow()
                JSONObject()
                    .put("ok", true)
                    .put("package", apk.packageName)
                    .put("label", apk.label)
                    .put("version", apk.versionName)
                    .put("min_sdk", apk.minSdk)
                    .put("size", apk.sizeBytes)
                    .put("state", SandboxRuntime.statusJson(context))
            }

            "run" -> {
                var packageName = args.optString("package")
                val apkArg = args.optString("apk_path").ifBlank { packageName }
                val direct = File(apkArg)
                val apkFile = if (direct.isFile) {
                    direct
                } else {
                    File(ShellPaths.rootfsDir(context), apkArg.trimStart('/'))
                }
                if (apkFile.isFile) {
                    // `run <apk>` stages first, so the CLI can launch a freshly built APK without
                    // a separate install command.
                    val apk = SandboxRuntime.install(context, apkFile).getOrThrow()
                    packageName = apk.packageName
                }
                if (packageName.isBlank()) error("package or apk_path is required")
                val slot = args.optString("slot").takeIf { it.isNotBlank() }
                val force = args.optBoolean("force", false)
                val running = SandboxRuntime.run(context, packageName, slot, force).getOrThrow()
                JSONObject()
                    .put("ok", true)
                    .put("package", running.packageName)
                    .put("slot", running.slot)
                    .put("label", SandboxController.slotLabel(running.slot))
                    .put("state", SandboxRuntime.statusJson(context))
            }

            "stop" -> {
                val target = args.optString("package").ifBlank { args.optString("slot") }
                if (target.isBlank()) error("package or slot is required")
                val stopped = SandboxRuntime.stop(context, target)
                JSONObject()
                    .put("ok", true)
                    .put("stopped", JSONArray(stopped))
                    .put("state", SandboxRuntime.statusJson(context))
            }

            "crash_log" -> {
                val packageName = args.optString("package")
                val limit = args.optInt("limit", 40)
                val lines = SandboxRuntime.logs(context, packageName, limit)
                JSONObject()
                    .put("ok", true)
                    .put("package", packageName)
                    .put("log", SandboxLogStore.eventsFile(context).absolutePath)
                    .put("guest_log", SandboxLogStore.GUEST_DIR.trimStart('/') + "/events.jsonl")
                    .put("lines", JSONArray(lines))
                    .put("state", SandboxRuntime.statusJson(context))
            }

            "screenshot" -> {
                val packageName = args.optString("package")
                    .ifBlank { SandboxRuntime.activeSlot()?.packageName.orEmpty() }
                if (packageName.isBlank()) error("package is required when no slot is running")
                val frame = SandboxRuntime.screenshot(context, packageName).getOrThrow()
                val snapshot = File(
                    SandboxLogStore.snapshotsDir(context),
                    packageName.replace(Regex("[^A-Za-z0-9._-]"), "_") +
                        "-" + System.currentTimeMillis() + ".png",
                )
                snapshot.writeBytes(frame)
                JSONObject()
                    .put("ok", true)
                    .put("package", packageName)
                    .put("mime", "image/png")
                    .put("snapshot", SandboxLogStore.GUEST_SNAPSHOTS + "/" + snapshot.name)
                    .put("png_base64", Base64.getEncoder().encodeToString(frame))
            }

            "input" -> {
                val packageName = args.optString("package")
                if (packageName.isBlank()) error("package is required")
                val inputAction = args.optString("input")
                if (inputAction.isBlank()) error("input action is required")
                val inputArgs = args.optJSONObject("input_args") ?: JSONObject()
                val result = SandboxRuntime.input(
                    context,
                    packageName,
                    inputAction,
                    inputArgs.toString(),
                ).getOrThrow()
                JSONObject()
                    .put("ok", true)
                    .put("package", packageName)
                    .put("action", inputAction)
                    .put("result", result)
            }

            else -> JSONObject()
                .put("ok", false)
                .put("error", "Unknown action '$action'")
        }

    private fun respond(socket: Socket, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val header = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        runCatching {
            socket.getOutputStream().use { out ->
                out.write(header)
                out.write(body)
                out.flush()
            }
        }
    }

    /** Reads the request line and headers; only Content-Length is needed. */
    private fun readHeaders(input: BufferedInputStream): Map<String, String>? {
        val out = mutableMapOf<String, String>()
        val line = StringBuilder()
        var total = 0
        while (true) {
            val c = input.read()
            if (c < 0) return null
            total++
            if (total > 16_384) return null
            if (c == '\r'.code) continue
            if (c == '\n'.code) {
                if (line.isEmpty()) return out
                val text = line.toString()
                line.setLength(0)
                val colon = text.indexOf(':')
                if (colon > 0) {
                    out[text.substring(0, colon).trim().lowercase()] = text.substring(colon + 1).trim()
                }
            } else {
                line.append(c.toChar())
            }
        }
    }
}
