package com.termfold.app.sandbox

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Owns the screenshot/input target inside one `:sandbox_pN` process.
 *
 * Normally [SandboxInstrumentation] lets Android's ActivityThread create and attach the guest;
 * [registerHosted] then points this object at that live Activity. The older manual path in
 * [attach] is kept as a guarded fallback: it instantiates the guest from the guest class loader,
 * attaches it to the stub's real token and adds its decor to the stub container. Both paths use
 * the same PixelCopy/MotionEvent/KeyEvent bridge, with every private-API failure logged per stage.
 */
object SandboxGuestHost {

    private const val TAG = "SandboxGuestHost"

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var host: Activity? = null

    @Volatile
    private var guest: Activity? = null

    @Volatile
    private var started = false

    @Volatile
    private var resumed = false

    @Volatile
    private var attached = CountDownLatch(1)

    fun attach(
        hostActivity: Activity,
        container: FrameLayout,
        guest: SandboxGuest,
        savedInstanceState: Bundle?,
    ): Boolean {
        val guestActivity = try {
            createGuestActivity(hostActivity, guest, savedInstanceState)
        } catch (error: Throwable) {
            log(guest, "activity", "fallback: guest Activity creation failed: ${describe(error)}")
            attached.countDown()
            return false
        }
        val decor = runCatching { guestActivity.window.decorView }.getOrNull()
        if (decor == null) {
            log(guest, "activity", "fallback: guest window has no decor view")
            attached.countDown()
            return false
        }
        decor.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        container.addView(decor)
        host = hostActivity
        this.guest = guestActivity
        started = false
        resumed = false
        attached.countDown()
        log(
            guest,
            "activity",
            "ok hosted ${guest.launcherName} in ${hostActivity.javaClass.simpleName}",
        )
        return true
    }

    /**
     * Registers a guest Activity that Android itself created and attached through
     * [SandboxInstrumentation]. Its window is already the real task window, so screenshot/input
     * can target [activity] directly; lifecycle forwarding stays with ActivityThread.
     */
    fun registerHosted(activity: Activity, guest: SandboxGuest) {
        host = activity
        this.guest = activity
        started = false
        resumed = false
        attached.countDown()
        log(guest, "display", "ok hosted ${guest.launcherName} as the real task window")
    }

    /** Clears the screenshot/input target when ActivityThread destroys the hosted guest. */
    fun unregister(activity: Activity) {
        if (host !== activity) return
        host = null
        guest = null
        started = false
        resumed = false
        attached = CountDownLatch(1)
    }

    /** True once the guest decor is part of the visible window hierarchy. */
    fun isAttached(): Boolean {
        val activity = guest ?: return false
        return runCatching {
            activity.window?.decorView?.isAttachedToWindow == true
        }.getOrDefault(false)
    }

    /** Forwarded from the stub's `onResume`. */
    fun resume() {
        val activity = guest ?: return
        if (resumed) return
        if (!started) {
            started = true
            lifecycle(activity, "onStart")
        }
        resumed = true
        lifecycle(activity, "onResume")
    }

    /** Forwarded from the stub's `onPause`. */
    fun pause() {
        val activity = guest ?: return
        if (resumed) {
            resumed = false
            lifecycle(activity, "onPause")
        }
        if (started) {
            started = false
            lifecycle(activity, "onStop")
        }
    }

    /** Returns true when a guest is attached and received the back press. */
    fun back(): Boolean {
        val activity = guest ?: return false
        @Suppress("DEPRECATION")
        return runCatching { activity.onBackPressed() }.isSuccess
    }

    fun detach(hostActivity: Activity) {
        if (host !== hostActivity) return
        val activity = guest
        val wasResumed = resumed
        val wasStarted = started
        guest = null
        started = false
        resumed = false
        host = null
        attached = CountDownLatch(1)
        if (activity != null) {
            if (wasResumed) lifecycle(activity, "onPause")
            if (wasStarted) lifecycle(activity, "onStop")
            lifecycle(activity, "onDestroy")
        }
    }

    fun currentGuest(): Activity? = guest

    /**
     * Captures the live stub window. PixelCopy sees hardware surfaces (including a guest
     * SurfaceView); drawing the decor view into a software canvas is the API-stable fallback.
     */
    fun screenshot(): ByteArray? {
        val hostActivity = awaitHost() ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // PixelCopy delivers asynchronously, so it cannot be used synchronously here. Drawing
            // the decor view is immediate and still captures normal guest UI; the service calls
            // screenshot() from its control thread, where the PixelCopy path below is used.
            return drawFallback(hostActivity)
        }
        val latch = CountDownLatch(1)
        var png: ByteArray? = null
        main.post {
            try {
                captureOnMainAsync(hostActivity) { bytes ->
                    png = bytes
                    latch.countDown()
                }
            } catch (error: Throwable) {
                Log.w(TAG, "Screenshot failed", error)
                latch.countDown()
            }
        }
        if (!latch.await(7, TimeUnit.SECONDS)) {
            Log.w(TAG, "Screenshot timed out")
            return null
        }
        return png
    }

    /** Dispatches one of the `sandbox_input` actions on the UI thread. */
    fun input(action: String, argsJson: String): String? {
        val hostActivity = awaitHost() ?: return null
        return onMain(4_000) { dispatchInput(hostActivity, action, JSONObject(argsJson)) }
    }

    private fun awaitHost(): Activity? {
        host?.let { return it }
        // Never block the main thread waiting for the main thread to attach the guest.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runCatching { attached.await(4, TimeUnit.SECONDS) }
        }
        return host
    }

    private fun createGuestActivity(
        hostActivity: Activity,
        guest: SandboxGuest,
        savedInstanceState: Bundle?,
    ): Activity {
        val thread = activityThread()
        val instrumentation = instrumentation(thread) ?: Instrumentation()
        val token = activityToken(hostActivity)
            ?: error("The stub Activity has no ActivityManager token")
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(guest.packageName, guest.launcherName)
        val activity = try {
            instrumentation.newActivity(guest.loader, guest.launcherName, intent)
        } catch (error: Throwable) {
            log(
                guest,
                "activity",
                "Instrumentation.newActivity failed (${describe(error)}); using constructor",
            )
            val type = Class.forName(guest.launcherName, true, guest.loader)
                .asSubclass(Activity::class.java)
            type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }
        val theme = guest.activityInfo.theme.takeIf { it != 0 }
            ?: guest.applicationInfo.theme
        val context = SandboxGuestContext(hostActivity, guest, theme)
        if (theme != 0) runCatching { activity.setTheme(theme) }
        attachGuest(
            activity = activity,
            context = context,
            thread = thread,
            instrumentation = instrumentation,
            token = token,
            guest = guest,
            intent = intent,
        )
        if (theme != 0) activity.setTheme(theme)
        lifecycle(activity, "onCreate", savedInstanceState)
        return activity
    }

    /**
     * `Activity.onCreate` and the other lifecycle methods are protected. The host is not their
     * subclass, so each call goes through reflection with a clear per-stage log if a release
     * changes the method. `onBackPressed` stays a normal public call.
     */
    private fun lifecycle(activity: Activity, method: String, vararg args: Any?) {
        runCatching {
            val target = if (args.isEmpty()) {
                Activity::class.java.getDeclaredMethod(method)
            } else {
                Activity::class.java.getDeclaredMethod(
                    method,
                    Bundle::class.java,
                )
            }
            target.isAccessible = true
            if (args.isEmpty()) target.invoke(activity) else target.invoke(activity, *args)
        }.onFailure {
            Log.w(TAG, "Guest $method failed", it)
        }
    }

    /**
     * Calls the platform's `Activity.attach`. The parameter list changed several times (Window,
     * NonConfigurationInstances, referrer, IVoiceInteractor, ActivityConfigChanges), so the
     * method is matched by name and every argument is supplied by its declared type. The exact
     * signature is written to events.jsonl if a future release adds a required type we do not
     * know yet; the slot stays alive and the UI reports the fallback.
     */
    private fun attachGuest(
        activity: Activity,
        context: Context,
        thread: Any?,
        instrumentation: Instrumentation,
        token: IBinder,
        guest: SandboxGuest,
        intent: Intent,
    ) {
        val methods = SandboxHiddenApi.activityMethods()
            ?: Activity::class.java.declaredMethods.toList()
        val method = methods
            .filter { it.name == "attach" && it.parameterTypes.firstOrNull() == Context::class.java }
            .maxByOrNull { it.parameterCount }
            ?: error("Activity.attach(Context, ...) was not found")
        val signature = method.parameterTypes.joinToString(", ") { it.name }
        // The first IBinder in attach() is the ActivityManager token. API 31+ adds a second
        // IBinder (the autofill assist token); passing the activity token there would mislabel
        // the window, so only the first binder slot receives it.
        var tokenAssigned = false
        val args = method.parameterTypes.map { type ->
            if (type == IBinder::class.java) {
                if (tokenAssigned) null else token.also { tokenAssigned = true }
            } else {
                argumentFor(
                    type = type,
                    context = context,
                    thread = thread,
                    instrumentation = instrumentation,
                    guest = guest,
                    intent = intent,
                )
            }
        }.toTypedArray()
        try {
            method.isAccessible = true
            method.invoke(activity, *args)
            log(guest, "activity", "ok Activity.attach($signature)")
        } catch (error: Throwable) {
            log(
                guest,
                "activity",
                "fallback: Activity.attach($signature) failed: ${describe(error)}",
            )
            throw error
        }
    }

    private fun argumentFor(
        type: Class<*>,
        context: Context,
        thread: Any?,
        instrumentation: Instrumentation,
        guest: SandboxGuest,
        intent: Intent,
    ): Any? = when {
        type == Context::class.java -> context
        type.name == "android.app.ActivityThread" -> thread
        type == Instrumentation::class.java -> instrumentation
        type == Application::class.java -> guest.application
        type == Intent::class.java -> intent
        type == ActivityInfo::class.java -> guest.activityInfo
        type == CharSequence::class.java -> runCatching {
            guest.activityInfo.loadLabel(guest.context.packageManager)
        }.getOrDefault(guest.packageName)
        type == Configuration::class.java -> guest.resources.configuration
        type == Window::class.java -> null
        type == Activity::class.java -> null
        type == String::class.java -> null
        type == Boolean::class.javaPrimitiveType -> false
        type == Int::class.javaPrimitiveType -> 0
        type == Long::class.javaPrimitiveType -> 0L
        type == Float::class.javaPrimitiveType -> 0f
        type == Double::class.javaPrimitiveType -> 0.0
        else -> null
    }

    private fun activityThread(): Any? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentActivityThread")
            .apply { isAccessible = true }
            .invoke(null)
    }.getOrNull()

    private fun instrumentation(thread: Any?): Instrumentation? = runCatching {
        val type = Class.forName("android.app.ActivityThread")
        type.getDeclaredField("mInstrumentation").apply { isAccessible = true }.get(thread)
            as? Instrumentation
    }.getOrNull()

    private fun activityToken(host: Activity): IBinder? = runCatching {
        Activity::class.java.getDeclaredField("mToken").apply { isAccessible = true }
            .get(host) as? IBinder
    }.getOrNull()

    private fun drawFallback(hostActivity: Activity): ByteArray? {
        return runCatching {
            val decor = hostActivity.window.decorView
            val width = decor.width.takeIf { it > 0 } ?: return@runCatching null
            val height = decor.height.takeIf { it > 0 } ?: return@runCatching null
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            decor.draw(Canvas(bitmap))
            compress(bitmap)
        }.getOrNull()
    }

    private fun captureOnMainAsync(hostActivity: Activity, done: (ByteArray?) -> Unit) {
        val decor = hostActivity.window.decorView
        val width = decor.width.takeIf { it > 0 }
            ?: hostActivity.resources.displayMetrics.widthPixels
        val height = decor.height.takeIf { it > 0 }
            ?: hostActivity.resources.displayMetrics.heightPixels
        if (width <= 0 || height <= 0) {
            done(null)
            return
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        fun fallback() {
            runCatching { decor.draw(Canvas(bitmap)) }
            done(compress(bitmap))
        }
        try {
            PixelCopy.request(
                hostActivity.window,
                bitmap,
                { result ->
                    if (result == PixelCopy.SUCCESS) done(compress(bitmap)) else fallback()
                },
                main,
            )
        } catch (error: Throwable) {
            Log.w(TAG, "PixelCopy unavailable; drawing the decor view", error)
            fallback()
        }
    }

    private fun compress(bitmap: Bitmap): ByteArray? = runCatching {
        ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }
    }.getOrNull()

    private fun dispatchInput(hostActivity: Activity, action: String, args: JSONObject): String {
        val guest = guest ?: error("The guest Activity is not attached")
        when (action) {
            "tap" -> {
                val x = args.requiredFloat("x")
                val y = args.requiredFloat("y")
                tap(guest, x, y)
            }
            "swipe" -> {
                swipe(
                    guest = guest,
                    x1 = args.requiredFloat("x"),
                    y1 = args.requiredFloat("y"),
                    x2 = args.requiredFloat("x2"),
                    y2 = args.requiredFloat("y2"),
                    duration = args.optInt("duration", 300).coerceIn(16, 5_000),
                )
            }
            "text" -> text(guest, args.optString("text"))
            "back" -> {
                @Suppress("DEPRECATION")
                guest.onBackPressed()
            }
            "home" -> hostActivity.moveTaskToBack(true)
            "enter" -> key(guest, KeyEvent.KEYCODE_ENTER)
            "keyevent" -> key(guest, parseKey(args.opt("keyevent")))
            else -> error("Unknown input action '$action'")
        }
        return JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("width", guest.window.decorView.width)
            .put("height", guest.window.decorView.height)
            .toString()
    }

    private fun tap(guest: Activity, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, x, y, 0)
        try {
            guest.dispatchTouchEvent(down)
            guest.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun swipe(guest: Activity, x1: Float, y1: Float, x2: Float, y2: Float, duration: Int) {
        val start = SystemClock.uptimeMillis()
        val steps = (duration / 16).coerceIn(2, 120)
        val down = MotionEvent.obtain(start, start, MotionEvent.ACTION_DOWN, x1, y1, 0)
        guest.dispatchTouchEvent(down)
        down.recycle()
        for (step in 1..steps) {
            val fraction = step.toFloat() / steps
            val eventTime = start + (duration * fraction).toLong()
            val move = MotionEvent.obtain(
                start,
                eventTime,
                MotionEvent.ACTION_MOVE,
                x1 + (x2 - x1) * fraction,
                y1 + (y2 - y1) * fraction,
                0,
            )
            guest.dispatchTouchEvent(move)
            move.recycle()
        }
        val end = start + duration
        val up = MotionEvent.obtain(end, end, MotionEvent.ACTION_UP, x2, y2, 0)
        guest.dispatchTouchEvent(up)
        up.recycle()
    }

    private fun text(guest: Activity, value: String) {
        if (value.isEmpty()) error("text is required")
        val decor = guest.window.decorView
        val focused = decor.findFocus() ?: decor
        val editorInfo = EditorInfo()
        val connection = runCatching { focused.onCreateInputConnection(editorInfo) }.getOrNull()
        if (connection != null) {
            val committed = runCatching {
                connection.commitText(value, 1)
                connection.finishComposingText()
            }.isSuccess
            if (committed) return
        }
        val events = runCatching {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
                .getEvents(value.toCharArray())
        }.getOrNull()
        if (events.isNullOrEmpty()) {
            error("No focused text field accepted '$value'")
        }
        events.forEach { event ->
            runCatching {
                guest.dispatchKeyEvent(event)
            }.onFailure { error ->
                Log.w(TAG, "Key event dispatch failed for ${event.keyCode}", error)
            }
        }
    }

    private fun key(guest: Activity, keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now + 1, KeyEvent.ACTION_UP, keyCode, 0)
        guest.dispatchKeyEvent(down)
        guest.dispatchKeyEvent(up)
    }

    private fun parseKey(raw: Any?): Int {
        if (raw is Number) return raw.toInt()
        val text = raw?.toString()?.trim().orEmpty()
        text.toIntOrNull()?.let { return it }
        val name = text.removePrefix("KEYCODE_").uppercase()
        return when (name) {
            "BACK" -> KeyEvent.KEYCODE_BACK
            "HOME" -> KeyEvent.KEYCODE_HOME
            "ENTER" -> KeyEvent.KEYCODE_ENTER
            "TAB" -> KeyEvent.KEYCODE_TAB
            "ESCAPE", "ESC" -> KeyEvent.KEYCODE_ESCAPE
            "SPACE" -> KeyEvent.KEYCODE_SPACE
            "DEL", "FORWARD_DEL" -> KeyEvent.KEYCODE_FORWARD_DEL
            "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
            "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "VOLUME_UP" -> KeyEvent.KEYCODE_VOLUME_UP
            "VOLUME_DOWN" -> KeyEvent.KEYCODE_VOLUME_DOWN
            "POWER" -> KeyEvent.KEYCODE_POWER
            "MENU" -> KeyEvent.KEYCODE_MENU
            "APP_SWITCH", "RECENTS" -> KeyEvent.KEYCODE_APP_SWITCH
            else -> error("Unknown keyevent '$text'")
        }
    }

    private fun JSONObject.requiredFloat(key: String): Float {
        if (!has(key)) error("$key is required")
        val value = optDouble(key, Double.NaN)
        if (value.isNaN()) error("$key is not a number")
        return value.toFloat()
    }

    private fun onMain(timeoutMs: Long, block: () -> String): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).getOrElse {
                Log.w(TAG, "Input failed", it)
                null
            }
        }
        val latch = CountDownLatch(1)
        var result: String? = null
        main.post {
            try {
                result = block()
            } catch (error: Throwable) {
                Log.w(TAG, "Input failed", error)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        return result
    }

    private fun log(guest: SandboxGuest, stage: String, message: String) {
        Log.i(TAG, "[$stage] $message")
        runCatching {
            SandboxLogStore.record(guest.context, guest.slot, guest.packageName, stage, message)
        }
    }

    private fun describe(error: Throwable): String = buildString {
        append(error.javaClass.name)
        error.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(300)) }
        val cause = error.cause
        if (cause != null && cause !== error) {
            append(" <- ").append(cause.javaClass.name)
            cause.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(200)) }
        }
    }
}
