package org.navkit.core

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean-room entry point invoked via reflection from MainHook ONLY for `com.android.systemui`.
 *
 * Installs SystemUiCrashGuard, detects the ROM vendor (HyperOS vs ColorOS), dispatches to the
 * matching vendor hook, and registers an exported dynamic ping/pong BroadcastReceiver inside
 * SystemUI's Application so MapAdKiller can verify active SystemUI hook status.
 */
object SystemUiIslandHook {

    private const val TAG = "NKCoreSysUiIsland"
    private const val MODULE_PACKAGE = "org.navkit.geoassist"
    private const val ACTION_PING = "org.navkit.geoassist.ISLAND_HOOK_PING"
    private const val ACTION_PONG = "org.navkit.geoassist.ISLAND_HOOK_PONG"
    private const val COLOROS_HOOK_CLASS = "org.navkit.core.ColorOsFluidCloudHook"

    private const val VENDOR_HYPEROS = "hyperos"
    private const val VENDOR_COLOROS = "coloros"
    private const val VENDOR_UNKNOWN = "unknown"

    private val initialized = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)

    @Volatile
    private var detectedVendor: String = VENDOR_UNKNOWN

    @JvmStatic
    fun init(module: XposedInterface, hostCl: ClassLoader) {
        init(module, hostCl, currentApplicationOrNull(hostCl))
    }

    @JvmStatic
    fun init(module: XposedInterface, hostCl: ClassLoader, sysUiCtx: Context?) {
        if (!initialized.compareAndSet(false, true)) return

        val resolvedCtx = sysUiCtx ?: currentApplicationOrNull(hostCl)
        SystemUiCrashGuard.install(resolvedCtx)
        if (SystemUiCrashGuard.isSafeMode(resolvedCtx)) {
            Log.w(TAG, "SAFE_MODE active; SystemUI island hooks disabled")
            return
        }

        val vendor = detectVendor(hostCl)
        detectedVendor = vendor
        Log.i(TAG, "Initializing SystemUI island hooks vendor=$vendor")

        when (vendor) {
            VENDOR_HYPEROS -> {
                SystemUiCrashGuard.runSafe("dispatch_hyperos", false) {
                    HyperOsSystemUiHook.init(module, hostCl, resolvedCtx)
                }
            }
            VENDOR_COLOROS -> {
                SystemUiCrashGuard.runSafe("dispatch_coloros", false) {
                    invokeColorOsInit(module, hostCl, resolvedCtx)
                }
            }
            else -> {
                Log.i(TAG, "Unsupported SystemUI ROM vendor=$vendor; skipping vendor hooks")
            }
        }

        if (resolvedCtx != null) {
            registerPingReceiver(resolvedCtx)
        }
        hookApplicationOnCreate(module, hostCl)
    }

    private fun hookApplicationOnCreate(module: XposedInterface, hostCl: ClassLoader) {
        val appClass = SystemUiDexHelper.findClassOrNull(hostCl, "android.app.Application")
            ?: Application::class.java
        val onCreate = SystemUiDexHelper.findMethodOrNull(appClass, "onCreate") ?: return
        SystemUiDexHelper.safeHook(module, onCreate, "sysui_app_on_create") { chain ->
            val result = chain.proceed()
            val app = chain.thisObject as? Application
            if (app != null) {
                runCatching {
                    SystemUiCrashGuard.install(app)
                    registerPingReceiver(app)
                }
            }
            result
        }
    }

    private fun registerPingReceiver(context: Context) {
        val appCtx = runCatching { context.applicationContext ?: context }.getOrNull() ?: return
        if (!receiverRegistered.compareAndSet(false, true)) return

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                if (intent?.action != ACTION_PING) return
                SystemUiCrashGuard.runSafe("sysui_ping_reply", Unit) {
                    val reply = buildPongIntent()
                    ctx.sendBroadcast(reply)
                }
            }
        }

        val filter = IntentFilter(ACTION_PING)
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appCtx.registerReceiver(receiver, filter)
            }
            true
        }.getOrElse { t ->
            Log.w(TAG, "Failed to register SystemUI ping receiver: ${t.javaClass.simpleName}: ${t.message}")
            false
        }

        if (!ok) {
            receiverRegistered.set(false)
        } else {
            Log.i(TAG, "Registered SystemUI ping receiver action=$ACTION_PING")
        }
    }

    private fun buildPongIntent(): Intent {
        val safeMode = SystemUiCrashGuard.isSafeMode()
        val vendor = detectedVendor
        val customFocus = if (vendor == VENDOR_HYPEROS) HyperOsSystemUiHook.isCustomFocusUnlocked() else false
        val passXms = if (vendor == VENDOR_HYPEROS) HyperOsSystemUiHook.isXmsUnlocked() else false
        val fluidCloud = if (vendor == VENDOR_COLOROS) invokeColorOsBoolean("isActive") else false
        val customViewReady = if (vendor == VENDOR_COLOROS) invokeColorOsBoolean("isCustomViewReady") else false
        val active = when (vendor) {
            VENDOR_HYPEROS -> HyperOsSystemUiHook.isActive()
            VENDOR_COLOROS -> fluidCloud
            else -> false
        }
        val summary = when (vendor) {
            VENDOR_HYPEROS -> HyperOsSystemUiHook.statusSummary()
            VENDOR_COLOROS -> invokeColorOsSummary()
            else -> "vendor=$vendor active=false ${SystemUiCrashGuard.statusSummary()}"
        }

        return Intent(ACTION_PONG).apply {
            setPackage(MODULE_PACKAGE)
            putExtra("active", active)
            putExtra("vendor", vendor)
            putExtra("customFocus", customFocus)
            putExtra("passXms", passXms)
            putExtra("fluidCloud", fluidCloud)
            putExtra("customViewReady", customViewReady)
            putExtra("safeMode", safeMode)
            putExtra("summary", summary)
        }
    }

    private fun detectVendor(hostCl: ClassLoader): String {
        val hyperOsVer = getSystemProperty("ro.mi.os.version.name")
        val miuiVer = getSystemProperty("ro.miui.ui.version.name")
        if (hyperOsVer.isNotEmpty() || miuiVer.isNotEmpty()) {
            return VENDOR_HYPEROS
        }

        val oplusVer = getSystemProperty("ro.build.version.oplusrom")
        val oppoVer = getSystemProperty("ro.build.version.opporom")
        if (oplusVer.isNotEmpty() || oppoVer.isNotEmpty()) {
            return VENDOR_COLOROS
        }

        if (SystemUiDexHelper.findClassOrNull(
                hostCl,
                "com.android.systemui.statusbar.notification.NotificationProviderPublic",
                "miui.systemui.notification.NotificationSettingsManager",
                "com.miui.systemui.notification.NotificationSettingsManager",
            ) != null
        ) {
            return VENDOR_HYPEROS
        }

        if (SystemUiDexHelper.findClassOrNull(
                hostCl,
                "com.oplus.systemui.statusbar.seeding.CapsulePluginContainerController",
            ) != null
        ) {
            return VENDOR_COLOROS
        }

        val manufacturer = (Build.MANUFACTURER ?: "").lowercase(Locale.ROOT)
        val brand = (Build.BRAND ?: "").lowercase(Locale.ROOT)
        return when {
            manufacturer in setOf("xiaomi", "redmi", "poco") || brand in setOf("xiaomi", "redmi", "poco") ->
                VENDOR_HYPEROS
            manufacturer in setOf("oppo", "oneplus", "realme") || brand in setOf("oppo", "oneplus", "realme") ->
                VENDOR_COLOROS
            else -> VENDOR_UNKNOWN
        }
    }

    private fun getSystemProperty(key: String): String {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val getter = clazz.getDeclaredMethod("get", String::class.java, String::class.java)
            (getter.invoke(null, key, "") as? String)?.trim().orEmpty()
        }.getOrDefault("")
    }

    private fun currentApplicationOrNull(hostCl: ClassLoader): Context? {
        return runCatching {
            val at = SystemUiDexHelper.findClassOrNull(hostCl, "android.app.ActivityThread")
                ?: Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    private fun resolveColorOsHook(): Pair<Class<*>, Any?>? {
        return runCatching {
            val clazz = Class.forName(COLOROS_HOOK_CLASS)
            val instance = runCatching { clazz.getField("INSTANCE").get(null) }.getOrNull()
            clazz to instance
        }.getOrNull()
    }

    private fun invokeColorOsInit(
        module: XposedInterface,
        hostCl: ClassLoader,
        sysUiCtx: Context?,
    ): Boolean {
        val (clazz, instance) = resolveColorOsHook() ?: return false
        val method = SystemUiDexHelper.findMethodOrNull(
            clazz,
            "init",
            XposedInterface::class.java,
            ClassLoader::class.java,
            Context::class.java,
        ) ?: return false
        return (method.invoke(instance, module, hostCl, sysUiCtx) as? Boolean) ?: false
    }

    private fun invokeColorOsBoolean(methodName: String): Boolean {
        return runCatching {
            val (clazz, instance) = resolveColorOsHook() ?: return false
            val method = SystemUiDexHelper.findMethodOrNull(clazz, methodName) ?: return false
            (method.invoke(instance) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun invokeColorOsSummary(): String {
        return runCatching {
            val (clazz, instance) = resolveColorOsHook() ?: return "vendor=coloros active=false unavailable"
            val method = SystemUiDexHelper.findMethodOrNull(clazz, "statusSummary")
                ?: return "vendor=coloros active=false"
            (method.invoke(instance) as? String) ?: "vendor=coloros"
        }.getOrDefault("vendor=coloros error")
    }
}
