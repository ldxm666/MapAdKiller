package org.navkit.core

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean-room Root (LSPosed) hook for OPPO / OnePlus / realme ColorOS 16/17 Fluid Cloud inside
 * {@code com.android.systemui} + dynamically loaded {@code com.oplus.systemui.plugins}.
 *
 * <p>Architecture notes:
 * <ul>
 *   <li>Pruned completely from all non-root embedded builds; never loads native libraries or
 *       creates {@code SYSTEM_ALERT_WINDOW} overlays.</li>
 *   <li>Dynamic proxy model & multi-layout structural contract probing inspired by MIT-licensed
 *       {@code Howard-Tse/ColorOS-Enhance} (re-implemented clean-room in Kotlin).</li>
 *   <li>Publishes native programmatic {@link android.view.View} instances directly into ColorOS's
 *       Seedling LiveAlert repository ({@code VIEW_SIZE_SM} collapsed pill + {@code VIEW_SIZE_LG}
 *       expanded/limited dark-gradient 5-stage navigation card) ONLY for MapAdKiller / map
 *       notifications carrying {@code nk.island.card.*} extras.</li>
 *   <li>If any plugin contract mismatches on an unknown ColorOS OTA, aborts cleanly with
 *       {@code customViewReady = false} and leaves SystemUI untouched so Non-Root Android 16
 *       {@code ProgressStyle} renders natively.</li>
 * </ul>
 */
object ColorOsFluidCloudHook {

    private const val TAG = "NKColorOsFluid"
    private const val PLUGIN_PACKAGE = "com.oplus.systemui.plugins"
    private const val MODEL_KEY = "nk.fluidcloud.navigation"
    private const val REPOST_HOLD_MS = 1000L
    private const val CAPSULE_VIEWS_PREFIX = "com.oplus.systemui.plugins.seedling.capsule.ui.view."
    private const val LIVEALERT_LIB_PREFIX = "com.oplus.systemui.plugins.livealert.lib."
    private const val R8_FLATTENED_PREFIX = "com.oplus.systemui.plugins.r8."

    private val ALLOWED_PACKAGES = setOf(
        "org.navkit.geoassist",
        EmbeddedSettingsPolicy.AMAP,
        EmbeddedSettingsPolicy.BAIDU,
        EmbeddedSettingsPolicy.TENCENT
    )

    private val initialized = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private val seenPluginLoaders = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )

    @Volatile private var active = false
    @Volatile private var customViewReady = false
    @Volatile private var summary = "not_initialized"
    @Volatile private var hostContext: Context? = null
    @Volatile private var notifCollection: Any? = null
    @Volatile private var observedCollection: Any? = null
    @Volatile private var notifEntryGetSbn: Method? = null
    @Volatile private var notifCollectionGetAll: Method? = null

    private var activeSession: PluginSession? = null
    private var activeNotifKey: String? = null
    private var activePackage: String? = null
    private var activeContentIntent: PendingIntent? = null
    private var latestCard: NavigationCardData? = null
    private var latestStyle: Int = LiveActivityConfig.STYLE_RELAY
    private var pendingWithdraw: Runnable? = null

    private const val EXTRA_CARD_STYLE = "nk.island.card.style"

    @JvmStatic
    fun init(module: XposedInterface, hostCl: ClassLoader, sysUiCtx: Context?): Boolean {
        if (SystemUiCrashGuard.isSafeMode(sysUiCtx)) {
            summary = "safe_mode_suspended"
            active = false
            customViewReady = false
            return false
        }
        if (sysUiCtx != null) {
            hostContext = sysUiCtx.applicationContext ?: sysUiCtx
        }
        if (!initialized.compareAndSet(false, true)) {
            return active
        }
        return SystemUiCrashGuard.runSafe("coloros_init", false) {
            val collectionHooked = installNotifCollectionHooks(module, hostCl)
            val containerHooked = installCapsuleContainerFallback(module, hostCl)
            SystemUiDexHelper.observePluginClassLoader(module, hostCl, PLUGIN_PACKAGE) { pluginCl, pluginCtx ->
                onPluginClassLoader(module, pluginCl, pluginCtx)
            }
            active = collectionHooked || containerHooked
            summary = buildString {
                append("init(collection=")
                append(collectionHooked)
                append(",container=")
                append(containerHooked)
                append(",plugin=waiting)")
            }
            Log.i(TAG, "ColorOsFluidCloudHook $summary")
            active
        }
    }

    @JvmStatic
    fun isActive(): Boolean = active && !SystemUiCrashGuard.isSafeMode(hostContext)

    @JvmStatic
    fun isCustomViewReady(): Boolean = customViewReady && isActive()

    @JvmStatic
    fun statusSummary(): String = summary

    // ── Host SystemUI Notification Collection Observation (Zero 2nd NLS) ────────

    private fun installNotifCollectionHooks(module: XposedInterface, hostCl: ClassLoader): Boolean {
        val collectionClass = SystemUiDexHelper.findClassOrNull(
            hostCl,
            "com.android.systemui.statusbar.notification.collection.NotifCollection"
        ) ?: return false
        val entryClass = SystemUiDexHelper.findClassOrNull(
            hostCl,
            "com.android.systemui.statusbar.notification.collection.NotificationEntry"
        ) ?: return false
        val listenerClass = SystemUiDexHelper.findClassOrNull(
            hostCl,
            "com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener"
        ) ?: return false

        val getSbn = SystemUiDexHelper.findMethodOrNull(entryClass, "getSbn") ?: return false
        val getAll = SystemUiDexHelper.findMethodOrNull(collectionClass, "getAllNotifs")
        notifEntryGetSbn = getSbn
        notifCollectionGetAll = getAll

        val listenerProxy = Proxy.newProxyInstance(
            listenerClass.classLoader,
            arrayOf(listenerClass)
        ) { proxy, method, args ->
            if (method.declaringClass == Any::class.java) {
                return@newProxyInstance when (method.name) {
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> "NKColorOsCollectionListener"
                }
            }
            SystemUiCrashGuard.runSafe("coloros_notif_listener", null) {
                val entry = args?.firstOrNull()
                val sbn = if (entry != null) runCatching { getSbn.invoke(entry) as? StatusBarNotification }.getOrNull() else null
                if (sbn != null) {
                    when (method.name) {
                        "onEntryAdded", "onEntryUpdated" -> handleNotificationPosted(sbn)
                        "onEntryRemoved" -> handleNotificationRemoved(sbn)
                    }
                }
                null
            }
            defaultReturnValue(method.returnType)
        }

        var installedAny = false
        for (ctor in collectionClass.declaredConstructors) {
            if (SystemUiDexHelper.safeHook(module, ctor, "coloros_nc_ctor") { chain ->
                    val res = chain.proceed()
                    attachCollection(chain.thisObject, listenerProxy)
                    res
                }) {
                installedAny = true
            }
        }
        val pipelineClass = SystemUiDexHelper.findClassOrNull(
            hostCl,
            "com.android.systemui.statusbar.notification.collection.NotifPipeline"
        )
        if (pipelineClass != null) {
            for (ctor in pipelineClass.declaredConstructors) {
                val idx = ctor.parameterTypes.indexOfFirst { it == collectionClass }
                if (idx >= 0) {
                    if (SystemUiDexHelper.safeHook(module, ctor, "coloros_np_ctor") { chain ->
                            val value = chain.getArg(idx)
                            val res = chain.proceed()
                            attachCollection(value, listenerProxy)
                            res
                        }) {
                        installedAny = true
                    }
                }
            }
        }
        if (getAll != null) {
            if (SystemUiDexHelper.safeHook(module, getAll, "coloros_nc_getall") { chain ->
                    if (observedCollection == null) {
                        attachCollection(chain.thisObject, listenerProxy)
                    }
                    chain.proceed()
                }) {
                installedAny = true
            }
        }
        for (mName in arrayOf("postNotification", "tryRemoveNotification")) {
            for (m in collectionClass.declaredMethods) {
                if (m.name != mName) continue
                SystemUiDexHelper.safeHook(module, m, "coloros_nc_$mName") { chain ->
                    if (observedCollection == null) {
                        attachCollection(chain.thisObject, listenerProxy)
                    }
                    chain.proceed()
                }
            }
        }
        return installedAny
    }

    private fun attachCollection(candidate: Any?, listenerProxy: Any) {
        if (candidate == null) return
        notifCollection = candidate
        main.post {
            SystemUiCrashGuard.runSafe("coloros_attach_collection", Unit) {
                if (observedCollection === candidate) return@runSafe
                val listField = findFieldByName(candidate.javaClass, "mNotifCollectionListeners")
                    ?: return@runSafe
                val listeners = listField.get(candidate) ?: return@runSafe
                val addMethod = SystemUiDexHelper.findMethodOrNull(listeners.javaClass, "addIfAbsent", Any::class.java)
                    ?: SystemUiDexHelper.findMethodOrNull(listeners.javaClass, "add", Any::class.java)
                    ?: return@runSafe
                addMethod.invoke(listeners, listenerProxy)
                observedCollection = candidate
                rescanExistingNotifications()
            }
        }
    }

    private fun rescanExistingNotifications() {
        val collection = notifCollection ?: return
        val getAll = notifCollectionGetAll ?: return
        val getSbn = notifEntryGetSbn ?: return
        val entries = runCatching { getAll.invoke(collection) as? Collection<*> }.getOrNull() ?: return
        for (entry in entries) {
            if (entry == null) continue
            val sbn = runCatching { getSbn.invoke(entry) as? StatusBarNotification }.getOrNull() ?: continue
            if (sbn.packageName in ALLOWED_PACKAGES) {
                handleNotificationPosted(sbn)
            }
        }
    }

    // ── Fallback CapsulePluginContainerController ClassLoader Discovery ────────

    private fun installCapsuleContainerFallback(module: XposedInterface, hostCl: ClassLoader): Boolean {
        val controllerClass = SystemUiDexHelper.findClassOrNull(
            hostCl,
            "com.oplus.systemui.statusbar.seeding.CapsulePluginContainerController"
        ) ?: return false
        val hostField = findFieldByName(controllerClass, "capsulePluginContainer") ?: return false

        var hooked = false
        for (m in controllerClass.declaredMethods) {
            when (m.name) {
                "onPluginAdded", "onViewAttached" -> {
                    if (SystemUiDexHelper.safeHook(module, m, "coloros_capsule_ctrl_${m.name}") { chain ->
                            val res = chain.proceed()
                            captureFromContainer(module, hostField, chain.thisObject)
                            res
                        }) {
                        hooked = true
                    }
                }
                "onPluginRemove" -> {
                    SystemUiDexHelper.safeHook(module, m, "coloros_capsule_ctrl_remove") { chain ->
                        main.post {
                            SystemUiCrashGuard.runSafe("coloros_plugin_unload", Unit) {
                                val container = runCatching { hostField.get(chain.thisObject) as? ViewGroup }.getOrNull()
                                val session = activeSession
                                if (session != null && container != null && belongsToSession(container, session.loader)) {
                                    session.close()
                                    activeSession = null
                                    customViewReady = false
                                    summary = "plugin_unloaded"
                                }
                            }
                        }
                        chain.proceed()
                    }
                }
            }
        }
        return hooked
    }

    private fun captureFromContainer(module: XposedInterface, hostField: Field, owner: Any?) {
        if (owner == null) return
        main.post {
            SystemUiCrashGuard.runSafe("coloros_capture_container", Unit) {
                val container = hostField.get(owner) as? ViewGroup ?: return@runSafe
                if (hostContext == null) {
                    hostContext = container.context.applicationContext ?: container.context
                }
                for (i in 0 until container.childCount) {
                    val child = container.getChildAt(i)
                    if (child.javaClass.name == "${CAPSULE_VIEWS_PREFIX}CapsuleContainerRoot") {
                        val cl = child.javaClass.classLoader ?: continue
                        onPluginClassLoader(module, cl, child.context)
                        return@runSafe
                    }
                }
            }
        }
    }

    private fun belongsToSession(container: ViewGroup, loader: ClassLoader): Boolean {
        for (i in 0 until container.childCount) {
            if (container.getChildAt(i).javaClass.classLoader === loader) return true
        }
        return false
    }

    // ── Plugin ClassLoader Binding & Multi-Layout Contract Probing ─────────────

    private fun onPluginClassLoader(module: XposedInterface, pluginCl: ClassLoader, pluginCtx: Context?) {
        if (SystemUiCrashGuard.isSafeMode(hostContext ?: pluginCtx)) return
        if (!seenPluginLoaders.add(pluginCl)) return
        if (pluginCtx != null && hostContext == null) {
            hostContext = pluginCtx.applicationContext ?: pluginCtx
        }

        main.post {
            SystemUiCrashGuard.runSafe("coloros_plugin_bind", Unit) {
                val contract = PluginContract.resolve(pluginCl)
                if (contract == null) {
                    customViewReady = false
                    summary = "plugin_contract_unsupported(degraded_to_progress_style)"
                    Log.i(TAG, "ColorOS plugin contract did not match any verified layout; retaining native ProgressStyle")
                    return@runSafe
                }

                activeSession?.close()
                val session = PluginSession(
                    module = module,
                    loader = pluginCl,
                    context = hostContext ?: pluginCtx,
                    contract = contract
                )
                session.installScopedBypasses()
                activeSession = session
                customViewReady = true
                active = true
                summary = "ready(layout=${contract.layoutName},fgBypass=${session.foregroundBypassed},timeoutBypass=${session.timeoutBypassed},bubbleBypass=${session.bubbleBypassed})"
                Log.i(TAG, "ColorOsFluidCloudHook $summary")

                // If a navigation card is already active, render immediately.
                val card = latestCard
                val key = activeNotifKey
                if (card != null && key != null) {
                    session.publishOrUpdate(card, latestStyle, activePackage ?: "org.navkit.geoassist", activeContentIntent)
                } else {
                    rescanExistingNotifications()
                }
            }
        }
    }

    // ── Notification Feed & Anti-Flicker Cancel-Repost Hold ────────────────────

    private fun handleNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in ALLOWED_PACKAGES) return
        val extras = sbn.notification?.extras ?: return
        val card = NavigationCardData.readFromNotificationExtras(extras) ?: return
        val style = LiveActivityConfig.normalizeStyle(
            extras.getInt(EXTRA_CARD_STYLE, LiveActivityConfig.STYLE_RELAY)
        )

        main.post {
            SystemUiCrashGuard.runSafe("coloros_notif_post", Unit) {
                cancelPendingWithdraw()
                activeNotifKey = sbn.key
                activePackage = sbn.packageName
                activeContentIntent = sbn.notification?.contentIntent
                latestCard = card
                latestStyle = style
                activeSession?.publishOrUpdate(card, style, sbn.packageName, activeContentIntent)
            }
        }
    }

    private fun handleNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName !in ALLOWED_PACKAGES) return
        main.post {
            SystemUiCrashGuard.runSafe("coloros_notif_remove", Unit) {
                if (sbn.key != activeNotifKey) return@runSafe
                // Hold 1000ms before withdrawing to absorb two-step cancel-then-repost updates
                // from map apps without flashing or tearing down the Fluid Cloud capsule.
                cancelPendingWithdraw()
                val removedKey = sbn.key
                val task = Runnable {
                    SystemUiCrashGuard.runSafe("coloros_withdraw_timer", Unit) {
                        pendingWithdraw = null
                        if (activeNotifKey == removedKey) {
                            activeNotifKey = null
                            activePackage = null
                            activeContentIntent = null
                            latestCard = null
                            activeSession?.withdraw()
                        }
                    }
                }
                pendingWithdraw = task
                main.postDelayed(task, REPOST_HOLD_MS)
            }
        }
    }

    private fun cancelPendingWithdraw() {
        val task = pendingWithdraw ?: return
        main.removeCallbacks(task)
        pendingWithdraw = null
    }

    // ── Structural Multi-Layout Contract Probing ───────────────────────────────

    private class CommonLifecycleFactory(
        private val modelCtor: Constructor<*>,
        private val sourceGetter: Method,
        private val lifecycleGetter: Method,
        private val implClass: Class<*>,
        private val withTemplateData: Boolean
    ) {
        @Suppress("DEPRECATION")
        fun create(pkg: String, entry: Any, expectedSource: Any): Any {
            val emptySbn = StatusBarNotification(
                pkg, pkg, 0, MODEL_KEY, Process.myUid(), 0, 0,
                Notification(), Process.myUserHandle(), 0L
            )
            val owner = if (withTemplateData) {
                modelCtor.newInstance(emptySbn, null, entry)
            } else {
                modelCtor.newInstance(emptySbn, entry)
            }
            if (sourceGetter.invoke(owner) !== expectedSource) {
                throw IllegalStateException("Unexpected ColorOS common lifecycle source")
            }
            val result = lifecycleGetter.invoke(owner)
                ?: throw IllegalStateException("Null ColorOS common lifecycle callback")
            if (!implClass.isInstance(result)) {
                throw IllegalStateException("Unexpected ColorOS common lifecycle class")
            }
            return result
        }
    }

    private data class PluginContract(
        val layoutName: String,
        val legacy: Boolean,
        val flattened: Boolean,
        val modelInterface: Class<*>,
        val wrapperInterface: Class<*>,
        val lifecycleInterface: Class<*>,
        val commonLifecycle: CommonLifecycleFactory?,
        val actionProviderInterface: Class<*>?,
        val entryType: Class<*>,
        val entryStatusBar: Any,
        val entryNotification: Any?,
        val sourceCommon: Any,
        val liveAlertType: Any,
        val viewSizeType: Class<*>,
        val viewSizeSm: Any,
        val viewSizeLg: Any,
        val repositoryClass: Class<*>,
        val repositorySingleton: Field,
        val wrappedClass: Class<*>,
        val listenerCtor: Constructor<*>,
        val publishMethod: Method,
        val dismissMethod: Method?,
        val frontFilterCandidates: List<String>
    ) {
        companion object {
            fun resolve(loader: ClassLoader): PluginContract? {
                val container = SystemUiDexHelper.findClassOrNull(
                    loader,
                    "${CAPSULE_VIEWS_PREFIX}CapsuleContainer"
                ) ?: return null

                // Probe structural signatures in priority order (newest ColorOS 17 -> ColorOS 16).
                if (isFlattenedLayout(container)) {
                    tryResolveFlattened(loader)?.let { return it }
                }
                if (isCos16OriginalLayout(container)) {
                    tryResolveCos16Original(loader)?.let { return it }
                }
                if (isCos16StandardLayout(container)) {
                    tryResolveCos16Legacy(loader, "COS16_STANDARD", "a5.", "b5.a")?.let { return it }
                }
                if (isCos16PadLayout(container)) {
                    tryResolveCos16Legacy(loader, "COS16_PAD", "w4.", "x4.a")?.let { return it }
                }
                return tryResolveNamed(loader)
            }

            private fun isFlattenedLayout(container: Class<*>): Boolean {
                val getter = SystemUiDexHelper.findMethodOrNull(container, "getController") ?: return false
                if (!getter.returnType.name.startsWith(R8_FLATTENED_PREFIX)) return false
                return container.declaredFields.any {
                    !Modifier.isStatic(it.modifiers) &&
                        it.type.isEnum &&
                        it.type.name == "com.oplus.systemui.plugins.seedling.capsule.data.model.ContentState"
                }
            }

            private fun isCos16OriginalLayout(container: Class<*>): Boolean {
                return hasInstanceField(container, "w", String::class.java) &&
                    hasInstanceEnumField(container, "x", "v4.e") &&
                    hasInstanceFieldNamed(container, "y", "a5.q")
            }

            private fun isCos16StandardLayout(container: Class<*>): Boolean {
                return hasInstanceField(container, "u", String::class.java) &&
                    hasInstanceEnumField(container, "v", "h4.e") &&
                    hasInstanceFieldNamed(container, "w", "m4.q")
            }

            private fun isCos16PadLayout(container: Class<*>): Boolean {
                return hasInstanceField(container, "v", String::class.java) &&
                    hasInstanceEnumField(container, "w", "d4.e") &&
                    hasInstanceFieldNamed(container, "x", "i4.q")
            }

            private fun tryResolveNamed(loader: ClassLoader): PluginContract? {
                return runCatching {
                    val entryType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}EntryType") ?: return null
                    val sourceType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}SourceType") ?: return null
                    val viewSizeType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}ViewSize") ?: return null
                    val alertType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}LiveAlertType") ?: return null
                    val model = loadClass(loader, "${LIVEALERT_LIB_PREFIX}m") ?: return null
                    val wrapper = loadClass(loader, "${LIVEALERT_LIB_PREFIX}h") ?: return null
                    val lifecycle = loadClass(loader, "${LIVEALERT_LIB_PREFIX}j") ?: return null
                    if (!model.isInterface || !wrapper.isInterface || !lifecycle.isInterface) return null
                    if (SystemUiDexHelper.findMethodOrNull(model, "getKey") == null) return null

                    val listeners = listOfNotNull(
                        loadClass(loader, "com.oplus.systemui.plugins.seedling.data.interactor.d"),
                        loadClass(loader, "com.oplus.systemui.plugins.seedling.data.interactor.e")
                    )
                    val repoBinding = bindRepository(entryType, listeners, null) ?: return null
                    PluginContract(
                        layoutName = "NAMED_17",
                        legacy = false,
                        flattened = false,
                        modelInterface = model,
                        wrapperInterface = wrapper,
                        lifecycleInterface = lifecycle,
                        commonLifecycle = null,
                        actionProviderInterface = null,
                        entryType = entryType,
                        entryStatusBar = enumConstant(entryType, "ENTRY_STATUS_BAR") ?: return null,
                        entryNotification = enumConstant(entryType, "ENTRY_NOTIFICATION"),
                        sourceCommon = enumConstant(sourceType, "SOURCE_COMMON") ?: return null,
                        liveAlertType = enumConstant(alertType, "LIVE") ?: return null,
                        viewSizeType = viewSizeType,
                        viewSizeSm = enumConstant(viewSizeType, "VIEW_SIZE_SM") ?: return null,
                        viewSizeLg = enumConstant(viewSizeType, "VIEW_SIZE_LG") ?: return null,
                        repositoryClass = repoBinding.repoClass,
                        repositorySingleton = repoBinding.singleton,
                        wrappedClass = repoBinding.wrappedClass,
                        listenerCtor = repoBinding.listenerCtor,
                        publishMethod = repoBinding.publishMethod,
                        dismissMethod = repoBinding.dismissMethod,
                        frontFilterCandidates = listOf(
                            "com.oplus.systemui.plugins.seedling.data.interceptor.a",
                            "com.oplus.systemui.plugins.seedling.data.interceptor.b"
                        )
                    )
                }.getOrNull()
            }

            private fun tryResolveFlattened(loader: ClassLoader): PluginContract? {
                return runCatching {
                    val entryType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}EntryType") ?: return null
                    val sourceType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}SourceType") ?: return null
                    val viewSizeType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}ViewSize") ?: return null
                    val alertType = loadClass(loader, "${LIVEALERT_LIB_PREFIX}LiveAlertType") ?: return null
                    val model = loadClass(loader, "${R8_FLATTENED_PREFIX}rl0") ?: return null
                    val wrapper = loadClass(loader, "${R8_FLATTENED_PREFIX}rb0") ?: return null
                    val lifecycle = loadClass(loader, "${R8_FLATTENED_PREFIX}yc0") ?: return null
                    val wrapped = loadClass(loader, "${R8_FLATTENED_PREFIX}jm0") ?: return null
                    val listener = loadClass(loader, "${R8_FLATTENED_PREFIX}zl0") ?: return null
                    if (!model.isInterface || !wrapper.isInterface || !lifecycle.isInterface) return null
                    if (SystemUiDexHelper.findMethodOrNull(model, "getKey") == null) return null
                    if (SystemUiDexHelper.findMethodsBySignature(model, sourceType).isEmpty()) return null
                    if (SystemUiDexHelper.findMethodsBySignature(wrapper, View::class.java, Boolean::class.javaPrimitiveType!!).isEmpty()) return null

                    val repoBinding = bindRepository(entryType, listOf(listener), wrapped) ?: return null
                    PluginContract(
                        layoutName = "FLATTENED_R8",
                        legacy = false,
                        flattened = true,
                        modelInterface = model,
                        wrapperInterface = wrapper,
                        lifecycleInterface = lifecycle,
                        commonLifecycle = null,
                        actionProviderInterface = null,
                        entryType = entryType,
                        entryStatusBar = enumConstant(entryType, "ENTRY_STATUS_BAR") ?: return null,
                        entryNotification = enumConstant(entryType, "ENTRY_NOTIFICATION"),
                        sourceCommon = enumConstant(sourceType, "SOURCE_COMMON") ?: return null,
                        liveAlertType = enumConstant(alertType, "LIVE") ?: return null,
                        viewSizeType = viewSizeType,
                        viewSizeSm = enumConstant(viewSizeType, "VIEW_SIZE_SM") ?: return null,
                        viewSizeLg = enumConstant(viewSizeType, "VIEW_SIZE_LG") ?: return null,
                        repositoryClass = repoBinding.repoClass,
                        repositorySingleton = repoBinding.singleton,
                        wrappedClass = repoBinding.wrappedClass,
                        listenerCtor = repoBinding.listenerCtor,
                        publishMethod = repoBinding.publishMethod,
                        dismissMethod = repoBinding.dismissMethod,
                        frontFilterCandidates = listOf("${R8_FLATTENED_PREFIX}y7")
                    )
                }.getOrNull()
            }

            private fun tryResolveCos16Original(loader: ClassLoader): PluginContract? {
                return runCatching {
                    val entryType = loadClass(loader, "p4.a") ?: return null
                    val sourceType = loadClass(loader, "p4.q") ?: return null
                    val viewSizeType = loadClass(loader, "p4.r") ?: return null
                    val alertType = loadClass(loader, "p4.p") ?: return null
                    val model = loadClass(loader, "p4.o") ?: return null
                    val wrapper = loadClass(loader, "p4.i") ?: return null
                    val lifecycle = loadClass(loader, "p4.l") ?: return null
                    val action = loadClass(loader, "p4.k") ?: return null
                    val wrapped = loadClass(loader, "o5.j") ?: return null
                    val listener = loadClass(loader, "o5.d") ?: return null
                    if (!model.isInterface || !wrapper.isInterface || !lifecycle.isInterface || !action.isInterface) return null

                    val repoBinding = bindRepository(entryType, listOf(listener), wrapped) ?: return null
                    val common = resolveCommonLifecycle(
                        loader = loader,
                        modelName = "t3.d",
                        dataName = "l6.e",
                        implName = "t3.a",
                        rawInterface = model,
                        lifecycleInterface = lifecycle,
                        entryType = entryType,
                        sourceType = sourceType
                    ) ?: return null
                    PluginContract(
                        layoutName = "COS16_ORIGINAL",
                        legacy = true,
                        flattened = false,
                        modelInterface = model,
                        wrapperInterface = wrapper,
                        lifecycleInterface = lifecycle,
                        commonLifecycle = common,
                        actionProviderInterface = action,
                        entryType = entryType,
                        entryStatusBar = enumConstant(entryType, "ENTRY_STATUS_BAR") ?: return null,
                        entryNotification = enumConstant(entryType, "ENTRY_NOTIFICATION"),
                        sourceCommon = enumConstant(sourceType, "SOURCE_COMMON") ?: return null,
                        liveAlertType = enumConstant(alertType, "LIVE") ?: return null,
                        viewSizeType = viewSizeType,
                        viewSizeSm = enumConstant(viewSizeType, "VIEW_SIZE_SM") ?: return null,
                        viewSizeLg = enumConstant(viewSizeType, "VIEW_SIZE_LG") ?: return null,
                        repositoryClass = repoBinding.repoClass,
                        repositorySingleton = repoBinding.singleton,
                        wrappedClass = repoBinding.wrappedClass,
                        listenerCtor = repoBinding.listenerCtor,
                        publishMethod = repoBinding.publishMethod,
                        dismissMethod = repoBinding.dismissMethod,
                        frontFilterCandidates = listOf("p5.a")
                    )
                }.getOrNull()
            }

            private fun tryResolveCos16Legacy(
                loader: ClassLoader,
                layoutName: String,
                repoPrefix: String,
                frontFilterName: String
            ): PluginContract? {
                return runCatching {
                    val entryType = loadClass(loader, "x3.a") ?: return null
                    val sourceType = loadClass(loader, "x3.q") ?: return null
                    val viewSizeType = loadClass(loader, "x3.r") ?: return null
                    val alertType = loadClass(loader, "x3.p") ?: return null
                    val model = loadClass(loader, "x3.o") ?: return null
                    val wrapper = loadClass(loader, "x3.i") ?: return null
                    val lifecycle = loadClass(loader, "x3.l") ?: return null
                    val action = loadClass(loader, "x3.k") ?: return null
                    val wrapped = loadClass(loader, "${repoPrefix}i") ?: return null
                    val listener = loadClass(loader, "${repoPrefix}c") ?: return null
                    if (!model.isInterface || !wrapper.isInterface || !lifecycle.isInterface) return null

                    val repoBinding = bindRepository(entryType, listOf(listener), wrapped) ?: return null
                    val common = resolveCommonLifecycle(
                        loader = loader,
                        modelName = "h3.c",
                        dataName = null,
                        implName = "h3.a",
                        rawInterface = model,
                        lifecycleInterface = lifecycle,
                        entryType = entryType,
                        sourceType = sourceType
                    ) ?: return null
                    PluginContract(
                        layoutName = layoutName,
                        legacy = true,
                        flattened = false,
                        modelInterface = model,
                        wrapperInterface = wrapper,
                        lifecycleInterface = lifecycle,
                        commonLifecycle = common,
                        actionProviderInterface = action,
                        entryType = entryType,
                        entryStatusBar = enumConstant(entryType, "ENTRY_STATUS_BAR") ?: return null,
                        entryNotification = enumConstant(entryType, "ENTRY_NOTIFICATION"),
                        sourceCommon = enumConstant(sourceType, "SOURCE_COMMON") ?: return null,
                        liveAlertType = enumConstant(alertType, "LIVE") ?: return null,
                        viewSizeType = viewSizeType,
                        viewSizeSm = enumConstant(viewSizeType, "VIEW_SIZE_SM") ?: return null,
                        viewSizeLg = enumConstant(viewSizeType, "VIEW_SIZE_LG") ?: return null,
                        repositoryClass = repoBinding.repoClass,
                        repositorySingleton = repoBinding.singleton,
                        wrappedClass = repoBinding.wrappedClass,
                        listenerCtor = repoBinding.listenerCtor,
                        publishMethod = repoBinding.publishMethod,
                        dismissMethod = repoBinding.dismissMethod,
                        frontFilterCandidates = listOf(frontFilterName)
                    )
                }.getOrNull()
            }

            private fun resolveCommonLifecycle(
                loader: ClassLoader,
                modelName: String,
                dataName: String?,
                implName: String,
                rawInterface: Class<*>,
                lifecycleInterface: Class<*>,
                entryType: Class<*>,
                sourceType: Class<*>
            ): CommonLifecycleFactory? {
                val modelClass = loadClass(loader, modelName) ?: return null
                val implClass = loadClass(loader, implName) ?: return null
                if (!rawInterface.isAssignableFrom(modelClass) ||
                    !lifecycleInterface.isAssignableFrom(implClass) ||
                    implClass.isInterface
                ) return null
                val dataClass = if (dataName != null) loadClass(loader, dataName) ?: return null else null
                val ctor = if (dataClass != null) {
                    modelClass.getDeclaredConstructor(StatusBarNotification::class.java, dataClass, entryType)
                } else {
                    modelClass.getDeclaredConstructor(StatusBarNotification::class.java, entryType)
                }.apply { isAccessible = true }
                val sourceGetter = SystemUiDexHelper.findMethodOrNull(modelClass, "getSourceType")
                    ?.takeIf { it.returnType == sourceType } ?: return null
                val lifecycleGetter = SystemUiDexHelper.findMethodOrNull(modelClass, "l")
                    ?.takeIf { it.returnType == lifecycleInterface } ?: return null
                return CommonLifecycleFactory(ctor, sourceGetter, lifecycleGetter, implClass, dataClass != null)
            }

            private data class RepoBinding(
                val repoClass: Class<*>,
                val singleton: Field,
                val wrappedClass: Class<*>,
                val listenerCtor: Constructor<*>,
                val publishMethod: Method,
                val dismissMethod: Method?
            )

            private fun bindRepository(
                entryType: Class<*>,
                listenerCandidates: List<Class<*>>,
                explicitWrapped: Class<*>?
            ): RepoBinding? {
                var matched: RepoBinding? = null
                for (listenerType in listenerCandidates) {
                    for (ctor in listenerType.declaredConstructors) {
                        val params = ctor.parameterTypes
                        if (params.size != 2 || params[1] != entryType) continue
                        val repoClass = params[0]
                        val singleton = repoClass.declaredFields.singleOrNull {
                            Modifier.isStatic(it.modifiers) && it.type == repoClass
                        } ?: continue
                        val publish = SystemUiDexHelper.findMethodOrNull(listenerType, "b", List::class.java)
                            ?.takeIf { !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE }
                            ?: continue
                        val dismissMethod = if (explicitWrapped != null) {
                            SystemUiDexHelper.findMethodOrNull(
                                repoClass,
                                "b",
                                explicitWrapped,
                                Boolean::class.javaPrimitiveType!!
                            )
                        } else {
                            repoClass.declaredMethods.firstOrNull {
                                it.name == "b" &&
                                    !Modifier.isStatic(it.modifiers) &&
                                    it.returnType == Void.TYPE &&
                                    it.parameterCount == 2 &&
                                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
                            }
                        }
                        val wrappedClass = explicitWrapped ?: dismissMethod?.parameterTypes?.firstOrNull() ?: continue
                        singleton.isAccessible = true
                        ctor.isAccessible = true
                        publish.isAccessible = true
                        dismissMethod?.isAccessible = true
                        val candidate = RepoBinding(
                            repoClass = repoClass,
                            singleton = singleton,
                            wrappedClass = wrappedClass,
                            listenerCtor = ctor,
                            publishMethod = publish,
                            dismissMethod = dismissMethod
                        )
                        if (matched != null) return null // Ambiguous; abort safely.
                        matched = candidate
                    }
                }
                return matched
            }
        }
    }

    // ── Active Plugin Session (Scoped Bypasses + LiveAlert Proxy Publisher) ────

    private class PluginSession(
        private val module: XposedInterface,
        val loader: ClassLoader,
        private val context: Context?,
        private val contract: PluginContract
    ) {
        @Volatile var foregroundBypassed = false
        @Volatile var timeoutBypassed = false
        @Volatile var bubbleBypassed = false

        private var statusListener: Any? = null
        private var shadeListener: Any? = null
        private var statusModel: Any? = null
        private var shadeModel: Any? = null
        private var capsuleView: CapsulePillView? = null
        private var expandedCardView: ExpandedIslandCardView? = null
        private var shadeCardView: ExpandedIslandCardView? = null

        private var publishedStatus = false
        private var publishedShade = false
        private var lastSignature: String? = null
        private var lastPillKey: String? = null

        fun installScopedBypasses() {
            installForegroundBypass()
            installTimeoutDismissalBypass()
            installCapsuleToBubbleBypass()
        }

        /** Bypasses ColorOS front-app capsule hiding ONLY for MapAdKiller's active navigation model. */
        private fun installForegroundBypass() {
            val wrappedKeyMethod = SystemUiDexHelper.findMethodOrNull(contract.wrappedClass, "getKey") ?: return
            val entryGetter = SystemUiDexHelper.findMethodOrNull(contract.wrappedClass, "k")
                ?.takeIf { it.returnType == contract.entryType }
                ?: SystemUiDexHelper.findMethodsBySignature(contract.wrappedClass, contract.entryType).singleOrNull()
                ?: return
            val suppressedField = findFieldByName(contract.wrappedClass, "e")
                ?.takeIf { !Modifier.isStatic(it.modifiers) && it.type == Boolean::class.javaPrimitiveType }
                ?: return

            for (candidateName in contract.frontFilterCandidates) {
                val filterClass = loadClass(loader, candidateName) ?: continue
                val filterMethod = filterClass.declaredMethods.singleOrNull { m ->
                    m.name == "a" &&
                        !Modifier.isStatic(m.modifiers) &&
                        m.returnType == Boolean::class.javaPrimitiveType &&
                        m.parameterCount == 2 &&
                        m.parameterTypes[0] == contract.wrappedClass
                } ?: continue
                val chainType = filterMethod.parameterTypes[1]
                val proceedMethod = chainType.declaredMethods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.returnType == Boolean::class.javaPrimitiveType &&
                        m.parameterCount == 1 &&
                        m.parameterTypes[0] == contract.wrappedClass &&
                        m.name in setOf("f", "c", "g")
                } ?: continue
                proceedMethod.isAccessible = true

                val kindField = filterClass.declaredFields.firstOrNull {
                    !Modifier.isStatic(it.modifiers) &&
                        it.name == "a" &&
                        (it.type == Int::class.javaPrimitiveType || it.type == Byte::class.javaPrimitiveType)
                }?.apply { isAccessible = true }

                if (SystemUiDexHelper.safeHook(module, filterMethod, "coloros_fg_bypass") { chain ->
                        val item = chain.getArg(0)
                        val receiver = chain.thisObject
                        if (publishedStatus && item != null) {
                            val kindOk = kindField == null || (kindField.get(receiver) as? Number)?.toInt() == 0
                            val key = runCatching { wrappedKeyMethod.invoke(item) as? String }.getOrNull()
                            val entry = runCatching { entryGetter.invoke(item) }.getOrNull()
                            if (kindOk && key == MODEL_KEY && entry === contract.entryStatusBar) {
                                suppressedField.setBoolean(item, false)
                                val nextChain = chain.getArg(1)
                                if (nextChain != null) {
                                    return@safeHook proceedMethod.invoke(nextChain, item)
                                }
                            }
                        }
                        chain.proceed()
                    }) {
                    foregroundBypassed = true
                    return
                }
            }
        }

        /** Protects ONLY MapAdKiller's active navigation model from OEM automatic timeout dismissal. */
        private fun installTimeoutDismissalBypass() {
            val dismiss = contract.dismissMethod ?: return
            val keyMethod = SystemUiDexHelper.findMethodOrNull(contract.wrappedClass, "getKey") ?: return
            if (SystemUiDexHelper.safeHook(module, dismiss, "coloros_timeout_bypass") { chain ->
                    val wrapped = chain.getArg(0)
                    if ((publishedStatus || publishedShade) && wrapped != null) {
                        val key = runCatching { keyMethod.invoke(wrapped) as? String }.getOrNull()
                        if (key == MODEL_KEY) {
                            return@safeHook null
                        }
                    }
                    chain.proceed()
                }) {
                timeoutBypassed = true
            }
        }

        /** Prevents capsule-to-bubble auto-shrink ONLY when the timer belongs to our navigation key. */
        private fun installCapsuleToBubbleBypass() {
            val callbackClass = loadClass(loader, "com.oplus.systemui.plugins.seedling.capsule.strategy.b") ?: return
            val strategyClass = loadClass(loader, "com.oplus.systemui.plugins.seedling.capsule.strategy.d") ?: return
            val invokeMethod = SystemUiDexHelper.findMethodOrNull(callbackClass, "invoke", Any::class.java) ?: return
            val strategyField = callbackClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type == strategyClass
            }?.apply { isAccessible = true } ?: return
            val serviceField = strategyClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type == String::class.java && it.name == "c"
            }?.apply { isAccessible = true } ?: return
            val unitObj = runCatching {
                val unitClass = loadClass(loader, "kotlin.Unit") ?: return@runCatching null
                val f = unitClass.declaredFields.firstOrNull { Modifier.isStatic(it.modifiers) && it.type == unitClass }
                f?.isAccessible = true
                f?.get(null)
            }.getOrNull() ?: return

            if (SystemUiDexHelper.safeHook(module, invokeMethod, "coloros_bubble_bypass") { chain ->
                    if (publishedStatus && "capsuleToBubble" == chain.getArg(0)) {
                        val owner = runCatching { strategyField.get(chain.thisObject) }.getOrNull()
                        val serviceKey = if (owner != null) runCatching { serviceField.get(owner) as? String }.getOrNull() else null
                        if (serviceKey == MODEL_KEY) {
                            return@safeHook unitObj
                        }
                    }
                    chain.proceed()
                }) {
                bubbleBypassed = true
            }
        }

        fun publishOrUpdate(card: NavigationCardData, islandStyle: Int, sourcePkg: String, contentIntent: PendingIntent?) {
            val normalizedStyle = LiveActivityConfig.normalizeStyle(islandStyle)
            val sig = "$normalizedStyle|${card.contentSignature()}"
            val pillKey = "$normalizedStyle|${card.symbol}|${card.chip}"
            if (publishedStatus && sig == lastSignature) {
                return
            }

            val ctx = context ?: hostContext ?: return
            val repo = runCatching { contract.repositorySingleton.get(null) }.getOrNull() ?: return

            val clickAction = View.OnClickListener {
                launchNotificationTarget(ctx, contentIntent)
            }

            val pill = capsuleView ?: CapsulePillView(ctx).also {
                it.setOnClickListener(clickAction)
                capsuleView = it
            }
            val expanded = expandedCardView ?: ExpandedIslandCardView(ctx).also {
                it.setOnClickListener(clickAction)
                expandedCardView = it
            }
            val shade = shadeCardView ?: ExpandedIslandCardView(ctx).also {
                it.setOnClickListener(clickAction)
                shadeCardView = it
            }

            // Anti-flicker in-place rebind: only touch the pill when its style/glyph/chip changed.
            if (!publishedStatus || pillKey != lastPillKey) {
                pill.update(card, normalizedStyle)
                lastPillKey = pillKey
            }
            expanded.update(card, normalizedStyle)
            shade.update(card, normalizedStyle)
            lastSignature = sig

            if (!publishedStatus) {
                val listener = statusListener
                    ?: contract.listenerCtor.newInstance(repo, contract.entryStatusBar).also { statusListener = it }
                val model = createLiveAlertModel(
                    entry = contract.entryStatusBar,
                    sourcePkg = sourcePkg,
                    smallView = pill,
                    largeView = expanded,
                    shadePlacement = false
                )
                statusModel = model
                contract.publishMethod.invoke(listener, listOf(model))
                publishedStatus = true
            }

            val shadeEntry = contract.entryNotification
            if (!publishedShade && shadeEntry != null) {
                runCatching {
                    val listener = shadeListener
                        ?: contract.listenerCtor.newInstance(repo, shadeEntry).also { shadeListener = it }
                    val model = createLiveAlertModel(
                        entry = shadeEntry,
                        sourcePkg = sourcePkg,
                        smallView = null,
                        largeView = shade,
                        shadePlacement = true
                    )
                    shadeModel = model
                    contract.publishMethod.invoke(listener, listOf(model))
                    publishedShade = true
                }
            }
        }

        fun withdraw() {
            lastSignature = null
            lastPillKey = null
            if (publishedStatus) {
                runCatching { statusListener?.let { contract.publishMethod.invoke(it, emptyList<Any>()) } }
                publishedStatus = false
            }
            if (publishedShade) {
                runCatching { shadeListener?.let { contract.publishMethod.invoke(it, emptyList<Any>()) } }
                publishedShade = false
            }
        }

        fun close() {
            withdraw()
            statusListener = null
            shadeListener = null
            statusModel = null
            shadeModel = null
            capsuleView = null
            expandedCardView = null
            shadeCardView = null
        }

        private fun createLiveAlertModel(
            entry: Any,
            sourcePkg: String,
            smallView: View?,
            largeView: View?,
            shadePlacement: Boolean
        ): Any {
            val userId = runCatching {
                val m = UserHandle::class.java.getMethod("getIdentifier")
                m.invoke(Process.myUserHandle()) as? Int ?: 0
            }.getOrDefault(0)

            val lifecycle = contract.commonLifecycle?.create(sourcePkg, entry, contract.sourceCommon)
                ?: createSimpleProxy(contract.lifecycleInterface) { null }

            val wrappers = ArrayList<Any>(2)
            val sizes = ArrayList<Any>(2)
            if (smallView != null) {
                wrappers.add(createWrapperProxy(contract.viewSizeSm, smallView))
                sizes.add(contract.viewSizeSm)
            }
            if (largeView != null) {
                wrappers.add(createWrapperProxy(contract.viewSizeLg, largeView))
                sizes.add(contract.viewSizeLg)
            }

            val actionProvider = contract.actionProviderInterface?.let { iface ->
                if (contract.commonLifecycle != null && iface.isInstance(lifecycle)) {
                    lifecycle
                } else {
                    createSimpleProxy(iface) { method ->
                        if (method.returnType == ArrayList::class.java) ArrayList(sizes) else null
                    }
                }
            }

            val metadata = Bundle().apply {
                putInt("supportEntrance", if (shadePlacement) 16 else 64)
            }

            return createSimpleProxy(contract.modelInterface) { method ->
                val returnType = method.returnType
                if (returnType.isEnum) {
                    if (returnType.isInstance(entry)) return@createSimpleProxy entry
                    if (returnType.isInstance(contract.sourceCommon)) return@createSimpleProxy contract.sourceCommon
                    if (returnType.isInstance(contract.liveAlertType)) return@createSimpleProxy contract.liveAlertType
                }
                if (returnType == String::class.java) {
                    return@createSimpleProxy when (method.name) {
                        "getKey", "q" -> MODEL_KEY
                        "getId" -> if (contract.flattened) MODEL_KEY else ""
                        "getPackageName", "e" -> sourcePkg
                        else -> ""
                    }
                }
                if (returnType == List::class.java) return@createSimpleProxy wrappers
                if (returnType == Map::class.java) return@createSimpleProxy emptyMap<Any, Any>()
                if (returnType == Bundle::class.java) return@createSimpleProxy metadata
                if (returnType == contract.lifecycleInterface) return@createSimpleProxy lifecycle
                if (actionProvider != null && returnType == contract.actionProviderInterface) {
                    return@createSimpleProxy actionProvider
                }
                if (returnType == Int::class.javaPrimitiveType) {
                    val tierName = when {
                        contract.flattened -> "n"
                        contract.legacy -> "h"
                        else -> "g"
                    }
                    return@createSimpleProxy when (method.name) {
                        "getUserId" -> userId
                        tierName -> 1 // High live-navigation priority tier
                        else -> 0
                    }
                }
                if (returnType == Boolean::class.javaPrimitiveType) {
                    return@createSimpleProxy if (contract.flattened) {
                        method.name == "q" || method.name == "i"
                    } else {
                        method.name == "m" || method.name == "r"
                    }
                }
                null
            }
        }

        private fun createWrapperProxy(sizeEnum: Any, view: View): Any {
            return createSimpleProxy(contract.wrapperInterface) { method ->
                when {
                    method.returnType == contract.viewSizeType -> sizeEnum
                    method.returnType == View::class.java -> view
                    method.returnType == Boolean::class.javaObjectType -> java.lang.Boolean.TRUE
                    method.returnType == Boolean::class.javaPrimitiveType -> true
                    else -> null
                }
            }
        }

        private fun createSimpleProxy(iface: Class<*>, handler: (Method) -> Any?): Any {
            return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { self, method, args ->
                if (method.declaringClass == Any::class.java) {
                    return@newProxyInstance when (method.name) {
                        "equals" -> self === args?.firstOrNull()
                        "hashCode" -> System.identityHashCode(self)
                        else -> MODEL_KEY
                    }
                }
                val result = handler(method)
                result ?: defaultReturnValue(method.returnType)
            }
        }
    }

    // ── Click Dispatch to Map App (Authenticated SystemUI Starter + Fallback) ──

    private fun launchNotificationTarget(ctx: Context, intent: PendingIntent?) {
        if (intent == null) return
        SystemUiCrashGuard.runSafe("coloros_launch_target", Unit) {
            val startedViaSystemUi = runCatching {
                val depClass = Class.forName("com.android.systemui.Dependency", false, ctx.classLoader)
                val depField = depClass.getDeclaredField("sDependency").apply { isAccessible = true }
                val depInstance = depField.get(null) ?: return@runCatching false
                val starterClass = Class.forName("com.android.systemui.plugins.ActivityStarter", false, ctx.classLoader)
                val getter = depClass.getDeclaredMethod("getDependencyInner", Any::class.java)
                    .apply { isAccessible = true }
                val starter = getter.invoke(depInstance, starterClass) ?: return@runCatching false
                val launch = starter.javaClass.getMethod(
                    "startPendingIntentDismissingKeyguard",
                    PendingIntent::class.java
                )
                launch.invoke(starter, intent)
                true
            }.getOrDefault(false)

            if (!startedViaSystemUi) {
                if (Build.VERSION.SDK_INT >= 34) {
                    val opts = ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                    intent.send(ctx, 0, null, null, null, null, opts.toBundle())
                } else {
                    intent.send()
                }
            }
        }
    }

    // ── Programmatic Native Views (Zero Cross-Package XML / Zero Overlays) ─────

    /**
     * Collapsed status-bar capsule pill ({@code VIEW_SIZE_SM}) supporting both Root styles:
     * - {@code STYLE_RELAY (0)}: sleek black pill ({@code #060607}), 20dp lavender {@code relayMark}
     *   badge, and crisp `#C4ABFF` chip matching {@code 03 接力}.
     * - {@code STYLE_MIDNIGHT_TIMELINE (1)}: black pill ({@code #03080D}), cyan-mint glyph
     *   ({@code #5CF8D8}), and concise cyan label ({@code #60FADC}).
     */
    private class CapsulePillView(context: Context) : View(context) {
        private var card: NavigationCardData? = null
        private var relay: NavigationCardData.RelayPresentation? = null
        private var islandStyle: Int = LiveActivityConfig.STYLE_RELAY
        private val density = resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF03080D.toInt()
            style = Paint.Style.FILL
        }
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val iconDstRect = RectF()
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF60FADC.toInt()
            textSize = 13.5f * density
            isFakeBoldText = true
        }
        private val padH = 11f * density
        private val iconSize = 20f * density
        private val gap = 6f * density
        private val maxWidthPx = (168f * density).toInt()
        private val pillHeightPx = (28f * density).toInt()

        init {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                pillHeightPx
            )
            isClickable = true
        }

        fun update(next: NavigationCardData, style: Int = LiveActivityConfig.STYLE_RELAY) {
            card = next
            islandStyle = LiveActivityConfig.normalizeStyle(style)
            relay = if (isRelayMode()) NavigationCardData.toRelayPresentation(next) else null
            requestLayout()
            invalidate()
        }

        private fun isRelayMode(): Boolean = islandStyle != LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE

        private fun displayChip(): String {
            val c = card ?: return ""
            if (isRelayMode()) {
                val r = relay ?: NavigationCardData.toRelayPresentation(c)
                val raw = r.xiaomiChip.ifBlank { r.androidChip }.ifBlank { c.chip }
                return ColorOsFluidCloudAdapter.sanitizeChipText(raw, 7)
            }
            val fallback = "${c.metric}${c.unit}${c.instruction}".ifBlank { c.mode }
            return ColorOsFluidCloudAdapter.sanitizeChipText(c.chip.ifBlank { fallback }, 7)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val chip = displayChip()
            val textW = if (chip.isEmpty()) 0f else textPaint.measureText(chip)
            val contentW = (padH * 2f + iconSize + (if (textW > 0f) gap + textW else 0f)).toInt()
            val desiredW = contentW.coerceIn((44f * density).toInt(), maxWidthPx)
            setMeasuredDimension(
                resolveSize(desiredW, widthMeasureSpec),
                resolveSize(pillHeightPx, heightMeasureSpec)
            )
        }

        override fun onDraw(canvas: Canvas) {
            val c = card ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val relayMode = isRelayMode()
            bgPaint.color = if (relayMode) 0xFF060607.toInt() else 0xFF03080D.toInt()
            textPaint.color = if (relayMode) NavigationArtwork.COLOR_RELAY_ACCENT else 0xFF60FADC.toInt()

            val radius = h * 0.5f
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint)
            val iconCx = padH + iconSize * 0.5f
            val cy = h * 0.5f

            if (relayMode) {
                val r = relay ?: NavigationCardData.toRelayPresentation(c)
                val markBmp = runCatching { NavigationArtwork.relayMark(c, r, 96) }.getOrNull()
                if (markBmp != null && !markBmp.isRecycled) {
                    val half = iconSize * 0.5f
                    iconDstRect.set(iconCx - half, cy - half, iconCx + half, cy + half)
                    canvas.drawBitmap(markBmp, null, iconDstRect, bitmapPaint)
                } else {
                    NavigationSymbols.draw(canvas, r.iconKey, iconCx, cy, iconSize, NavigationArtwork.COLOR_RELAY_ACCENT)
                }
            } else {
                NavigationSymbols.draw(canvas, c.symbol, iconCx, cy, iconSize, 0xFF5CF8D8.toInt())
            }

            val chip = displayChip()
            if (chip.isNotEmpty()) {
                val textX = padH + iconSize + gap
                val avail = (w - textX - padH).coerceAtLeast(0f)
                if (avail > 4f) {
                    val clipped = TextUtils.ellipsize(chip, textPaint, avail, TextUtils.TruncateAt.END).toString()
                    val fm = textPaint.fontMetrics
                    val baseline = cy - (fm.ascent + fm.descent) * 0.5f
                    canvas.drawText(clipped, textX, baseline, textPaint)
                }
            }
        }
    }

    /**
     * Expanded & space-limited Fluid Cloud card ({@code VIEW_SIZE_LG}) supporting both Root styles:
     * - {@code STYLE_RELAY (0)}: sleek {@code 03 接力（Relay）} layout matching
     *   {@code MapAdKiller-导航灵动岛.html} ({@code #1A1B1E} dark surface, {@code 48dp} lavender
     *   {@code relayMark} on left, bold white title + {@code #B6B9C2} subtitle, right-aligned
     *   {@code #C4ABFF} next-step preview + icon when {@code relay.hasNext}).
     * - {@code STYLE_MIDNIGHT_TIMELINE (1)}: full-bleed elliptical deep midnight radial gradient,
     *   bold tabular cyan-mint metric &amp; unit, {@code 76dp} glowing hero symbol, and 5-stage rail.
     */
    private class ExpandedIslandCardView(context: Context) : View(context) {
        private var card: NavigationCardData? = null
        private var relay: NavigationCardData.RelayPresentation? = null
        private var islandStyle: Int = LiveActivityConfig.STYLE_RELAY
        private val density = resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val iconDstRect = RectF()
        private val nextIconDstRect = RectF()
        private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            fontFeatureSettings = "tnum"
        }
        private val metricTypeface: Typeface =
            runCatching { Typeface.create("sans-serif-black", Typeface.BOLD) }
                .getOrDefault(Typeface.DEFAULT_BOLD)
        private val mediumBoldTypeface: Typeface =
            runCatching { Typeface.create("sans-serif-medium", Typeface.BOLD) }
                .getOrDefault(Typeface.DEFAULT_BOLD)
        private val mediumTypeface: Typeface =
            runCatching { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
                .getOrDefault(Typeface.SANS_SERIF)
        private val regularTypeface: Typeface = Typeface.SANS_SERIF

        private var cachedBgW = 0f
        private var cachedBgH = 0f
        private var cachedBgShader: RadialGradient? = null

        init {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
        }

        fun update(next: NavigationCardData, style: Int = LiveActivityConfig.STYLE_RELAY) {
            val normalized = LiveActivityConfig.normalizeStyle(style)
            val prevStyle = islandStyle
            val prevRail = showRailSection(card)
            val prevDetail = !card?.detail.isNullOrBlank()
            card = next
            islandStyle = normalized
            relay = if (isRelayMode()) NavigationCardData.toRelayPresentation(next) else null
            if (prevStyle != normalized || prevRail != showRailSection(next) || prevDetail != !next.detail.isBlank()) {
                requestLayout()
            }
            invalidate()
        }

        private fun isRelayMode(): Boolean = islandStyle != LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE

        private fun hasFullRail(d: NavigationCardData?): Boolean =
            d != null && d.hasTimelineRail

        private fun isPartialTransit(d: NavigationCardData?): Boolean {
            if (d == null || hasFullRail(d)) return false
            if (d.partialSegmentOnly) return true
            if (d.legs.isNotEmpty()) return false
            return d.symbol in setOf("bus", "metro", "train", "wait", "transfer") ||
                d.mode.contains("地铁") || d.mode.contains("公交") || d.mode.contains("换乘")
        }

        private fun showRailSection(d: NavigationCardData?): Boolean =
            !isRelayMode() && (hasFullRail(d) || isPartialTransit(d))

        private fun designHeightDp(widthDp: Float, d: NavigationCardData?): Float {
            if (isRelayMode()) {
                return if (widthDp in 1f..315f) 84f else 92f
            }
            val limited = widthDp in 1f..315f
            if (limited) {
                return when {
                    hasFullRail(d) -> 182f
                    isPartialTransit(d) -> 146f
                    else -> 118f
                }
            }
            return when {
                hasFullRail(d) -> 218f
                isPartialTransit(d) -> 184f
                else -> 158f
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                (360f * density).toInt()
            } else {
                MeasureSpec.getSize(widthMeasureSpec)
            }
            val widthDp = (maxW / density).coerceAtLeast(240f)
            val desiredH = (designHeightDp(widthDp, card) * density).toInt()
            setMeasuredDimension(
                resolveSize(maxW, widthMeasureSpec),
                resolveSize(desiredH, heightMeasureSpec)
            )
        }

        private fun drawTextLine(
            canvas: Canvas,
            text: String,
            x: Float,
            baselineY: Float,
            sizeDp: Float,
            color: Int,
            maxWidthDp: Float,
            typeface: Typeface = regularTypeface,
            letterSpacingEm: Float = 0f,
            center: Boolean = false
        ): Float {
            if (text.isBlank() || maxWidthDp <= 4f) return 0f
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.typeface = typeface
            paint.isFakeBoldText = false
            paint.letterSpacing = letterSpacingEm
            paint.textSize = sizeDp
            val shown = TextUtils.ellipsize(text, paint, maxWidthDp, TextUtils.TruncateAt.END).toString()
            val span = paint.measureText(shown)
            canvas.drawText(shown, if (center) x - span * 0.5f else x, baselineY, paint)
            paint.letterSpacing = 0f
            return span
        }

        override fun onDraw(canvas: Canvas) {
            val d = card ?: return
            val w = width / density
            val h = height / density
            if (w <= 0f || h <= 0f) return

            val save = canvas.save()
            try {
                canvas.scale(density, density)
                if (isRelayMode()) {
                    drawRelayCard(canvas, d, w, h)
                } else {
                    drawMidnightTimelineCard(canvas, d, w, h)
                }
            } finally {
                canvas.restoreToCount(save)
            }
        }

        /**
         * Renders {@code 03 接力（Relay）} matching {@code MapAdKiller-导航灵动岛.html} ({@code miIsland(2, d)}):
         * solid {@code #1A1B1E} dark surface, {@code 48dp} lavender {@code relayMark} on the left,
         * bold {@code #FAFAFC} title + {@code #B6B9C2} subtitle, and right-aligned {@code #C4ABFF}
         * next-step text + {@code 21dp} icon when {@code relay.hasNext}.
         */
        private fun drawRelayCard(canvas: Canvas, d: NavigationCardData, w: Float, h: Float) {
            val r = relay ?: NavigationCardData.toRelayPresentation(d)
            val limited = w < 316f
            val padX = if (limited) 15f else 18f
            val markSize = if (limited) 44f else 48f
            val markTop = (h - markSize) * 0.5f

            // Full-bleed #1A1B1E dark surface (ColorOS native capsule rim handles corners).
            bgPaint.shader = null
            bgPaint.color = 0xFF1A1B1E.toInt()
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            // Left 48dp lavender rounded route/turn badge (relayMark).
            val markBmp = runCatching { NavigationArtwork.relayMark(d, r, 192) }.getOrNull()
            if (markBmp != null && !markBmp.isRecycled) {
                iconDstRect.set(padX, markTop, padX + markSize, markTop + markSize)
                canvas.drawBitmap(markBmp, null, iconDstRect, bitmapPaint)
            } else {
                NavigationSymbols.draw(
                    canvas,
                    r.iconKey,
                    padX + markSize * 0.5f,
                    h * 0.5f,
                    markSize * 0.72f,
                    NavigationArtwork.COLOR_RELAY_ACCENT
                )
            }

            val textX = padX + markSize + (if (limited) 12f else 14f)
            val titleY = markTop + if (limited) 19f else 20f
            val subY = markTop + if (limited) 39f else 42f

            // Right-aligned lavender next-step preview + 21dp icon when relay.hasNext
            var rightReserve = 0f
            if (r.hasNext && r.nextText.isNotBlank()) {
                val nextIconSize = if (limited) 19f else 21f
                val rightEdge = w - padX
                val nextIconLeft = rightEdge - nextIconSize
                val nextIconTop = titleY - nextIconSize * 0.80f
                val nextBmp = runCatching {
                    NavigationArtwork.relayNextIcon(r.nextIconKey, 72, NavigationArtwork.COLOR_RELAY_ACCENT)
                }.getOrNull()
                if (nextBmp != null && !nextBmp.isRecycled) {
                    nextIconDstRect.set(nextIconLeft, nextIconTop, rightEdge, nextIconTop + nextIconSize)
                    canvas.drawBitmap(nextBmp, null, nextIconDstRect, bitmapPaint)
                } else {
                    NavigationSymbols.draw(
                        canvas,
                        r.nextIconKey,
                        nextIconLeft + nextIconSize * 0.5f,
                        nextIconTop + nextIconSize * 0.5f,
                        nextIconSize,
                        NavigationArtwork.COLOR_RELAY_ACCENT
                    )
                }

                val nextTextSize = if (limited) 13.5f else 15f
                val maxNextTextW = ((w - textX - padX) * 0.44f).coerceAtLeast(36f)
                paint.shader = null
                paint.style = Paint.Style.FILL
                paint.color = NavigationArtwork.COLOR_RELAY_ACCENT
                paint.typeface = mediumBoldTypeface
                paint.isFakeBoldText = false
                paint.textSize = nextTextSize
                val nextShown = TextUtils.ellipsize(r.nextText, paint, maxNextTextW, TextUtils.TruncateAt.END).toString()
                val nextW = paint.measureText(nextShown)
                val nextTextRight = nextIconLeft - 6f
                canvas.drawText(nextShown, nextTextRight - nextW, titleY - 1.5f, paint)
                rightReserve = nextIconSize + 6f + nextW + 10f
            }

            // Adaptive title size matching HTML (19.5dp -> 17.5dp when space is tight beside next-step)
            val titleAvail = (w - padX - textX - rightReserve).coerceAtLeast(48f)
            paint.typeface = mediumBoldTypeface
            paint.textSize = if (limited) 17.5f else 19.5f
            val baseTitleW = paint.measureText(r.title)
            val titleSize = when {
                limited -> if (baseTitleW > titleAvail) 16f else 17.5f
                baseTitleW > titleAvail -> 17.5f
                else -> 19.5f
            }
            drawTextLine(
                canvas = canvas,
                text = r.title,
                x = textX,
                baselineY = titleY,
                sizeDp = titleSize,
                color = 0xFFFAFAFC.toInt(),
                maxWidthDp = titleAvail,
                typeface = mediumBoldTypeface
            )

            val subAvail = (w - padX - textX).coerceAtLeast(60f)
            val subtitle = r.subtitle.ifBlank { r.header }
            if (subtitle.isNotBlank()) {
                drawTextLine(
                    canvas = canvas,
                    text = subtitle,
                    x = textX,
                    baselineY = subY,
                    sizeDp = if (limited) 13f else 14f,
                    color = NavigationArtwork.COLOR_RELAY_SOFT,
                    maxWidthDp = subAvail,
                    typeface = mediumTypeface
                )
            }
        }

        private fun drawMidnightTimelineCard(canvas: Canvas, d: NavigationCardData, w: Float, h: Float) {
            val limited = w < 316f
            val padX = if (limited) 18f else 22f
            val padTop = if (limited) 16f else 18f
            val padBottom = if (limited) 18f else 22f

            // Full-bleed elliptical deep midnight radial gradient matching mapadkiller-244-island.html
            // (#063245 tightly focused at 94%,34% -> #071927 -> #060E19; zero double-border).
            if (cachedBgShader == null || cachedBgW != w || cachedBgH != h) {
                cachedBgW = w
                cachedBgH = h
                val cx = w * 0.94f
                val cy = h * 0.34f
                val radius = (w * 0.76f).coerceAtLeast(1f)
                val shader = RadialGradient(
                    cx,
                    cy,
                    radius,
                    intArrayOf(
                        0xFF063245.toInt(),
                        0xFF071927.toInt(),
                        0xFF060E19.toInt(),
                        0xFF060E19.toInt()
                    ),
                    floatArrayOf(0f, 0.38f, 0.74f, 1f),
                    Shader.TileMode.CLAMP
                )
                shader.setLocalMatrix(Matrix().apply { setScale(1.0f, 0.72f, cx, cy) })
                cachedBgShader = shader
            }
            bgPaint.shader = cachedBgShader
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            // 1) Top phase label row with crisp 7dp amber dot (#FFBE60)
            val dotCy = padTop + 5.5f
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = 0xFFFFBE60.toInt()
            canvas.drawCircle(padX + 3.5f, dotCy, 3.5f, paint)
            val headerText = d.headerText(compact = limited).ifBlank {
                listOf(d.sourceShortName, d.mode).filter { it.isNotBlank() }.joinToString(" · ")
            }
            drawTextLine(
                canvas = canvas,
                text = headerText,
                x = padX + 14f,
                baselineY = padTop + 10f,
                sizeDp = 12f,
                color = 0xFFB1CCDA.toInt(),
                maxWidthDp = w - padX * 2f - 14f,
                typeface = mediumTypeface,
                letterSpacingEm = 0.02f
            )

            // 2) Hero section (Left bold typography + Right vertically centered 76dp glowing symbol)
            val iconBox = if (limited) 48f else 76f
            val leftWidth = (w - padX * 2f - iconBox - 10f).coerceAtLeast(108f)
            val heroTop = padTop + 18f
            val majorY = heroTop + if (limited) 31f else 36f

            var cursorX = padX
            if (d.metric.isNotBlank()) {
                val mW = drawTextLine(
                    canvas = canvas,
                    text = d.metric,
                    x = cursorX,
                    baselineY = majorY,
                    sizeDp = if (limited) 27f else 34f,
                    color = 0xFF51F5D2.toInt(),
                    maxWidthDp = leftWidth * 0.54f,
                    typeface = metricTypeface,
                    letterSpacingEm = -0.035f
                )
                cursorX += mW
                if (d.unit.isNotBlank()) {
                    cursorX += 2.5f
                    val uW = drawTextLine(
                        canvas = canvas,
                        text = d.unit,
                        x = cursorX,
                        baselineY = majorY - 1f,
                        sizeDp = if (limited) 16f else 19f,
                        color = 0xFF51F5D2.toInt(),
                        maxWidthDp = leftWidth * 0.32f,
                        typeface = mediumBoldTypeface
                    )
                    cursorX += uW
                }
                cursorX += 6f
            }
            val actionText = d.instruction.ifBlank { if (d.metric.isBlank()) d.mode else "" }
            if (actionText.isNotBlank()) {
                drawTextLine(
                    canvas = canvas,
                    text = actionText,
                    x = cursorX,
                    baselineY = majorY - 1f,
                    sizeDp = if (limited) 18f else 21f,
                    color = 0xFFF5FBFF.toInt(),
                    maxWidthDp = (padX + leftWidth - cursorX).coerceAtLeast(24f),
                    typeface = mediumBoldTypeface
                )
            }

            // Next station / road line (16dp medium)
            val nextY = majorY + if (limited) 22f else 26f
            if (d.road.isNotBlank()) {
                drawTextLine(
                    canvas = canvas,
                    text = d.road,
                    x = padX,
                    baselineY = nextY,
                    sizeDp = if (limited) 14f else 16f,
                    color = 0xFFF5FBFF.toInt(),
                    maxWidthDp = leftWidth,
                    typeface = mediumTypeface
                )
            }

            // Meta line (13dp regular, hidden in space-limited mode per HTML)
            val metaBottom = if (!limited && d.detail.isNotBlank()) {
                val metaY = nextY + 21f
                drawTextLine(
                    canvas = canvas,
                    text = d.detail,
                    x = padX,
                    baselineY = metaY,
                    sizeDp = 13f,
                    color = 0xFFAAC2CE.toInt(),
                    maxWidthDp = leftWidth,
                    typeface = regularTypeface
                )
                metaY + 6f
            } else {
                nextY + 8f
            }

            val railTop = when {
                hasFullRail(d) -> (h - padBottom - (if (limited) 56f else 66f)).coerceAtLeast(metaBottom + 8f)
                isPartialTransit(d) -> (h - padBottom - 28f).coerceAtLeast(metaBottom + 8f)
                else -> h - padBottom
            }
            val iconCx = w - padX - iconBox * 0.5f
            val iconCy = (heroTop + railTop) * 0.5f
            val heroPx = if (limited) 144 else 228
            val heroBmp = runCatching {
                NavigationArtwork.iconForCard(d, heroPx, withDarkTileBackdrop = false)
            }.getOrNull()
            if (heroBmp != null && !heroBmp.isRecycled) {
                val half = iconBox * 0.5f
                iconDstRect.set(iconCx - half, iconCy - half, iconCx + half, iconCy + half)
                canvas.drawBitmap(heroBmp, null, iconDstRect, bitmapPaint)
            } else {
                NavigationSymbols.drawGlowingHeroIcon(canvas, d.symbol, iconCx, iconCy, iconBox)
            }

            // 3) Bottom 5-stage timeline rail (or partial fallback)
            if (hasFullRail(d)) {
                drawStageRail(canvas, d, w, padX, railTop, limited)
            } else if (isPartialTransit(d)) {
                paint.shader = null
                paint.style = Paint.Style.STROKE
                paint.color = 0x26C4EEFF
                paint.strokeWidth = 1f
                canvas.drawLine(padX, railTop, w - padX, railTop, paint)
                drawTextLine(
                    canvas = canvas,
                    text = "仅有本段信息",
                    x = padX,
                    baselineY = railTop + 21f,
                    sizeDp = 13f,
                    color = 0xFFADC0CE.toInt(),
                    maxWidthDp = w - padX * 2f,
                    typeface = regularTypeface
                )
            }
        }

        private fun drawStageRail(
            canvas: Canvas,
            d: NavigationCardData,
            w: Float,
            padX: Float,
            topY: Float,
            limited: Boolean
        ) {
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.color = 0x26C4EEFF
            paint.strokeWidth = 1f
            canvas.drawLine(padX, topY, w - padX, topY, paint)

            val maxCols = if (limited || w < 290f) 3 else 5
            val window = NavigationSymbols.visibleLegWindow(d.legs, d.currentLeg, maxCols)
            if (window.isEmpty()) return
            val count = window.last - window.first + 1
            val colSpan = (w - padX * 2f) / count
            val circleR = if (limited) 12.5f else 14f
            val centerY = topY + (if (limited) 22f else 26f)

            for (slot in 0 until count) {
                val legIdx = window.first + slot
                val leg = d.legs[legIdx]
                val prevMode = d.legs.getOrNull(legIdx - 1)?.mode
                val nextMode = d.legs.getOrNull(legIdx + 1)?.mode
                val cx = padX + (slot + 0.5f) * colSpan
                val isCurrent = legIdx == d.currentLeg
                val isDone = legIdx < d.currentLeg
                val stageState = when {
                    isDone -> NavigationSymbols.StageBadgeState.DONE
                    isCurrent -> NavigationSymbols.StageBadgeState.CURRENT
                    else -> NavigationSymbols.StageBadgeState.PENDING
                }

                // Connector track to next stage (2dp)
                if (slot < count - 1) {
                    paint.style = Paint.Style.STROKE
                    paint.color = if (isDone) NavigationSymbols.COLOR_RAIL_DONE_LINE else NavigationSymbols.COLOR_RAIL_PENDING_LINE
                    paint.strokeWidth = 2f
                    canvas.drawLine(cx + circleR, centerY, cx + colSpan - circleR, centerY, paint)
                }

                val symKey = NavigationSymbols.symbolKeyForLeg(leg, prevMode, nextMode)
                NavigationSymbols.drawStageBadge(canvas, symKey, cx, centerY, circleR, stageState)

                val labelColor = when (stageState) {
                    NavigationSymbols.StageBadgeState.CURRENT -> NavigationSymbols.COLOR_RAIL_CURRENT_BG
                    NavigationSymbols.StageBadgeState.DONE -> NavigationSymbols.COLOR_RAIL_DONE_FG
                    NavigationSymbols.StageBadgeState.PENDING -> NavigationSymbols.COLOR_RAIL_PENDING_FG
                }
                val title = NavigationSymbols.labelForLeg(leg, prevMode, nextMode)
                val labelY = centerY + circleR + (if (limited) 15f else 17f)
                val textW = drawTextLine(
                    canvas = canvas,
                    text = title,
                    x = cx,
                    baselineY = labelY,
                    sizeDp = if (limited) 11f else 12f,
                    color = labelColor,
                    maxWidthDp = colSpan - 4f,
                    typeface = if (isCurrent) mediumBoldTypeface else regularTypeface,
                    center = true
                )
                if (isCurrent && textW > 0f) {
                    paint.style = Paint.Style.STROKE
                    paint.color = 0xFF51F5D2.toInt()
                    paint.strokeWidth = 2f
                    canvas.drawLine(cx - textW * 0.5f, labelY + 3.5f, cx + textW * 0.5f, labelY + 3.5f, paint)
                }
            }
        }
    }

    // ── Reflection Utilities ───────────────────────────────────────────────────

    private fun loadClass(loader: ClassLoader, name: String): Class<*>? =
        runCatching { Class.forName(name, false, loader) }.getOrNull()

    private fun enumConstant(enumClass: Class<*>, name: String): Any? {
        if (!enumClass.isEnum) return null
        return enumClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == name }
    }

    private fun findFieldByName(clazz: Class<*>, name: String): Field? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
            }
            c = c.superclass
        }
        return null
    }

    private fun hasInstanceField(clazz: Class<*>, name: String, type: Class<*>): Boolean {
        val f = runCatching { clazz.getDeclaredField(name) }.getOrNull() ?: return false
        return !Modifier.isStatic(f.modifiers) && f.type == type
    }

    private fun hasInstanceFieldNamed(clazz: Class<*>, name: String, typeName: String): Boolean {
        val f = runCatching { clazz.getDeclaredField(name) }.getOrNull() ?: return false
        return !Modifier.isStatic(f.modifiers) && f.type.name == typeName
    }

    private fun hasInstanceEnumField(clazz: Class<*>, name: String, enumTypeName: String): Boolean {
        val f = runCatching { clazz.getDeclaredField(name) }.getOrNull() ?: return false
        return !Modifier.isStatic(f.modifiers) && f.type.isEnum && f.type.name == enumTypeName
    }

    private fun defaultReturnValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Byte::class.javaPrimitiveType -> 0.toByte()
        Short::class.javaPrimitiveType -> 0.toShort()
        Char::class.javaPrimitiveType -> '\u0000'
        else -> null
    }
}
