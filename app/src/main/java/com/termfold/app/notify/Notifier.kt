package com.termfold.app.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.termfold.app.BubbleActivity
import com.termfold.app.BuildConfig
import com.termfold.app.MainActivity
import com.termfold.app.R

/**
 * Everything ShellForge posts to the notification shade:
 *
 *  - "finished" and "needs you" alerts for agents and shells working in the background;
 *  - the bubble: the whole app floating over other apps, opened where the user left off;
 *  - the quiet ongoing notification of [KeepAliveService], which keeps sessions running.
 */
object Notifier {

    val EXTRA_FOLDER = "${BuildConfig.APPLICATION_ID}.extra.FOLDER"
    val EXTRA_SESSION = "${BuildConfig.APPLICATION_ID}.extra.SESSION"
    val EXTRA_ADB_SETTINGS = "${BuildConfig.APPLICATION_ID}.extra.ADB_SETTINGS"
    val EXTRA_ANDROID_TESTING = "${BuildConfig.APPLICATION_ID}.extra.ANDROID_TESTING"
    val EXTRA_SANDBOX_LOGS = "${BuildConfig.APPLICATION_ID}.extra.SANDBOX_LOGS"
    val EXTRA_LOCAL_MODELS = "${BuildConfig.APPLICATION_ID}.extra.LOCAL_MODELS"

    private const val CHANNEL_DONE = "agent_done"
    private const val CHANNEL_ATTENTION = "agent_attention"
    private const val CHANNEL_BUBBLE = "bubble"
    private const val CHANNEL_CRASH = "crash_captured"
    const val CHANNEL_RUNNING = "running"
    const val CHANNEL_LOCAL_LLM = "local_llm"

    private const val BUBBLE_ID = 1001
    const val RUNNING_ID = 1002
    const val LOCAL_MODELS_ID = 1003
    private const val LOCAL_RECOVERY_ID = 1004
    private const val LOCAL_RECOVERY_TAG = "local_llm_recovery"
    private const val CRASH_ID = 2001
    private const val SHORTCUT_ID = "shellforge"

    private const val PREFS = "termfold_prefs"
    private const val KEY_BUBBLES = "bubble_on_leave"
    private const val KEY_NOTIFY = "notify_when_done"

    // ---- Preferences --------------------------------------------------------------------------

    fun bubblesEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_BUBBLES, true)
    fun setBubblesEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_BUBBLES, on).apply()
        if (!on) cancelBubble(context)
    }

    fun notificationsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_NOTIFY, true)
    fun setNotificationsEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTIFY, on).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- Channels -----------------------------------------------------------------------------

    /**
     * Creates the channels. On Android 13+ the first channel an app creates while on screen is
     * what makes the system ask for the notification permission, so this runs from the activity.
     */
    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_DONE, context.getString(R.string.channel_done), NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = context.getString(R.string.channel_done_desc) },
                NotificationChannel(CHANNEL_ATTENTION, context.getString(R.string.channel_attention), NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = context.getString(R.string.channel_attention_desc) },
                NotificationChannel(CHANNEL_CRASH, context.getString(R.string.channel_crash), NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = context.getString(R.string.channel_crash_desc) },
                NotificationChannel(CHANNEL_BUBBLE, context.getString(R.string.channel_bubble), NotificationManager.IMPORTANCE_DEFAULT)
                    .apply {
                        description = context.getString(R.string.channel_bubble_desc)
                        setSound(null, null)
                        enableVibration(false)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setAllowBubbles(true)
                    },
                NotificationChannel(CHANNEL_RUNNING, context.getString(R.string.channel_running), NotificationManager.IMPORTANCE_LOW)
                    .apply {
                        description = context.getString(R.string.channel_running_desc)
                        setShowBadge(false)
                    },
                NotificationChannel(CHANNEL_LOCAL_LLM, context.getString(R.string.channel_local_llm), NotificationManager.IMPORTANCE_LOW)
                    .apply {
                        description = context.getString(R.string.channel_local_llm_desc)
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                    },
            ),
        )
    }

    fun canNotify(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    // ---- Alerts -------------------------------------------------------------------------------

    /** An agent or shell finished its work. Tapping opens that session. */
    fun notifyFinished(context: Context, sessionKey: String, title: String, text: String) {
        post(context, CHANNEL_DONE, sessionKey, title, text)
    }

    /** An agent is waiting on the user (a permission prompt, or the terminal bell). */
    fun notifyAttention(context: Context, sessionKey: String, title: String, text: String) {
        post(context, CHANNEL_ATTENTION, sessionKey, title, text)
    }

    /**
     * A debug build using ShellForge's zero-ADB bridge crashed. The report is already on disk;
     * this alert gets the user into the crash list without opening ADB or a log viewer.
     */
    fun notifyCrash(
        context: Context,
        packageName: String,
        appVersion: String,
        threadName: String,
        stackTrace: String,
    ) {
        // The receiver may start this process without MainActivity ever running.
        ensureChannels(context)
        if (!notificationsEnabled(context) || !canNotify(context)) return
        val app = packageName.ifBlank { context.getString(R.string.unknown_app) }
        val firstLine = stackTrace.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val detail = buildString {
            if (appVersion.isNotBlank()) append(appVersion)
            if (threadName.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(context.getString(R.string.android_testing_crash_thread, threadName))
            }
            if (firstLine.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append(firstLine.take(500))
            }
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_CRASH)
            .setSmallIcon(R.drawable.ic_stat_termfold)
            .setColor(0xFFFF7A2E.toInt())
            .setContentTitle(context.getString(R.string.notify_crash_title, app))
            .setContentText(context.getString(R.string.notify_crash_body))
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail.ifBlank { context.getString(R.string.notify_crash_body) }))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(
                openIntent(
                    context = context,
                    place = null,
                    requestCode = CRASH_ID + app.hashCode(),
                    androidTesting = true,
                ),
            )
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(CRASH_ID + app.hashCode(), notification) }
    }

    /** The user opened the session; its alert has served its purpose. */
    fun cancelFor(context: Context, sessionKey: String) {
        NotificationManagerCompat.from(context).cancel(sessionKey, 0)
    }

    private fun post(context: Context, channel: String, sessionKey: String, title: String, text: String) {
        if (!notificationsEnabled(context) || !canNotify(context)) return
        val place = placeOf(sessionKey) ?: return
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_termfold)
            .setColor(0xFFFF7A2E.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(if (channel == CHANNEL_DONE) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, place, requestCode = sessionKey.hashCode()))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(sessionKey, 0, notification) }
    }

    // ---- The bubble ---------------------------------------------------------------------------

    /** Whether Android will actually show TermFold as a bubble right now. */
    fun bubblesAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (nm.bubblePreference) {
                NotificationManager.BUBBLE_PREFERENCE_ALL -> true
                NotificationManager.BUBBLE_PREFERENCE_SELECTED ->
                    nm.getNotificationChannel(CHANNEL_BUBBLE, SHORTCUT_ID)?.canBubble() == true
                else -> false
            }
        } else {
            @Suppress("DEPRECATION")
            nm.areBubblesAllowed()
        }
    }

    /** Android's own screen where the user lets TermFold float as a bubble. */
    fun bubbleSettingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * Floats the app as a bubble that opens at [place]. When Android lets TermFold bubble, only
     * the bubble appears; when the user has limited bubbles to chosen conversations, the
     * notification shows in the shade too, where its bubble button turns it into one.
     */
    private val bubbleWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "bubble").apply { isDaemon = true } }

    /**
     * Posting the bubble talks to the system three times (shortcut, icon, notification) and is
     * called while the user is already leaving the app, so it runs on its own thread; the screen
     * transition is never held up by it. One worker keeps show and cancel in order.
     */
    fun showBubble(context: Context, place: AppPresence.Place, label: String, expand: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !bubblesEnabled(context) || !canNotify(context)) return
        val app = context.applicationContext
        bubbleWorker.execute { runCatching { postBubble(app, place, false, label, expand) } }
    }

    /**
     * A bubble that opens Settings → Device testing → ADB Test Device. Unlike a chat bubble this
     * has no folder to return to; the intent only carries the screen to open, so the user can
     * keep the pairing fields over Android's own Wireless debugging page.
     */
    fun showAdbSettingsBubble(context: Context, label: String, expand: Boolean = true) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !bubblesEnabled(context) || !canNotify(context)) return
        val app = context.applicationContext
        bubbleWorker.execute { runCatching { postBubble(app, null, true, label, expand) } }
    }

    private fun postBubble(context: Context, place: AppPresence.Place?, adbSettings: Boolean, label: String, expand: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !bubblesEnabled(context) || !canNotify(context)) return
        val app = Person.Builder()
            .setName(context.getString(R.string.app_name))
            .setIcon(bubbleIcon(context))
            .setBot(true)
            .setImportant(true)
            .setKey(SHORTCUT_ID)
            .build()

        // Bubbles belong to conversations, and a conversation is a long-lived shortcut.
        runCatching {
            ShortcutManagerCompat.pushDynamicShortcut(
                context,
                ShortcutInfoCompat.Builder(context, SHORTCUT_ID)
                    .setShortLabel(context.getString(R.string.app_name))
                    .setLongLived(true)
                    .setIcon(bubbleIcon(context))
                    .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                    .setPerson(app)
                    .setIsConversation()
                    .build(),
            )
        }

        val bubbleIntent = Intent(context, BubbleActivity::class.java).setAction(Intent.ACTION_VIEW)
        if (adbSettings) {
            bubbleIntent.putExtra(EXTRA_ADB_SETTINGS, true)
        } else if (place != null) {
            bubbleIntent.putExtra(EXTRA_FOLDER, place.folderId).putExtra(EXTRA_SESSION, place.sessionId)
        }
        val bubblePending = PendingIntent.getActivity(
            context,
            BUBBLE_ID,
            bubbleIntent,
            // Android requires a bubble's intent to be mutable.
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
        )
        val allowed = bubblesAllowed(context)
        val metadata = NotificationCompat.BubbleMetadata.Builder(
            bubblePending,
            bubbleIcon(context),
        )
            .setDesiredHeight(640)
            .setAutoExpandBubble(expand)
            .setSuppressNotification(allowed)
            .build()

        val you = Person.Builder().setName(context.getString(R.string.bubble_you)).build()
        val notification = NotificationCompat.Builder(context, CHANNEL_BUBBLE)
            .setSmallIcon(R.drawable.ic_stat_termfold)
            .setColor(0xFFFF7A2E.toInt())
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(label)
            .setStyle(
                NotificationCompat.MessagingStyle(you)
                    .addMessage(label, System.currentTimeMillis(), app),
            )
            .setShortcutId(SHORTCUT_ID)
            .setLocusId(androidx.core.content.LocusIdCompat(SHORTCUT_ID))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setBubbleMetadata(metadata)
            .setContentIntent(openIntent(context, place, requestCode = BUBBLE_ID + 1, adbSettings = adbSettings))
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(BUBBLE_ID, notification) }
    }

    private var bubbleBitmap: android.graphics.Bitmap? = null

    /**
     * The bubble's face: a round dark disc with the logo well inside it. Android crops a bubble's
     * icon to a circle, and the launcher icon fills its whole square, so used as it is the logo
     * touched the edge and the bubble looked square. This is an adaptive-icon bitmap (the system
     * masks the middle 72 of its 108 units) with the disc painted to exactly that size, so the
     * result is round even where the system does not mask.
     */
    private fun bubbleIcon(context: Context): IconCompat {
        val bitmap = bubbleBitmap ?: runCatching {
            val size = 432
            val out = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(out)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.color = androidx.core.content.ContextCompat.getColor(context, R.color.icon_bg)
            canvas.drawCircle(size / 2f, size / 2f, size * 72f / 108f / 2f, paint)
            val logo = android.graphics.BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher_foreground)
            if (logo != null) {
                // The launcher artwork is already inset; shrink it so the logo sits clearly inside the disc.
                val side = (size * 0.70f).toInt()
                val scaled = android.graphics.Bitmap.createScaledBitmap(logo, side, side, true)
                canvas.drawBitmap(scaled, (size - side) / 2f, (size - side) / 2f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            }
            out
        }.getOrNull()
        if (bitmap == null) return IconCompat.createWithResource(context, R.mipmap.ic_launcher)
        bubbleBitmap = bitmap
        return IconCompat.createWithAdaptiveBitmap(bitmap)
    }

    private const val BROWSER_REQUEST_TAG = "browser-request"

    /**
     * An agent wants the browser while no TermFold window is showing. Tells the user, and tries to
     * bring the bubble up opened; tapping the notification opens the app where they left off.
     */
    fun askForBrowser(context: Context) {
        val place = AppPresence.place
        if (place != null) runCatching { showBubble(context, place, AppPresence.label.ifBlank { context.getString(R.string.app_name) }, expand = true) }
        if (!canNotify(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_stat_termfold)
            .setColor(0xFFFF7A2E.toInt())
            .setContentTitle(context.getString(R.string.notify_browser_title))
            .setContentText(context.getString(R.string.notify_browser_body))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, place, requestCode = BUBBLE_ID + 2))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(BROWSER_REQUEST_TAG, 0, notification) }
    }

    fun cancelBrowserRequest(context: Context) {
        NotificationManagerCompat.from(context).cancel(BROWSER_REQUEST_TAG, 0)
    }

    fun cancelBubble(context: Context) {
        val app = context.applicationContext
        bubbleWorker.execute { runCatching { NotificationManagerCompat.from(app).cancel(BUBBLE_ID) } }
    }

    // ---- Intents ------------------------------------------------------------------------------

    /** Opens the main window at [place], reusing it when it is already running. */
    fun openIntent(
        context: Context,
        place: AppPresence.Place?,
        requestCode: Int,
        adbSettings: Boolean = false,
        androidTesting: Boolean = false,
        localModels: Boolean = false,
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (adbSettings) {
            intent.putExtra(EXTRA_ADB_SETTINGS, true)
        } else if (androidTesting) {
            intent.putExtra(EXTRA_ANDROID_TESTING, true)
        } else if (localModels) {
            intent.putExtra(EXTRA_LOCAL_MODELS, true)
        } else if (place != null) {
            intent.putExtra(EXTRA_FOLDER, place.folderId).putExtra(EXTRA_SESSION, place.sessionId)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun placeFrom(intent: Intent?): AppPresence.Place? {
        val folder = intent?.getStringExtra(EXTRA_FOLDER) ?: return null
        return AppPresence.Place(folder, intent.getStringExtra(EXTRA_SESSION))
    }

    /**
     * The isolated Local Models engine died (usually Android's LMKD freeing RAM while the model
     * was resident). The model file and last load config are still on disk, so offer a one-tap
     * reload in the notification and send taps to Settings -> Local Models for the full state.
     */
    fun notifyLocalModelStopped(context: Context) {
        if (!notificationsEnabled(context) || !canNotify(context)) return
        ensureChannels(context)
        val reload = PendingIntent.getForegroundService(
            context,
            LOCAL_RECOVERY_ID,
            Intent(context, com.termfold.app.llm.LocalLlmService::class.java)
                .setAction(com.termfold.app.llm.LocalLlmService.ACTION_RELOAD),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_stat_termfold)
            .setColor(0xFFFF7A2E.toInt())
            .setContentTitle(context.getString(R.string.local_models_stopped_title))
            .setContentText(context.getString(R.string.local_models_stopped_body))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.local_models_stopped_body)))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, null, requestCode = LOCAL_RECOVERY_ID, localModels = true))
            .addAction(0, context.getString(R.string.local_models_reload), reload)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(LOCAL_RECOVERY_TAG, 0, notification) }
    }

    fun cancelLocalModelStopped(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(LOCAL_RECOVERY_TAG, 0) }
    }

    /** Cancels both the ongoing Local Models notification and any crashed/LMKD recovery alert. */
    fun cancelAllLocalModels(context: Context) {
        cancelLocalModelStopped(context)
        runCatching { NotificationManagerCompat.from(context).cancel(LOCAL_MODELS_ID) }
    }

    /** Session keys are "folderId/sessionId". */
    fun placeOf(sessionKey: String): AppPresence.Place? {
        val slash = sessionKey.indexOf('/')
        if (slash <= 0) return null
        return AppPresence.Place(sessionKey.substring(0, slash), sessionKey.substring(slash + 1))
    }
}
