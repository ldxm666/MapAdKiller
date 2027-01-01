package org.navkit.core

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host-process hook engine enhancing active navigation notifications with
 * Xiaomi HyperOS Super Island, OPPO ColorOS Fluid Cloud, and Android 16+ Live Updates.
 *
 * <p>Zero vendor imports: relies only on {@code org.navkit.core.*} and framework APIs.
 */
class LiveActivityHook private constructor() {

    fun interface RefreshDispatcher {
        fun dispatch(context: Context?, tag: String?, id: Int, notification: Notification)
    }

    private data class CachedPayload(
        val strategy: LiveActivityPlatform.Strategy,
        val state: NavigationNotificationParser.NavigationState,
        val card: NavigationCardData?,
        val focusParam: String?,
        val focusPics: Bundle?,
        val islandStyle: Int = LiveActivityConfig.STYLE_RELAY
    )

    private data class ActiveNavNotification(
        val context: Context?,
        val pkg: String,
        val notifKey: String,
        val tag: String?,
        val id: Int,
        val baseNotification: Notification,
        val fromForegroundService: Boolean,
        val sessionId: Long,
        @Volatile var lastRefreshAtMs: Long,
        val nativeParam: String? = null,
        @Volatile var nativeTurnKey: String? = null,
        @Volatile var lastNativeParam: String? = nativeParam
    )

    companion object {
        const val TAG = "NKLive"
        private const val MAX_CACHE_ENTRIES = 16
        private const val TELEMETRY_COOLDOWN_MS = 5000L
        private const val HOST_NATIVE_FOCUS_TTL_MS = 90_000L
        private const val HOST_NATIVE_RACE_GUARD_MS = 2_000L
        const val TELEMETRY_REFRESH_MIN_MS = 1000L

        private val installed = AtomicBoolean(false)
        private val listenerRegistered = AtomicBoolean(false)
        private val inHook = ThreadLocal<Boolean>()
        private val throttleGate = LiveActivityConfig.ThrottleGate(LiveActivityConfig.THROTTLE_MS)
        private val lastTelemetryAt = ConcurrentHashMap<String, Long>()
        private val activeNotifications = ConcurrentHashMap<String, ActiveNavNotification>()
        private val fgNotifIds = ConcurrentHashMap.newKeySet<String>()
        private val pendingFlushByPkg = ConcurrentHashMap<String, Runnable>()
        private val activePromotedKeyByPkg = ConcurrentHashMap<String, String>()
        private val lastContentSigByNotifKey = ConcurrentHashMap<String, String>()

        @Volatile
        private var embeddedRuntime: Boolean = false

        @Volatile
        private var mainHandlerCache: Handler? = null

        @Volatile
        private var hostNativeFocusKey: String? = null

        @Volatile
        private var hostNativeFocusPkg: String? = null

        @Volatile
        private var hostNativeFocusAtMs: Long = 0L

        @Volatile
        private var hostNativeCanRefresh: Boolean = false

        @Volatile
        private var customRefreshDispatcher: RefreshDispatcher? = null

        private val payloadCache: MutableMap<String, CachedPayload> = Collections.synchronizedMap(
            object : LinkedHashMap<String, CachedPayload>(MAX_CACHE_ENTRIES, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPayload>?): Boolean {
                    return size > MAX_CACHE_ENTRIES
                }
            }
        )

        @Volatile
        private var nmContextField: Field? = null

        @Volatile
        private var nmContextChecked = false

        @JvmStatic
        fun install(mod: XposedModule, param: XposedModuleInterface.PackageReadyParam) {
            val pkg: String? = param.packageName
            if (pkg == null) return
            if (!EmbeddedSettingsPolicy.isHostPackage(pkg)) return
            val isEmbedded = EmbeddedSettingsPolicy.integrated(mod.getFrameworkName(), HostPrefs.hostContext()) ||
                HostPrefs.embedded()
            embeddedRuntime = isEmbedded
            LiveActivityConfig.attachHost(mod, pkg, isEmbedded)
            ensureTelemetryListener()

            if (!installed.compareAndSet(false, true)) return
            if (!isEmbedded) {
                HostPrefs.onContextReady {
                    val ctx = HostPrefs.hostContext()
                    if (ctx != null) {
                        IslandCapability.registerPongReceiver(ctx)
                        IslandCapability.sendHookPing(ctx)
                        if (LiveActivityPlatform.isOppoColorOs()) {
                            ModuleLiveUpdate.probeHookStatus(ctx)
                        }
                    }
                }
            }

            var ok = 0
            try {
                val nmCls = NotificationManager::class.java
                ok += tryHookMethod(
                    mod,
                    nmCls,
                    "notify",
                    "nk_live_nm_notify_2",
                    notifyHooker(pkg, notifIndex = 1, tagIndex = -1, idIndex = 0),
                    Int::class.javaPrimitiveType!!,
                    Notification::class.java
                )
                ok += tryHookMethod(
                    mod,
                    nmCls,
                    "notify",
                    "nk_live_nm_notify_3",
                    notifyHooker(pkg, notifIndex = 2, tagIndex = 0, idIndex = 1),
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                    Notification::class.java
                )
                try {
                    val userHandleCls = Class.forName("android.os.UserHandle")
                    ok += tryHookMethod(
                        mod,
                        nmCls,
                        "notifyAsUser",
                        "nk_live_nm_notify_user",
                        notifyHooker(pkg, notifIndex = 2, tagIndex = 0, idIndex = 1),
                        String::class.java,
                        Int::class.javaPrimitiveType!!,
                        Notification::class.java,
                        userHandleCls
                    )
                } catch (_: Throwable) {
                }

                val svcCls = Service::class.java
                ok += tryHookMethod(
                    mod,
                    svcCls,
                    "startForeground",
                    "nk_live_svc_fg_2",
                    foregroundHooker(pkg),
                    Int::class.javaPrimitiveType!!,
                    Notification::class.java
                )
                ok += tryHookMethod(
                    mod,
                    svcCls,
                    "startForeground",
                    "nk_live_svc_fg_3",
                    foregroundHooker(pkg),
                    Int::class.javaPrimitiveType!!,
                    Notification::class.java,
                    Int::class.javaPrimitiveType!!
                )

                // Track host cancellation of its own native Super Island / Live Update notification
                tryHookMethod(
                    mod,
                    nmCls,
                    "cancel",
                    "nk_live_nm_cancel_1",
                    cancelHooker(pkg, tagIndex = -1, idIndex = 0),
                    Int::class.javaPrimitiveType!!
                )
                tryHookMethod(
                    mod,
                    nmCls,
                    "cancel",
                    "nk_live_nm_cancel_2",
                    cancelHooker(pkg, tagIndex = 0, idIndex = 1),
                    String::class.java,
                    Int::class.javaPrimitiveType!!
                )
                tryHookMethod(
                    mod,
                    nmCls,
                    "cancelAll",
                    "nk_live_nm_cancel_all",
                    cancelHooker(pkg, tagIndex = -1, idIndex = -1)
                )
            } catch (t: Throwable) {
                Log.w(TAG, "event=live_activity_hook_error pkg=$pkg err=${t.javaClass.simpleName}", t)
            }

            Log.i(TAG, "event=live_activity_hook_installed pkg=$pkg embedded=$isEmbedded hooks=$ok")
        }

        private fun ensureTelemetryListener() {
            if (listenerRegistered.compareAndSet(false, true)) {
                NavigationTelemetryHub.setListener { pkg, telemetry, materialStageChange ->
                    onTelemetryUpdated(pkg, telemetry, materialStageChange)
                }
            }
        }

        private fun tryHookMethod(
            mod: XposedModule,
            cls: Class<*>,
            name: String,
            hookId: String,
            hooker: XposedInterface.Hooker,
            vararg paramTypes: Class<*>
        ): Int {
            return try {
                val m: Method = cls.getDeclaredMethod(name, *paramTypes)
                mod.hook(m).setId(hookId).intercept(hooker)
                1
            } catch (_: Throwable) {
                0
            }
        }

        private fun notifyHooker(
            pkg: String,
            notifIndex: Int,
            tagIndex: Int,
            idIndex: Int
        ): XposedInterface.Hooker {
            return object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (inHook.get() == java.lang.Boolean.TRUE) {
                        return chain.proceed()
                    }
                    inHook.set(java.lang.Boolean.TRUE)
                    try {
                        val args: List<Any?>? = chain.getArgs()
                        if (args != null && args.size > notifIndex) {
                            val notification = args[notifIndex] as? Notification
                            if (notification != null) {
                                val tag = if (tagIndex >= 0 && tagIndex < args.size) args[tagIndex] as? String else null
                                val id = if (idIndex >= 0 && idIndex < args.size) (args[idIndex] as? Int ?: 0) else 0
                                val notifKey = "nm:" + (tag ?: "") + ":" + id
                                val ctx = resolveContext(chain.getThisObject())
                                val fromFg = fgNotifIds.contains("$pkg:$id")
                                val updated = enhanceNotification(ctx, pkg, notifKey, notification, fromForegroundService = fromFg)
                                if (updated !== notification) {
                                    val arr = args.toTypedArray()
                                    arr[notifIndex] = updated
                                    return chain.proceed(arr)
                                }
                            }
                        }
                        return chain.proceed()
                    } catch (t: Throwable) {
                        Log.w(TAG, "event=live_notify_intercept_err err=${t.javaClass.simpleName}")
                        return chain.proceed()
                    } finally {
                        inHook.remove()
                    }
                }
            }
        }

        private fun foregroundHooker(pkg: String): XposedInterface.Hooker {
            return object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (inHook.get() == java.lang.Boolean.TRUE) {
                        return chain.proceed()
                    }
                    inHook.set(java.lang.Boolean.TRUE)
                    try {
                        val args: List<Any?>? = chain.getArgs()
                        if (args != null && args.size > 1) {
                            val notification = args[1] as? Notification
                            if (notification != null) {
                                val svc = chain.getThisObject() as? Service
                                val ctx = svc ?: resolveContext(null)
                                if (svc != null && HostPrefs.hostContext() == null) {
                                    HostPrefs.remember(svc.applicationContext ?: svc)
                                }
                                val id = args[0] as? Int ?: 0
                                fgNotifIds.add("$pkg:$id")
                                val svcName = svc?.javaClass?.simpleName ?: "Service"
                                val notifKey = "fg:$svcName:$id"
                                val updated = enhanceNotification(ctx, pkg, notifKey, notification, fromForegroundService = true)
                                if (updated !== notification) {
                                    val arr = args.toTypedArray()
                                    arr[1] = updated
                                    return chain.proceed(arr)
                                }
                            }
                        }
                        return chain.proceed()
                    } catch (t: Throwable) {
                        Log.w(TAG, "event=live_fg_intercept_err err=${t.javaClass.simpleName}")
                        return chain.proceed()
                    } finally {
                        inHook.remove()
                    }
                }
            }
        }

        private fun cancelHooker(pkg: String, tagIndex: Int, idIndex: Int): XposedInterface.Hooker {
            return object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    try {
                        if (idIndex < 0) {
                            clearHostNativeFocus(null)
                            clearActivePackage(pkg)
                        } else {
                            val args = chain.getArgs()
                            val tag = if (tagIndex >= 0 && args != null && args.size > tagIndex) args[tagIndex] as? String else null
                            val id = if (args != null && args.size > idIndex) (args[idIndex] as? Int ?: 0) else 0
                            val nmKey = "nm:" + (tag ?: "") + ":" + id
                            clearHostNativeFocus(nmKey)
                            removeActiveNotification(pkg, nmKey, id)
                        }
                    } catch (_: Throwable) {
                    }
                    return chain.proceed()
                }
            }
        }

        @JvmStatic
        fun clearHostNativeFocus(notifKey: String?) {
            if (notifKey == null || notifKey == hostNativeFocusKey) {
                hostNativeFocusKey = null
                hostNativeFocusPkg = null
                hostNativeFocusAtMs = 0L
                hostNativeCanRefresh = false
            }
        }

        @JvmStatic
        fun setRefreshDispatcherForTest(dispatcher: RefreshDispatcher?) {
            customRefreshDispatcher = dispatcher
        }

        @JvmStatic
        fun setEmbeddedForTest(embedded: Boolean) {
            embeddedRuntime = embedded
        }

        @JvmStatic
        fun resetForTest() {
            hostNativeFocusKey = null
            hostNativeFocusPkg = null
            hostNativeFocusAtMs = 0L
            hostNativeCanRefresh = false
            embeddedRuntime = false
            payloadCache.clear()
            throttleGate.clear()
            activeNotifications.clear()
            fgNotifIds.clear()
            activePromotedKeyByPkg.clear()
            lastContentSigByNotifKey.clear()
            cancelAllPendingFlushes()
            lastTelemetryAt.clear()
            customRefreshDispatcher = null
            listenerRegistered.set(false)
            NavigationTelemetryHub.resetForTest()
        }

        @JvmStatic
        fun hasHostNativeLivePayload(
            notification: Notification,
            strategy: LiveActivityPlatform.Strategy
        ): Boolean {
            val extras = notification.extras ?: return false
            if (extras.getBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, false)) {
                return false
            }
            return when (strategy) {
                LiveActivityPlatform.Strategy.HYPEROS ->
                    !extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM).isNullOrBlank()
                LiveActivityPlatform.Strategy.COLOROS,
                LiveActivityPlatform.Strategy.ANDROID_NATIVE ->
                    extras.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false) ||
                        !extras.getString(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT).isNullOrBlank() ||
                        isProgressStyleNotification(notification, extras)
                LiveActivityPlatform.Strategy.NONE -> false
            }
        }

        private fun isProgressStyleNotification(notification: Notification, extras: Bundle): Boolean {
            val tpl = try {
                extras.getString(Notification.EXTRA_TEMPLATE)
            } catch (_: Throwable) {
                null
            }
            if (!tpl.isNullOrEmpty() && tpl.contains("ProgressStyle")) {
                return true
            }
            if (Build.VERSION.SDK_INT >= 36) {
                try {
                    val m = notification.javaClass.getMethod("hasPromotableCharacteristics")
                    if (m.invoke(notification) == true) return true
                } catch (_: Throwable) {
                }
            }
            return false
        }

        @JvmStatic
        @JvmOverloads
        fun enhanceNotification(
            context: Context?,
            pkg: String,
            notifKey: String,
            notification: Notification,
            fromForegroundService: Boolean = false
        ): Notification {
            // Diagnostics already have an explicit platform and style. Reprocessing a test
            // as navigation can strip its focus payload or replace it with current route data.
            if (Build.VERSION.SDK_INT >= 26 && notification.channelId == LiveActivityPublisher.CHANNEL_ID &&
                notifKey == "nm::" + LiveActivityPublisher.TEST_NOTIFICATION_ID
            ) return notification
            ensureTelemetryListener()
            return enhanceNotificationInternal(
                context = context,
                pkg = pkg,
                notifKey = notifKey,
                notification = notification,
                fromForegroundService = fromForegroundService,
                recordActive = true,
                bypassThrottle = false
            )
        }

        private fun enhanceNotificationInternal(
            context: Context?,
            pkg: String,
            notifKey: String,
            notification: Notification,
            fromForegroundService: Boolean,
            recordActive: Boolean,
            bypassThrottle: Boolean
        ): Notification {
            if (context != null && HostPrefs.hostContext() == null) {
                HostPrefs.remember(context.applicationContext ?: context)
            }
            if (context != null && LiveActivityConfig.currentHostPrefs() == null) {
                val isEmbedded = HostPrefs.embedded()
                if (isEmbedded) {
                    LiveActivityConfig.attachHostContext(context.applicationContext ?: context, pkg, true)
                }
            }

            if (!LiveActivityConfig.isEnabled()) return notification
            val mode = LiveActivityConfig.platformMode()
            if (mode == LiveActivityConfig.PLATFORM_OFF) return notification

            val isEmbedded = embeddedRuntime || HostPrefs.embedded() ||
                EmbeddedSettingsPolicy.integrated(null, context)
            val hostCtx = context ?: resolveContext(null)
            val moduleRelay = !isEmbedded && LiveActivityConfig.moduleRelayActive(hostCtx)
            val strategy = LiveActivityPlatform.resolveStrategy(context, mode, isEmbedded)
            if (strategy == LiveActivityPlatform.Strategy.NONE && !moduleRelay) return notification

            val nowMs = SystemClock.uptimeMillis()
            val ongoingHost = fromForegroundService ||
                (notification.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE)) != 0
            val rawTelemetry = NavigationTelemetryHub.latestFresh(pkg, nowMs)
                ?: if (ongoingHost) NavigationTelemetryHub.latestStationary(pkg, nowMs) else null
            val freshTelemetry = if (rawTelemetry != null && rawTelemetry.mode == NavMode.DRIVING) {
                ModuleLiveUpdate.drivePlan?.invoke(rawTelemetry)?.data ?: rawTelemetry
            } else {
                rawTelemetry
            }
            var overwriteBareFocus = false
            val embeddedHyperOsPromoted = isEmbedded &&
                strategy == LiveActivityPlatform.Strategy.ANDROID_NATIVE &&
                LiveActivityPlatform.isXiaomiHyperOs()
            val oemNativePromoted = strategy == LiveActivityPlatform.Strategy.ANDROID_NATIVE &&
                context != null && LiveActivityPlatform.nativeSurface() != null && LiveActivityPlatform.supportsNativePromoted(context)

            if (moduleRelay && hostCtx != null) {
                // When the standalone module owns the native island (HyperOS Custom RV, ColorOS Root
                // Fluid Cloud, Android 16 opt-in sender, or API 26-35 custom RemoteViews), extract
                // guidance even from host-native focus JSON, relay it cleanly, and strip duplicate
                // focus/promoted extras from the host notification so two islands never collide.
                val scale = hostCtx.resources?.configuration?.fontScale ?: 1f
                val hostFocus = HyperIslandPayload.nativeFocus(notification, pkg, fromForegroundService, freshTelemetry, scale)
                val parsedForRelay = hostFocus?.state
                    ?: NavigationNotificationParser.parse(notification, fromForegroundService, freshTelemetry)
                if (parsedForRelay != null) {
                    if (recordActive) {
                        val cleanBase = safeCloneNotification(notification)
                        val (tag, id) = parseTagAndId(notifKey)
                        activeNotifications[notifKey] = ActiveNavNotification(
                            context = hostCtx,
                            pkg = pkg,
                            notifKey = notifKey,
                            tag = tag,
                            id = id,
                            baseNotification = cleanBase,
                            fromForegroundService = fromForegroundService,
                            sessionId = NavigationTelemetryHub.session(pkg).id,
                            lastRefreshAtMs = nowMs
                        )
                    }
                    ModuleLiveUpdate.send(hostCtx, pkg, parsedForRelay, freshTelemetry, notification.contentIntent)
                    stripHostIslandPromotionExtras(notification)
                }
                return notification
            }
            if (hasHostNativeLivePayload(notification, strategy)) {
                val hyperOs = strategy == LiveActivityPlatform.Strategy.HYPEROS
                val extras = notification.extras ?: return notification
                LiveUpdateCompat.restoreOriginalText(extras)
                if (hyperOs && recordActive) {
                    // Some hosts update a single Notification in place. Only recover the original
                    // when the current field is exactly the one we last wrote for this card.
                    val incoming = extras.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)
                    val previous = activeNotifications[notifKey] ?: activeNotifications[hostNativeFocusKey ?: ""]
                    if (previous?.pkg == pkg && previous.nativeParam != null &&
                        (previous.notifKey == notifKey || parseTagAndId(notifKey) == (previous.tag to previous.id)) &&
                        (previous.nativeParam == incoming || previous.lastNativeParam == incoming)) {
                        previous.baseNotification.extras?.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)?.let {
                            extras.putString(HyperIslandPayload.EXTRA_FOCUS_PARAM, it)
                        }
                    }
                }
                val existingFocus = notification.extras?.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM)
                val isBareHyperOs = hyperOs && HyperIslandPayload.hasBareHostFocusPayload(existingFocus)
                val ctx = hostCtx
                val scale = ctx?.resources?.configuration?.fontScale ?: 1f
                val native = if (hyperOs && !isBareHyperOs) {
                    HyperIslandPayload.nativeFocus(notification, pkg, fromForegroundService, freshTelemetry, scale)
                        ?: return notification
                } else null
                if (recordActive) {
                    hostNativeFocusKey = notifKey
                    hostNativeFocusPkg = pkg
                    hostNativeFocusAtMs = nowMs
                    hostNativeCanRefresh = hyperOs
                    // Strip previously enhanced secondary notifications so the primary host
                    // notification is the only island. A telemetry update is not a new post.
                    suppressSecondaryIslands(pkg, notifKey)
                }
                if (isBareHyperOs) {
                    val hasActionableTel = freshTelemetry != null && freshTelemetry.hasActionableContent()
                    // Also upgrade legacy protocol=1 focus notifications (missing param_island, e.g.
                    // Baidu MiPushCarGuideManager id=1798363215) when the notification itself already
                    // carries actionable guidance text (not bare boilerplate).
                    val canUpgradeLegacySelf = !hasActionableTel &&
                        HyperIslandPayload.isMissingParamIsland(existingFocus) &&
                        hasActionableSelfText(notification)
                    if (hasActionableTel || canUpgradeLegacySelf) {
                        overwriteBareFocus = true
                    } else {
                        // Bare host focus stub arrived before telemetry: still mark hostNativeFocusKey
                        // so secondary notifications yield (no duplicate island), and track this exact
                        // notification so incoming telemetry upgrades it in-place once available.
                        if (recordActive) {
                            val cleanStub = safeCloneNotification(notification)
                            if (NavigationNotificationParser.parse(cleanStub, fromForegroundService, null) != null) {
                                val (tag, id) = parseTagAndId(notifKey)
                                activeNotifications[notifKey] = ActiveNavNotification(
                                    context = ctx,
                                    pkg = pkg,
                                    notifKey = notifKey,
                                    tag = tag,
                                    id = id,
                                    baseNotification = cleanStub,
                                    fromForegroundService = fromForegroundService,
                                    sessionId = NavigationTelemetryHub.session(pkg).id,
                                    lastRefreshAtMs = 0L
                                )
                            }
                        }
                        return notification
                    }
                } else {
                    val nativeState = native?.state ?:
                        NavigationNotificationParser.parse(notification, fromForegroundService, freshTelemetry)
                    if (nativeState != null) {
                        if (recordActive && native != null) {
                            val (tag, id) = parseTagAndId(notifKey)
                            val base = safeCloneNotification(notification)
                            payloadCache.remove(notifKey)
                            throttleGate.reset(notifKey)
                            if (base !== notification) {
                                activeNotifications[notifKey] = ActiveNavNotification(
                                    ctx, pkg, notifKey, tag, id, base, fromForegroundService,
                                    NavigationTelemetryHub.session(pkg).id, nowMs, native.param, native.state.modeIconKey
                                )
                            }
                        }
                        native?.applyTo(extras)
                        LiveUpdateCompat.labelNative(notification, pkg, nativeState, scale, !hyperOs)
                        if (!hyperOs || notification.contentIntent == null) attachReturnIntent(ctx, pkg, notification)
                    }
                    return notification
                }
            }

            val nativeKey = hostNativeFocusKey
            val nativeAt = hostNativeFocusAtMs
            if (!overwriteBareFocus && nativeKey != null && nativeKey != notifKey &&
                hostNativeFocusPkg == pkg && nativeAt > 0L &&
                (nowMs - nativeAt) in 0L until HOST_NATIVE_FOCUS_TTL_MS
            ) {
                return notification
            }

            // In embedded HyperOS 3 Promoted Ongoing mode, avoid promoting two simultaneous
            // notifications from the same map app (e.g. KeepLiveService + vendor island notif).
            if (embeddedHyperOsPromoted) {
                val primaryKey = activePromotedKeyByPkg[pkg]
                if (primaryKey != null && primaryKey != notifKey && activeNotifications.containsKey(primaryKey)) {
                    stripMiuiFocusExtras(notification)
                    return notification
                }
            }

            // If the host reuses the exact same Notification instance across notify() and
            // startForeground(), clear our own previously injected extras so cleanBase stays pure
            // and fresh telemetry can re-apply without triggering already_has_focus_param.
            if (notification.extras?.getBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, false) == true) {
                stripSelfEnhancedExtras(notification)
            }

            // Snapshot clean notification before mutating extras so telemetry refreshes re-parse cleanly.
            val cleanBase = if (recordActive) safeCloneNotification(notification) else null

            val parsed = NavigationNotificationParser.parse(notification, fromForegroundService, freshTelemetry)
            if (parsed == null) {
                logSkipDiagnostic(pkg, notifKey, notification, fromForegroundService)
                return notification
            }

            if (recordActive && cleanBase != null) {
                val (tag, id) = parseTagAndId(notifKey)
                activeNotifications[notifKey] = ActiveNavNotification(
                    context = context ?: resolveContext(null),
                    pkg = pkg,
                    notifKey = notifKey,
                    tag = tag,
                    id = id,
                    baseNotification = cleanBase,
                    fromForegroundService = fromForegroundService,
                    sessionId = NavigationTelemetryHub.session(pkg).id,
                    lastRefreshAtMs = nowMs
                )
            }

            val host = hostCtx
            val state = NavigationPresentation.forMap(pkg, parsed, host?.resources?.configuration?.fontScale ?: 1f)
            val card = NavigationCardData.fromState(state, freshTelemetry)
            attachReturnIntent(host, pkg, notification)

            if (fromForegroundService || overwriteBareFocus || embeddedHyperOsPromoted ||
                (notification.flags and Notification.FLAG_ONGOING_EVENT) == 0
            ) {
                notification.flags = notification.flags or Notification.FLAG_ONGOING_EVENT
            }

            val islandStyle = LiveActivityConfig.islandStyle()
            val payloadHash = computePayloadHash(state, card, strategy, islandStyle)
            if (bypassThrottle) {
                throttleGate.reset(notifKey)
            }

            if (!throttleGate.shouldDeliver(notifKey, payloadHash, nowMs)) {
                val cached = payloadCache[notifKey]
                if (cached != null && cached.strategy == strategy && cached.islandStyle == islandStyle) {
                    return applyCached(notification, cached, context, overwriteBareFocus, embeddedHyperOsPromoted)
                }
            }
            lastContentSigByNotifKey[notifKey] = "${strategy.name}|style=$islandStyle|${card.contentSignature()}"

            return when (strategy) {
                LiveActivityPlatform.Strategy.HYPEROS -> {
                    val protocol = LiveActivityPlatform.hyperOsFocusProtocol(context).let {
                        if (it in 1..3) it else 3
                    }
                    val firstFrame = !payloadCache.containsKey(notifKey)
                    val res = HyperIslandPayload.apply(
                        notification = notification,
                        state = state,
                        protocol = protocol,
                        context = context,
                        overwriteBareFocus = overwriteBareFocus,
                        card = card,
                        firstFrame = firstFrame,
                        islandStyle = islandStyle
                    )
                    if (res.applied) {
                        val extras = notification.extras
                        payloadCache[notifKey] = CachedPayload(
                            strategy = strategy,
                            state = state,
                            card = card,
                            focusParam = res.paramJson,
                            focusPics = extras?.getBundle(HyperIslandPayload.EXTRA_FOCUS_PICS),
                            islandStyle = islandStyle
                        )
                        logTelemetry(notifKey, pkg, strategy, state)
                    }
                    notification
                }
                LiveActivityPlatform.Strategy.COLOROS,
                LiveActivityPlatform.Strategy.ANDROID_NATIVE -> {
                    val forcePromotedRebuild = embeddedHyperOsPromoted || oemNativePromoted ||
                        Build.VERSION.SDK_INT >= 36
                    val res = LiveUpdateCompat.enhance(
                        notification = notification,
                        state = state,
                        context = context,
                        forceRebuildForPromoted = forcePromotedRebuild,
                        card = card,
                        islandStyle = islandStyle
                    )
                    if (embeddedHyperOsPromoted) {
                        activePromotedKeyByPkg[pkg] = notifKey
                    }
                    payloadCache[notifKey] = CachedPayload(
                        strategy = strategy,
                        state = state,
                        card = card,
                        focusParam = null,
                        focusPics = null,
                        islandStyle = islandStyle
                    )
                    logTelemetry(notifKey, pkg, strategy, state)
                    res.notification ?: notification
                }
                LiveActivityPlatform.Strategy.NONE -> notification
            }
        }

        private fun attachReturnIntent(context: Context?, pkg: String, notification: Notification) {
            if (context == null || context.packageName != pkg || Build.VERSION.SDK_INT < 31) return
            val open = NavigationPresentation.returnIntent(context, pkg, android.os.Process.myUid(), notification.contentIntent)
            if (open != null) notification.contentIntent = open
        }

        private fun onTelemetryUpdated(
            pkg: String,
            telemetry: NavigationTelemetry,
            materialStageChange: Boolean
        ) {
            if (inHook.get() == java.lang.Boolean.TRUE) return
            if (!LiveActivityConfig.isEnabled()) return
            if (LiveActivityConfig.platformMode() == LiveActivityConfig.PLATFORM_OFF) return
            if (!NavigationTelemetryHub.isCurrent(pkg, telemetry)) return

            val nowMs = SystemClock.uptimeMillis()
            val nativeKey = hostNativeFocusKey
            val nativeActive = nativeKey != null && hostNativeFocusPkg == pkg &&
                (nowMs - hostNativeFocusAtMs) in 0L until HOST_NATIVE_FOCUS_TTL_MS
            val hostCtx = resolveContext(null)
            val relay = !embeddedRuntime && LiveActivityConfig.moduleRelayActive(hostCtx)
            if (relay) {
                val source = activeNotifications.values.filter { entry ->
                    val open = entry.baseNotification.contentIntent
                    entry.pkg == pkg && entry.sessionId == telemetry.sessionId && open != null &&
                        open.creatorPackage == pkg && open.creatorUid == android.os.Process.myUid() &&
                        (Build.VERSION.SDK_INT < 31 || open.isActivity)
                }.maxByOrNull { it.lastRefreshAtMs }
                ModuleLiveUpdate.send(hostCtx, pkg, null, telemetry, source?.baseNotification?.contentIntent)
                return
            }
            if (nativeActive && !hostNativeCanRefresh) {
                return
            }
            // Avoid racing the host map's own native focus nm.notify() refresh loop on minor ticks.
            if (nativeActive && !materialStageChange &&
                (nowMs - hostNativeFocusAtMs) in 0L until HOST_NATIVE_RACE_GUARD_MS
            ) {
                return
            }

            var target: ActiveNavNotification? = if (nativeActive) {
                activeNotifications[nativeKey]?.takeIf { it.sessionId == telemetry.sessionId }
            } else {
                null
            }
            if (!nativeActive) {
                for (entry in activeNotifications.values) {
                    if (entry.pkg == pkg && entry.sessionId == telemetry.sessionId && entry.nativeParam == null) {
                        if (target == null || entry.notifKey.startsWith("nm:")) {
                            target = entry
                        }
                    }
                }
                // If the host posted its foreground nav notification slightly before startNavi()
                // bumped sessionId (e.g. Tencent 99910001), adopt that active notification into
                // the current session so SDK telemetry (remainingDistance/ETA/progress) fuses immediately.
                if (target == null) {
                    for (entry in activeNotifications.values) {
                        if (entry.pkg == pkg && entry.nativeParam == null) {
                            if (target == null || entry.notifKey.startsWith("nm:")) {
                                target = entry
                            }
                        }
                    }
                }
            }
            if (target == null) return

            if (!materialStageChange && target.lastRefreshAtMs > 0L) {
                val elapsed = nowMs - target.lastRefreshAtMs
                if (elapsed in 0L until TELEMETRY_REFRESH_MIN_MS) {
                    scheduleTrailingFlush(pkg, (TELEMETRY_REFRESH_MIN_MS - elapsed) + 25L)
                    return
                }
            }

            cancelPendingFlush(pkg)
            inHook.set(java.lang.Boolean.TRUE)
            try {
                val cloned = safeCloneNotification(target.baseNotification)
                val updated = enhanceNotificationInternal(
                    context = target.context,
                    pkg = pkg,
                    notifKey = target.notifKey,
                    notification = cloned,
                    fromForegroundService = target.fromForegroundService,
                    recordActive = false,
                    bypassThrottle = materialStageChange
                )
                updated.flags = updated.flags or Notification.FLAG_ONLY_ALERT_ONCE
                if (activeNotifications[target.notifKey] !== target ||
                    telemetry.sessionId != NavigationTelemetryHub.currentSessionId(pkg)) return
                target.lastRefreshAtMs = nowMs
                if (target.nativeParam != null) {
                    val param = updated.extras?.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM) ?: return
                    if (param == target.lastNativeParam && telemetry.modeIconKey == target.nativeTurnKey) return
                    target.lastNativeParam = param
                    target.nativeTurnKey = telemetry.modeIconKey
                }
                dispatchRefresh(target.context, target.tag, target.id, updated)
            } catch (t: Throwable) {
                Log.w(TAG, "event=live_telemetry_refresh_err pkg=$pkg err=${t.javaClass.simpleName}")
            } finally {
                inHook.remove()
            }
        }

        private fun suppressSecondaryIslands(pkg: String, nativeNotifKey: String) {
            val (nativeTag, nativeId) = parseTagAndId(nativeNotifKey)
            val prevInHook = inHook.get()
            inHook.set(java.lang.Boolean.TRUE)
            try {
                for (entry in activeNotifications.values) {
                    if (entry.pkg != pkg || entry.notifKey == nativeNotifKey) continue
                    // Same Android notification ID/tag (e.g. nm::99910001 vs fg:KeepLiveService:99910001)
                    if (nativeId != 0 && entry.id == nativeId && entry.tag == nativeTag) continue
                    val hadEnhanced = payloadCache.remove(entry.notifKey) != null
                    throttleGate.reset(entry.notifKey)
                    if (!hadEnhanced) continue
                    val clean = safeCloneNotification(entry.baseNotification)
                    stripMiuiFocusExtras(clean)
                    clean.flags = clean.flags or Notification.FLAG_ONLY_ALERT_ONCE
                    dispatchRefresh(entry.context, entry.tag, entry.id, clean)
                    Log.i(TAG, "event=live_secondary_stripped pkg=$pkg key=${entry.notifKey} yielded_to=$nativeNotifKey")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "event=live_secondary_strip_err pkg=$pkg err=${t.javaClass.simpleName}")
            } finally {
                if (prevInHook == null) inHook.remove() else inHook.set(prevInHook)
            }
        }

        private fun stripMiuiFocusExtras(notification: Notification) {
            val extras = notification.extras ?: return
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_PARAM)
            extras.remove("miui.focus.param.custom")
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_PICS)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_ACTIONS)
            extras.remove("miui.focus.rv")
            extras.remove("miui.focus.rvNight")
            extras.remove("miui.focus.rv.night")
            extras.remove("miui.focus.rvAod")
            extras.remove("miui.focus.rv.fullAod")
            extras.remove("miui.focus.rv.island.expand")
            extras.remove("miui.focus.rv.tiny")
            extras.remove("miui.focus.rv.tinyNight")
            extras.remove(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED)
        }

        private fun stripHostIslandPromotionExtras(notification: Notification) {
            stripMiuiFocusExtras(notification)
            val extras = notification.extras ?: return
            extras.remove(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING)
            extras.remove(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT)
            NavigationCardData.clearNotificationExtras(extras)
        }

        private fun stripSelfEnhancedExtras(notification: Notification) {
            val extras = notification.extras ?: return
            LiveUpdateCompat.restoreOriginalText(extras)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_PARAM)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_PICS)
            extras.remove(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING)
            extras.remove(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT)
            extras.remove(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED)
        }

        private fun scheduleTrailingFlush(pkg: String, delayMs: Long) {
            if (pendingFlushByPkg.containsKey(pkg)) return
            val handler = resolveMainHandler() ?: return
            val task = Runnable {
                pendingFlushByPkg.remove(pkg)
                val fresh = NavigationTelemetryHub.latestFresh(pkg) ?: return@Runnable
                onTelemetryUpdated(pkg, fresh, materialStageChange = false)
            }
            if (pendingFlushByPkg.putIfAbsent(pkg, task) == null) {
                try {
                    handler.postDelayed(task, delayMs.coerceAtLeast(50L))
                } catch (_: Throwable) {
                    pendingFlushByPkg.remove(pkg, task)
                }
            }
        }

        private fun cancelPendingFlush(pkg: String) {
            val task = pendingFlushByPkg.remove(pkg) ?: return
            try {
                resolveMainHandler()?.removeCallbacks(task)
            } catch (_: Throwable) {
            }
        }

        private fun cancelAllPendingFlushes() {
            val h = mainHandlerCache
            for (task in pendingFlushByPkg.values) {
                try {
                    h?.removeCallbacks(task)
                } catch (_: Throwable) {
                }
            }
            pendingFlushByPkg.clear()
        }

        private fun resolveMainHandler(): Handler? {
            mainHandlerCache?.let { return it }
            return try {
                val looper = Looper.getMainLooper() ?: return null
                Handler(looper).also { mainHandlerCache = it }
            } catch (_: Throwable) {
                null
            }
        }

        private fun dispatchRefresh(
            context: Context?,
            tag: String?,
            id: Int,
            notification: Notification
        ) {
            val custom = customRefreshDispatcher
            if (custom != null) {
                custom.dispatch(context, tag, id, notification)
                return
            }
            val ctx = context ?: resolveContext(null) ?: return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (tag != null) {
                nm.notify(tag, id, notification)
            } else {
                nm.notify(id, notification)
            }
        }

        private fun clearActivePackage(pkg: String) {
            cancelPendingFlush(pkg)
            activePromotedKeyByPkg.remove(pkg)
            fgNotifIds.removeIf { it.startsWith("$pkg:") }
            val it = activeNotifications.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value.pkg == pkg) {
                    payloadCache.remove(e.key)
                    lastContentSigByNotifKey.remove(e.key)
                    it.remove()
                }
            }
            NavigationTelemetryHub.clear(pkg)
        }

        private fun removeActiveNotification(pkg: String, nmKey: String, id: Int) {
            fgNotifIds.remove("$pkg:$id")
            var removedSession = activeNotifications.remove(nmKey)?.takeIf { it.pkg == pkg }?.sessionId
            payloadCache.remove(nmKey)
            lastContentSigByNotifKey.remove(nmKey)
            if (activePromotedKeyByPkg[pkg] == nmKey) {
                activePromotedKeyByPkg.remove(pkg)
            }
            val it = activeNotifications.entries.iterator()
            var anyLeft = false
            while (it.hasNext()) {
                val e = it.next()
                if (e.value.pkg == pkg) {
                    if (e.value.id == id && e.key.startsWith("fg:")) {
                        if (removedSession == null) removedSession = e.value.sessionId
                        if (activePromotedKeyByPkg[pkg] == e.key) {
                            activePromotedKeyByPkg.remove(pkg)
                        }
                        payloadCache.remove(e.key)
                        it.remove()
                    } else if (e.value.sessionId == NavigationTelemetryHub.currentSessionId(pkg)) {
                        anyLeft = true
                    }
                }
            }
            // Tencent can navigate without a host notification. Cancelling an unrelated
            // notification on Activity.stop must not end a telemetry-only module session.
            if (!anyLeft && removedSession != null && removedSession == NavigationTelemetryHub.currentSessionId(pkg)) {
                cancelPendingFlush(pkg)
                NavigationTelemetryHub.clear(pkg, removedSession)
            }
        }

        private fun parseTagAndId(notifKey: String): Pair<String?, Int> {
            val parts = notifKey.split(':')
            return if (parts.size >= 3 && parts[0] == "nm") {
                Pair(parts[1].ifEmpty { null }, parts.last().toIntOrNull() ?: 0)
            } else if (parts.size >= 3 && parts[0] == "fg") {
                Pair(null, parts.last().toIntOrNull() ?: 0)
            } else {
                Pair(null, 0)
            }
        }

        private fun safeCloneNotification(src: Notification): Notification {
            return try {
                src.clone()
            } catch (_: Throwable) {
                src
            }
        }

        private fun applyCached(
            notification: Notification,
            cached: CachedPayload,
            context: Context?,
            overwriteBareFocus: Boolean,
            forceRebuildForPromoted: Boolean = false
        ): Notification {
            return when (cached.strategy) {
                LiveActivityPlatform.Strategy.HYPEROS -> {
                    val param = cached.focusParam
                    if (param != null) {
                        HyperIslandPayload.applyCached(notification, param, cached.focusPics, overwriteBareFocus)
                    }
                    notification
                }
                LiveActivityPlatform.Strategy.COLOROS,
                LiveActivityPlatform.Strategy.ANDROID_NATIVE -> {
                    val res = LiveUpdateCompat.enhance(
                        notification = notification,
                        state = cached.state,
                        context = context,
                        forceRebuildForPromoted = forceRebuildForPromoted,
                        card = cached.card,
                        islandStyle = cached.islandStyle
                    )
                    res.notification ?: notification
                }
                LiveActivityPlatform.Strategy.NONE -> notification
            }
        }

        private fun hasActionableSelfText(notification: Notification): Boolean {
            val extras = notification.extras ?: return false
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            val merged = "$title $text".trim()
            if (merged.isEmpty()) return false
            val state = NavigationNotificationParser.parse(notification, false, null) ?: return false
            val chip = state.chipText
            return chip.isNotEmpty() && chip != "正在导航" && chip != "驾车导航" && chip != "导航中"
        }

        private fun computePayloadHash(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData,
            strategy: LiveActivityPlatform.Strategy,
            islandStyle: Int = LiveActivityConfig.STYLE_RELAY
        ): Int {
            var h = card.contentSignature().hashCode()
            h = 31 * h + state.chipText.hashCode()
            h = 31 * h + strategy.ordinal
            h = 31 * h + islandStyle
            return h
        }

        private fun logSkipDiagnostic(
            pkg: String,
            notifKey: String,
            notification: Notification,
            fromFg: Boolean
        ) {
            val now = SystemClock.uptimeMillis()
            val dedup = "skip:$pkg:$notifKey"
            val lastAt = lastTelemetryAt[dedup] ?: 0L
            if (lastAt == 0L || now - lastAt >= 15_000L) {
                lastTelemetryAt[dedup] = now
                val ch = if (Build.VERSION.SDK_INT >= 26) {
                    try { notification.channelId ?: "" } catch (_: Throwable) { "" }
                } else ""
                val title = try { notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "" } catch (_: Throwable) { "" }
                val text = try { notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: "" } catch (_: Throwable) { "" }
                Log.d(
                    TAG,
                    "event=live_activity_skip pkg=$pkg key=$notifKey fg=$fromFg flags=${notification.flags}" +
                        " cat=${notification.category} ch=$ch title=$title text=$text"
                )
            }
        }

        private fun logTelemetry(
            notifKey: String,
            pkg: String,
            strategy: LiveActivityPlatform.Strategy,
            state: NavigationNotificationParser.NavigationState
        ) {
            val now = SystemClock.uptimeMillis()
            val prevKey = "$pkg:${strategy.name}:${state.modeIconKey}"
            val lastAt = lastTelemetryAt[prevKey] ?: 0L
            if (lastAt == 0L || now - lastAt >= TELEMETRY_COOLDOWN_MS) {
                lastTelemetryAt[prevKey] = now
                Log.i(
                    TAG,
                    "event=live_activity_enhanced pkg=$pkg key=$notifKey strategy=${strategy.name}" +
                        " mode=${state.mode.name} stage=${state.stage.name}" +
                        " chip=${state.chipText} progress=${state.progressPercent} icon=${state.modeIconKey}"
                )
            }
        }

        private fun resolveContext(target: Any?): Context? {
            HostPrefs.hostContext()?.let { return it }
            App.ctx()?.let { return it }
            if (target is NotificationManager) {
                if (!nmContextChecked) {
                    nmContextChecked = true
                    try {
                        val f = NotificationManager::class.java.getDeclaredField("mContext")
                        f.isAccessible = true
                        nmContextField = f
                    } catch (_: Throwable) {
                    }
                }
                try {
                    val c = nmContextField?.get(target) as? Context
                    if (c != null) return c
                } catch (_: Throwable) {
                }
            }
            return null
        }
    }
}
