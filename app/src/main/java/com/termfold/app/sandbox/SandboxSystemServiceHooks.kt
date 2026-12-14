package com.termfold.app.sandbox

import android.app.Notification
import android.app.NotificationChannel
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap

/**
 * System-service binder proxies for one `:sandbox_pN` process.
 *
 * A virtualized guest runs under ShellForge's Linux UID but its `Context` reports the guest package
 * (`com.railwake.tracker` and so on). Android's system services validate both values: a binder call
 * that says "package com.railwake.tracker" is rejected with
 *
 *   SecurityException: Package com.railwake.tracker is not owned by uid 10043
 *
 * because uid 10043 is `com.akn.shellforge`. The guest also is not installed, so ordinary package
 * queries fail. This object rewrites the virtual identity on the way into system_server and answers
 * package queries for the staged APK locally. It is installed after the guest APK is prepared but
 * before `Application.onCreate()` and `Activity.onCreate()`, and only in a sandbox slot process.
 *
 * Every service is handled independently: a missing interface, changed singleton field or blocked
 * private API is recorded as a fallback and never prevents the other hooks (or the guest) from
 * starting.
 */
internal object SandboxSystemServiceHooks {

    private const val TAG = "SandboxSystemServiceHooks"
    private const val CHANNEL_PREFIX = "sf_guest_"
    private const val EVENT_STAGE = "system_service"
    private const val EXTRA_GUEST_TARGET = "com.termfold.app.sandbox.GUEST_TARGET"

    @Volatile
    private var summary: String? = null

    @Volatile
    private var installedPackage: String = ""

    @Volatile
    private var guestPackage: String = ""

    @Volatile
    private var hostPackage: String = "com.akn.shellforge"

    @Volatile
    private var slot: String = SandboxController.SLOT_P0

    @Volatile
    private var serviceContext: Context? = null

    @Volatile
    private var metadata: PackageInfo? = null

    @Volatile
    private var packageManagerProxy: Any? = null

    @Volatile
    private var fallbackActivityInfo: ActivityInfo? = null

    @Volatile
    private var identityLogged = false

    @Synchronized
    fun install(context: Context, guest: SandboxGuest): String {
        installedPackage.takeIf { it.isNotEmpty() }?.let { previous ->
            if (previous != guest.packageName) {
                return "ok already installed for $previous; ignoring ${guest.packageName}"
            }
            summary?.let { return it }
        }

        val appContext = context.applicationContext ?: context
        serviceContext = appContext
        guestPackage = guest.packageName
        hostPackage = appContext.packageName
            .takeIf { it.isNotBlank() }
            ?: appContext.applicationInfo?.packageName
            ?: "com.akn.shellforge"
        slot = guest.slot
        fallbackActivityInfo = guest.activityInfo
        installedPackage = guest.packageName

        // Read the staged APK before the package hook exists, otherwise our own archive lookup
        // would run through the proxy we are about to install.
        metadata = runCatching { readPackageInfo(appContext, guest) }
            .onFailure { recordEvent("package", "fallback: archive metadata unreadable: ${describe(it)}") }
            .getOrNull()
            ?: PackageInfo().apply {
                packageName = guest.packageName
                applicationInfo = guest.applicationInfo
                activities = arrayOf(guest.activityInfo)
            }

        val installed = mutableListOf<String>()
        val failed = mutableListOf<String>()

        fun attempt(name: String, block: () -> String) {
            val result = runCatching(block)
            result.onSuccess {
                installed += name
                recordEvent(EVENT_STAGE, "$name ok: $it")
            }.onFailure {
                failed += name
                recordEvent(EVENT_STAGE, "$name fallback: ${describe(it)}")
            }
            Log.i(TAG, "[$name] ${result.getOrElse { "fallback: ${describe(it)}" }}")
        }

        // Notification is both a cached static field in NotificationManager and an entry in
        // ServiceManager.sCache. Patching only one of them leaves whichever path was initialized
        // first still talking to the real binder, which is exactly the AlarmScheduler crash.
        attempt("notification") { installNotificationService() }
        attempt("activity") {
            installSingleton(
                serviceName = "activity",
                managerClass = "android.app.ActivityManager",
                singletonField = "IActivityManagerSingleton",
                interfaceName = "android.app.IActivityManager",
            )
        }
        attempt("activity_task") {
            installSingleton(
                serviceName = "activity_task",
                managerClass = "android.app.ActivityTaskManager",
                singletonField = "IActivityTaskManagerSingleton",
                interfaceName = "android.app.IActivityTaskManager",
            )
        }
        attempt("package") { installPackageService() }

        listOf(
            "alarm" to "android.app.IAlarmManager",
            "appops" to "com.android.internal.app.IAppOpsService",
            "jobscheduler" to "android.app.job.IJobScheduler",
            "window" to "android.view.IWindowManager",
            "shortcut" to "android.content.pm.IShortcutService",
            "autofill" to "android.view.autofill.IAutoFillManager",
            "connectivity" to "android.net.IConnectivityManager",
            "location" to "android.location.ILocationManager",
            "audio" to "android.media.IAudioService",
            "clipboard" to "android.content.IClipboard",
            "power" to "android.os.IPowerManager",
            "user" to "android.os.IUserManager",
        ).forEach { (service, interfaceName) ->
            attempt(service) { installCachedService(service, interfaceName) }
        }

        ensureHostIdentity(appContext, guest)

        val detail = buildString {
            append("ok ").append(installed.size).append('/').append(installed.size + failed.size)
            append(" host=").append(hostPackage)
            if (failed.isNotEmpty()) append(" failed=").append(failed.joinToString(","))
        }
        summary = detail
        recordEvent(EVENT_STAGE, detail)
        return detail
    }

    /**
     * Patches every `ContextImpl` in the activity's base chain so Android 12–17 AppOps and binder
     * identity checks see ShellForge's package/UID, not the virtualized guest package. Called from
     * [SandboxInstrumentation] immediately before the guest's `Activity.onCreate()`.
     */
    fun ensureHostIdentity(context: Context, guest: SandboxGuest) {
        if (guestPackage.isEmpty()) {
            guestPackage = guest.packageName
            hostPackage = context.applicationContext?.packageName ?: hostPackage
            slot = guest.slot
        }
        serviceContext = context.applicationContext ?: context
        runCatching {
            patchContextChain(context)
            clearPackageManagerCaches(context)
            if (!identityLogged) {
                identityLogged = true
                recordEvent(
                    "identity",
                    "ok mOpPackageName=$hostPackage attribution=host " +
                        "guest=$guestPackage sdk=${Build.VERSION.SDK_INT}",
                )
            }
        }.onFailure {
            recordEvent("identity", "fallback: ${describe(it)}")
        }
    }

    /** True once at least the notification/activity/proxy pass has run for this slot. */
    fun isInstalled(): Boolean = summary != null

    private fun installNotificationService(): String {
        val interfaceName = "android.app.INotificationManager"
        val interfaceClass = Class.forName(interfaceName)
        val binder = serviceManagerGet("notification")
            ?: error("ServiceManager returned no notification binder")
        val wrappedBinder = wrapBinder("notification", interfaceClass, binder)
            ?: error("could not wrap notification binder")
        val cache = serviceManagerCache()
            ?: error("ServiceManager.sCache unavailable")
        cache["notification"] = wrappedBinder

        val notificationManager = Class.forName("android.app.NotificationManager")
        val serviceField = findField(notificationManager, "sService")
        var serviceWrapped = false
        if (serviceField != null) {
            val current = serviceField.get(null)
            val delegate = when {
                current != null -> current
                else -> asInterface(interfaceClass, binder)
            }
            if (delegate != null) {
                val proxy = wrapInterface("notification", interfaceClass, delegate)
                if (proxy != null) {
                    serviceField.set(null, proxy)
                    serviceWrapped = true
                }
            }
        }
        return if (serviceWrapped) "ok sService+sCache" else "ok sCache (sService field unavailable)"
    }

    private fun installPackageService(): String {
        val interfaceClass = Class.forName("android.content.pm.IPackageManager")
        val threadClass = Class.forName("android.app.ActivityThread")
        val field = findField(threadClass, "sPackageManager")
            ?: error("ActivityThread.sPackageManager not found")
        val original = field.get(null)
            ?: serviceManagerGet("package")?.let { asInterface(interfaceClass, it) }
            ?: error("no IPackageManager instance")
        val proxy = wrapInterface("package", interfaceClass, original)
            ?: error("could not proxy IPackageManager")
        field.set(null, proxy)
        packageManagerProxy = proxy
        clearPackageManagerCaches(serviceContext)
        return "ok ActivityThread.sPackageManager"
    }

    private fun installSingleton(
        serviceName: String,
        managerClass: String,
        singletonField: String,
        interfaceName: String,
    ): String {
        val interfaceClass = Class.forName(interfaceName)
        val manager = Class.forName(managerClass)
        val holderField = findField(manager, singletonField)
            ?: error("$managerClass.$singletonField not found")
        val holder = holderField.get(null) ?: error("$managerClass.$singletonField is null")
        val instanceField = findField(holder.javaClass, "mInstance")
            ?: findField(Class.forName("android.util.Singleton"), "mInstance")
            ?: error("Singleton.mInstance not found")
        val original = instanceField.get(holder)
            ?: serviceManagerGet(serviceName)?.let { asInterface(interfaceClass, it) }
            ?: error("no $interfaceName instance")
        val proxy = wrapInterface(serviceName, interfaceClass, original)
            ?: error("could not proxy $interfaceName")
        instanceField.set(holder, proxy)
        return "ok $managerClass.$singletonField"
    }

    private fun installCachedService(serviceName: String, interfaceName: String): String {
        val interfaceClass = Class.forName(interfaceName)
        val binder = serviceManagerGet(serviceName)
            ?: error("ServiceManager returned no $serviceName binder")
        val wrapped = wrapBinder(serviceName, interfaceClass, binder)
            ?: error("could not wrap $interfaceName")
        val cache = serviceManagerCache()
            ?: error("ServiceManager.sCache unavailable")
        cache[serviceName] = wrapped
        return "ok sCache"
    }

    /**
     * The cache stores raw binders. `Stub.asInterface()` asks `queryLocalInterface()` first; for a
     * remote service that is normally null, so the returned binder proxy answers that call with
     * our package-rewriting interface proxy and every later lookup uses it.
     */
    private fun wrapBinder(serviceName: String, interfaceClass: Class<*>, binder: IBinder): IBinder? =
        runCatching {
            val delegate = asInterface(interfaceClass, binder) ?: return null
            val interfaceProxy = wrapInterface(serviceName, interfaceClass, delegate)
                ?: return null
            val descriptor = descriptorOf(interfaceClass)
            val handler = BinderQueryHandler(
                delegate = binder,
                interfaces = mapOf(descriptor to interfaceProxy),
                label = "$serviceName binder",
            )
            Proxy.newProxyInstance(proxyLoader(), arrayOf(IBinder::class.java), handler) as IBinder
        }.getOrNull()

    private fun wrapInterface(
        serviceName: String,
        interfaceClass: Class<*>,
        delegate: Any,
    ): Any? = runCatching {
        if (Proxy.isProxyClass(delegate.javaClass)) {
            // A previous install already rewrote this interface. Wrapping our own handler again
            // would rewrite the same package twice but is harmless; avoid the extra layer.
            val handler = Proxy.getInvocationHandler(delegate)
            if (handler is GuestPackageRewritingHandler) return delegate
        }
        Proxy.newProxyInstance(
            proxyLoader(),
            arrayOf(interfaceClass),
            GuestPackageRewritingHandler(
                delegate = delegate,
                guestPackage = guestPackage,
                hostPackage = hostPackage,
                serviceName = serviceName,
                slot = slot,
                log = ::recordEvent,
            ),
        )
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun readPackageInfo(context: Context, guest: SandboxGuest): PackageInfo? {
        val flags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_PERMISSIONS or
            PackageManager.GET_SIGNATURES or
            PackageManager.GET_META_DATA
        @Suppress("DEPRECATION")
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                guest.apkPath,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            context.packageManager.getPackageArchiveInfo(guest.apkPath, flags)
        } ?: return null
        info.applicationInfo?.let { application ->
            application.sourceDir = guest.apkPath
            application.publicSourceDir = guest.apkPath
            application.dataDir = guest.dataDir.absolutePath
            application.nativeLibraryDir = guest.nativeLibraryDir?.absolutePath
            // The guest process really runs under ShellForge's kernel UID. Reporting that UID in
            // the synthetic ApplicationInfo keeps Process.myUid() comparisons consistent.
            application.uid = Process.myUid()
        }
        info.activities?.forEach {
            it.applicationInfo = info.applicationInfo
            it.packageName = info.packageName
        }
        return info
    }

    private fun activityInfoFor(component: ComponentName?): ActivityInfo? {
        val info = metadata
        val wanted = component?.className
        if (wanted != null && info != null) {
            val qualified = qualify(guestPackage, wanted)
            info.activities?.firstOrNull {
                it.name == wanted || it.name == qualified
            }?.let { return it }
        }
        if (wanted != null) {
            fallbackActivityInfo?.takeIf { it.name == wanted }?.let { return it }
        }
        return fallbackActivityInfo ?: info?.activities?.firstOrNull()
    }

    private fun qualify(packageName: String, name: String): String = when {
        name.startsWith(".") -> packageName + name
        !name.contains('.') -> "$packageName.$name"
        else -> name
    }

    /** package fields of ContextImpl that AppOps/Binder identity checks read. */
    private fun patchContextChain(start: Context) {
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        var current: Context? = start
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.endsWith("ContextImpl")) {
                patchContextImpl(current)
            }
            current = (current as? ContextWrapper)?.baseContext
        }
    }

    private fun patchContextImpl(impl: Any) {
        setField(impl, "mOpPackageName", hostPackage)
        hostAttribution()?.let { setField(impl, "mAttributionSource", it) }
        // ApplicationPackageManager captures its IPackageManager in mPM at construction. Replace
        // that cached field too, so an already-created package manager gets the same package
        // query interception as a manager created after this hook.
        val proxy = packageManagerProxy ?: return
        val manager = findField(impl.javaClass, "mPackageManager")?.let {
            runCatching { it.get(impl) }.getOrNull()
        } ?: return
        setField(manager, "mPM", proxy)
    }

    private fun clearPackageManagerCaches(context: Context?) {
        if (context == null) return
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        var current: Context? = context
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.endsWith("ContextImpl")) {
                // The cached ApplicationPackageManager captured the pre-hook IPackageManager.
                // Clearing it forces the next getPackageManager() to use the hooked one.
                setField(current, "mPackageManager", null)
            }
            current = (current as? ContextWrapper)?.baseContext
        }
    }

    private fun hostAttribution(): Any? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            val source = Class.forName("android.content.AttributionSource")
            val builder = Class.forName("android.content.AttributionSource\$Builder")
            val instance = builder.getConstructor(Int::class.javaPrimitiveType)
                .newInstance(Process.myUid())
            builder.getMethod("setPackageName", String::class.java)
                .invoke(instance, hostPackage)
            builder.getMethod("setPid", Int::class.javaPrimitiveType)
                .invoke(instance, Process.myPid())
            builder.getMethod("build").invoke(instance)
        }.getOrNull()
    }

    private fun serviceManagerGet(name: String): IBinder? = runCatching {
        val manager = Class.forName("android.os.ServiceManager")
        manager.getDeclaredMethod("getService", String::class.java)
            .apply { isAccessible = true }
            .invoke(null, name) as? IBinder
    }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    private fun serviceManagerCache(): MutableMap<Any?, Any?>? = runCatching {
        val field = findField(Class.forName("android.os.ServiceManager"), "sCache")
            ?: return@runCatching null
        field.get(null) as? MutableMap<Any?, Any?>
    }.getOrNull()

    private fun asInterface(interfaceClass: Class<*>, binder: IBinder): Any? = runCatching {
        val stub = Class.forName(
            interfaceClass.name + "\$Stub",
            false,
            interfaceClass.classLoader ?: proxyLoader(),
        )
        stub.getDeclaredMethod("asInterface", IBinder::class.java)
            .apply { isAccessible = true }
            .invoke(null, binder)
    }.getOrNull()

    private fun descriptorOf(interfaceClass: Class<*>): String = runCatching {
        val stub = Class.forName(
            interfaceClass.name + "\$Stub",
            false,
            interfaceClass.classLoader ?: proxyLoader(),
        )
        stub.getDeclaredField("DESCRIPTOR").get(null) as? String
    }.getOrNull() ?: interfaceClass.name

    private fun proxyLoader(): ClassLoader =
        SandboxSystemServiceHooks::class.java.classLoader ?: ClassLoader.getSystemClassLoader()

    private fun findField(type: Class<*>, name: String): Field? {
        var current: Class<*>? = type
        while (current != null) {
            runCatching { current.getDeclaredField(name) }.getOrNull()?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        // Direct reflection can still be filtered on a release that ignores exemptions for a
        // particular class. HiddenApiBypass walks the runtime fields without the filter.
        return runCatching {
            (HiddenApiBypass.getInstanceFields(type) + HiddenApiBypass.getStaticFields(type))
                .firstOrNull { it.name == name }
                ?.apply { isAccessible = true }
        }.getOrNull()
    }

    private fun setField(target: Any, name: String, value: Any?): Boolean = runCatching {
        val field = findField(target.javaClass, name) ?: return false
        field.set(target, value)
        true
    }.getOrDefault(false)

    private fun recordEvent(stage: String, message: String) {
        val context = serviceContext ?: return
        Log.i(TAG, "[$stage] $message")
        runCatching {
            SandboxLogStore.record(context, slot, guestPackage, stage, message)
        }
    }

    private fun describe(error: Throwable): String = buildString {
        append(error.javaClass.name)
        error.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(300)) }
    }

    /**
     * Rewrites package-name and attribution arguments immediately before the real AIDL proxy is
     * invoked. Notification channel IDs and package queries get service-specific handling first.
     */
    private class GuestPackageRewritingHandler(
        private val delegate: Any,
        private val guestPackage: String,
        private val hostPackage: String,
        private val serviceName: String,
        private val slot: String,
        private val log: (String, String) -> Unit,
    ) : InvocationHandler {

        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "SandboxProxy($serviceName)"
                    else -> invokeDelegate(method, args)
                }
            }

            val values: Array<Any?> = args?.let { source ->
                Array(source.size) { index -> source[index] }
            } ?: emptyArray()

            // Package queries for the virtualized package must be answered from the staged APK;
            // system_server has never seen that package. This runs before the generic string
            // rewrite because the query target itself must stay the guest name.
            if (serviceName == "package") {
                packageOverride(method.name, values)?.let { return it }
            }

            if (serviceName == "activity" || serviceName == "activity_task") {
                rewriteIntents(values)
            }

            if (serviceName == "notification") {
                rewriteNotifications(method.name, values)
            }

            for (index in values.indices) {
                values[index] = when (val value = values[index]) {
                    is String -> if (value == guestPackage) hostPackage else value
                    null -> null
                    else -> rewriteAttribution(value)
                }
            }

            return invokeDelegate(method, values)
        }

        private fun invokeDelegate(method: Method, values: Array<out Any?>?): Any? {
            return try {
                method.invoke(delegate, *(values ?: emptyArray()))
            } catch (failure: InvocationTargetException) {
                val cause = failure.targetException
                if (serviceName == "notification" && swallowNotificationError(method.name, cause)) {
                    log(
                        "notification",
                        "swallowed ${method.name}: ${cause.javaClass.name}" +
                            (cause.message?.takeIf { it.isNotBlank() }
                                ?.let { ": ${it.take(180)}" }.orEmpty()),
                    )
                    return defaultValue(method.returnType)
                }
                throw cause
            }
        }

        private fun packageOverride(methodName: String, values: Array<Any?>): Any? {
            val info = metadata ?: return null
            val guest = guestPackage
            return when (methodName) {
                "getPackageInfo", "getPackageInfoVersioned" -> {
                    if (packageNameOf(values.getOrNull(0)) != guest) return null
                    info
                }
                "getApplicationInfo" -> {
                    if (packageNameOf(values.getOrNull(0)) != guest) return null
                    info.applicationInfo
                }
                "getActivityInfo" -> {
                    val component = values.filterIsInstance<ComponentName>().firstOrNull()
                        ?: return null
                    if (component.packageName != guest) return null
                    activityInfoFor(component)
                }
                "resolveActivity", "resolveIntent" -> {
                    val intent = values.filterIsInstance<Intent>().firstOrNull()
                        ?: return null
                    if (!isGuestIntent(intent)) return null
                    ResolveInfo().apply {
                        activityInfo = activityInfoFor(intent.component)
                            ?: fallbackActivityInfo
                    }
                }
                "getPackageUid", "getPackageUidEtc" -> {
                    if (packageNameOf(values.getOrNull(0)) != guest) return null
                    Process.myUid()
                }
                else -> null
            }
        }

        private fun packageNameOf(value: Any?): String? = when (value) {
            is String -> value
            is ComponentName -> value.packageName
            is Intent -> value.component?.packageName ?: value.`package`
            else -> runCatching {
                value?.javaClass?.getMethod("getPackageName")?.invoke(value) as? String
            }.getOrNull()
        }

        private fun isGuestIntent(intent: Intent): Boolean =
            intent.component?.packageName == guestPackage || intent.`package` == guestPackage

        private fun rewriteIntents(values: Array<Any?>) {
            for (index in values.indices) {
                when (val value = values[index]) {
                    is Intent -> values[index] = rewriteIntent(value)
                    is Array<*> -> if (value.isArrayOf<Intent>()) {
                        values[index] = value.mapNotNull { it as? Intent }
                            .map(::rewriteIntent)
                            .toTypedArray()
                    }
                }
            }
        }

        /**
         * A guest Activity is not in the manifest, so an internal `startActivity` cannot be handled
         * by system_server. Point it at the slot stub (isolated task) and remember the original
         * component for diagnostics; the launcher is already what the stub hosts.
         */
        private fun rewriteIntent(intent: Intent): Intent {
            val component = intent.component ?: return intent
            if (component.packageName != guestPackage) return intent
            val copy = Intent(intent)
            copy.component = ComponentName(hostPackage, stubClassName(slot))
            copy.putExtra(EXTRA_GUEST_TARGET, component.flattenToString())
            copy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            return copy
        }

        private fun rewriteNotifications(methodName: String, values: Array<Any?>) {
            // Channel IDs are namespaced to ShellForge's notification channel registry, but the
            // guest's own lookups/cancellations must use the same prefixed value. The package and
            // channel-id argument order differs across releases, so prefix every String except the
            // known package identity rather than trusting a fixed index.
            if (methodName == "getNotificationChannel" ||
                methodName == "deleteNotificationChannel"
            ) {
                for (index in values.indices) {
                    val text = values[index] as? String ?: continue
                    if (text == guestPackage || text == hostPackage) continue
                    values[index] = prefixChannelId(text)
                }
            }
            for (index in values.indices) {
                when (val value = values[index]) {
                    is NotificationChannel -> values[index] = prefixChannel(value)
                    is Notification -> prefixNotification(value)
                    is List<*> -> if (value.any { it is NotificationChannel }) {
                        values[index] = value.map {
                            if (it is NotificationChannel) prefixChannel(it) else it
                        }
                    }
                }
            }
            if (methodName == "createNotificationChannelsForPackage") {
                values.getOrNull(0)?.let { if (it is String && it == guestPackage) values[0] = hostPackage }
            }
        }

        private fun prefixChannelId(id: String?): String? {
            if (id.isNullOrEmpty() || id.startsWith(CHANNEL_PREFIX)) return id
            return CHANNEL_PREFIX + id
        }

        private fun prefixChannel(channel: NotificationChannel): NotificationChannel {
            val prefixed = prefixChannelId(channel.id) ?: return channel
            if (prefixed == channel.id) return channel
            if (setInstanceField(channel, "mId", prefixed)) return channel
            // Private field names do occasionally move. A fresh channel with the same visible
            // properties still lets the guest create notifications instead of crashing.
            return NotificationChannel(prefixed, channel.name, channel.importance).apply {
                description = channel.description
                group = channel.group
                setShowBadge(channel.canShowBadge())
            }
        }

        private fun prefixNotification(notification: Notification) {
            val channel = notification.channelId ?: return
            val prefixed = prefixChannelId(channel) ?: return
            if (prefixed != channel) setInstanceField(notification, "mChannelId", prefixed)
        }

        private fun rewriteAttribution(value: Any): Any {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return value
            val sourceClass = runCatching {
                Class.forName("android.content.AttributionSource")
            }.getOrNull() ?: return value
            if (!sourceClass.isInstance(value)) return value
            return runCatching {
                val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                val builder = builderClass.getConstructor(sourceClass).newInstance(value)
                var changed = false
                val name = sourceClass.getMethod("getPackageName").invoke(value) as? String
                if (name == guestPackage) {
                    builderClass.getMethod("setPackageName", String::class.java)
                        .invoke(builder, hostPackage)
                    changed = true
                }
                val next = sourceClass.getMethod("getNext").invoke(value)
                if (next != null && sourceClass.isInstance(next)) {
                    val rewritten = rewriteAttribution(next)
                    if (rewritten !== next) {
                        builderClass.getMethod("setNext", sourceClass).invoke(builder, rewritten)
                        changed = true
                    }
                }
                if (changed) builderClass.getMethod("build").invoke(builder) else value
            }.getOrDefault(value)
        }

        private fun swallowNotificationError(methodName: String, error: Throwable): Boolean {
            if (error is SecurityException) return true
            val name = error.javaClass.name
            if (name == "android.os.RemoteException") return true
            return error is IllegalArgumentException &&
                (methodName.startsWith("create") ||
                    methodName.startsWith("notify") ||
                    methodName.startsWith("enqueue") ||
                    methodName.startsWith("cancel") ||
                    methodName.startsWith("delete"))
        }

        private fun setInstanceField(target: Any, name: String, value: Any?): Boolean {
            var type: Class<*>? = target.javaClass
            while (type != null) {
                val field = runCatching { type.getDeclaredField(name) }.getOrNull()
                if (field != null) {
                    return runCatching {
                        field.isAccessible = true
                        field.set(target, value)
                        true
                    }.getOrDefault(false)
                }
                type = type.superclass
            }
            return false
        }

        private fun defaultValue(type: Class<*>): Any? = when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> '\u0000'
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            else -> null
        }
    }

    /** Makes a binder cached in ServiceManager expose the rewriting interface via asInterface(). */
    private class BinderQueryHandler(
        private val delegate: IBinder,
        private val interfaces: Map<String, Any>,
        private val label: String,
    ) : InvocationHandler {

        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
            when (method.name) {
                "queryLocalInterface" -> {
                    val descriptor = args?.getOrNull(0) as? String
                    val replacement = descriptor?.let(interfaces::get)
                    if (replacement != null) return replacement
                }
                "equals" -> return proxy === args?.getOrNull(0)
                "hashCode" -> return System.identityHashCode(proxy)
                "toString" -> return "SandboxBinder($label)"
            }
            return try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        }
    }

    private fun stubClassName(slot: String): String =
        if (slot == SandboxController.SLOT_P0) {
            SandboxStubActivityP0::class.java.name
        } else {
            SandboxStubActivityP1::class.java.name
        }
}
