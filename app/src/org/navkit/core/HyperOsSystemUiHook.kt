package org.navkit.core

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.View
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Adjust the module's expanded card only. SystemUI and XMS decide notification eligibility. */
object HyperOsSystemUiHook {

    private const val TAG = "NKCoreHyperOsHook"
    private const val PLUGIN_PACKAGE = "miui.systemui.plugin"
    private const val MODULE_PACKAGE = "org.navkit.geoassist"
    private const val PROBE_METHOD = "nk_island_probe"
    private const val EXTRA_MIUI_PKG = "miui.pkg.name"
    private const val MODULE_EXPANDED_MAX_HEIGHT_DP = 236f
    private const val MODULE_EXPANDED_BG_COLOR = 0xFF060E19.toInt()

    private val NOTIFICATION_PROVIDER_CLASSES = arrayOf(
        "com.android.systemui.statusbar.notification.NotificationProviderPublic",
        "com.android.systemui.statusbar.notification.NotificationProvider",
        "com.miui.systemui.notification.NotificationProviderPublic",
        "com.miui.systemui.notification.NotificationProvider",
    )

    private val DYNAMIC_ISLAND_BASE_CONTENT_CLASSES = arrayOf(
        "miui.systemui.dynamicisland.window.content.DynamicIslandBaseContentView",
        "com.miui.systemui.dynamicisland.window.content.DynamicIslandBaseContentView",
    )

    private val DYNAMIC_ISLAND_WINDOW_VIEW_CLASSES = arrayOf(
        "miui.systemui.dynamicisland.window.DynamicIslandWindowView",
        "com.miui.systemui.dynamicisland.window.DynamicIslandWindowView",
    )

    private val DYNAMIC_ISLAND_CONTENT_VIEW_CLASSES = arrayOf(
        "miui.systemui.dynamicisland.window.content.DynamicIslandContentView",
        "com.miui.systemui.dynamicisland.window.content.DynamicIslandContentView",
    )

    private val MI_BLUR_COMPAT_CLASSES = arrayOf(
        "miui.systemui.util.MiBlurCompat",
        "com.miui.systemui.util.MiBlurCompat",
    )

    private val initialized = AtomicBoolean(false)
    private val pluginLoaded = AtomicBoolean(false)
    private val providerProbeInstalled = AtomicBoolean(false)
    private val expandedHeightUnlocked = AtomicBoolean(false)
    private val expandedBgClean = AtomicBoolean(false)

    private val inspectedLoaders: MutableSet<ClassLoader> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>()))

    fun init(module: XposedInterface, hostCl: ClassLoader, sysUiCtx: Context?): Boolean {
        if (SystemUiCrashGuard.isSafeMode(sysUiCtx)) {
            Log.w(TAG, "Skipping HyperOS SystemUI hook: CrashGuard SAFE_MODE active")
            return false
        }
        if (!initialized.compareAndSet(false, true)) {
            return isActive()
        }

        return SystemUiCrashGuard.runSafe("hyperos_init", false) {
            inspectClassLoader(module, hostCl, isPlugin = false)

            SystemUiDexHelper.observePluginClassLoader(module, hostCl, PLUGIN_PACKAGE) { pluginCl, _ ->
                pluginLoaded.set(true)
                inspectClassLoader(module, pluginCl, isPlugin = true)
            }

            Log.i(TAG, "HyperOS hook initialized: ${statusSummary()}")
            true
        }
    }

    fun isActive(): Boolean {
        if (SystemUiCrashGuard.isSafeMode()) return false
        return providerProbeInstalled.get() || expandedHeightUnlocked.get() || expandedBgClean.get()
    }

    fun statusSummary(): String {
        return "vendor=hyperos active=${isActive()} probe=${providerProbeInstalled.get()} " +
            "expandedHeight=${expandedHeightUnlocked.get()} expandedBgClean=${expandedBgClean.get()} " +
            "pluginLoaded=${pluginLoaded.get()} ${SystemUiCrashGuard.statusSummary()}"
    }

    private fun inspectClassLoader(module: XposedInterface, cl: ClassLoader, isPlugin: Boolean) {
        if (!inspectedLoaders.add(cl)) return

        hookNotificationProviders(module, cl)
        hookExpandedIslandHeight(module, cl, isPlugin)
        hookExpandedIslandBackground(module, cl, isPlugin)
    }

    private fun hookNotificationProviders(module: XposedInterface, cl: ClassLoader) {
        val seenClasses = HashSet<Class<*>>()
        for (className in NOTIFICATION_PROVIDER_CLASSES) {
            val clazz = SystemUiDexHelper.findClassOrNull(cl, className) ?: continue
            if (!seenClasses.add(clazz)) continue

            val call3 = SystemUiDexHelper.findMethodOrNull(
                clazz,
                "call",
                String::class.java,
                String::class.java,
                Bundle::class.java,
            )
            if (call3 != null && call3.declaringClass == clazz) {
                if (SystemUiDexHelper.safeHook(module, call3, "hyperos_probe_call3") { chain ->
                        val methodName = chain.getArg(0) as? String
                        if (methodName == PROBE_METHOD) {
                            buildProbeBundle()
                        } else {
                            chain.proceed()
                        }
                    }
                ) {
                    providerProbeInstalled.set(true)
                    Log.i(TAG, "Hooked ${clazz.name}.call(3) for $PROBE_METHOD")
                }
            }

            val call4 = SystemUiDexHelper.findMethodOrNull(
                clazz,
                "call",
                String::class.java,
                String::class.java,
                String::class.java,
                Bundle::class.java,
            )
            if (call4 != null && call4.declaringClass == clazz) {
                if (SystemUiDexHelper.safeHook(module, call4, "hyperos_probe_call4") { chain ->
                        val methodName = chain.getArg(1) as? String
                        if (methodName == PROBE_METHOD) {
                            buildProbeBundle()
                        } else {
                            chain.proceed()
                        }
                    }
                ) {
                    providerProbeInstalled.set(true)
                    Log.i(TAG, "Hooked ${clazz.name}.call(4) for $PROBE_METHOD")
                }
            }
        }
    }

    /**
     * Lifts HyperOS 3's 168dp expanded height clamp to 236dp STRICTLY for [MODULE_PACKAGE]'s
     * custom island card so 5-stage combo transit cards (~210dp) and bottom grabber clearance
     * render without squishing. Restores the stock max-height field in `finally` so no system
     * or third-party island is ever affected.
     */
    private fun hookExpandedIslandHeight(
        module: XposedInterface,
        cl: ClassLoader,
        isPlugin: Boolean,
    ) {
        val baseClass = SystemUiDexHelper.findClassOrNull(cl, *DYNAMIC_ISLAND_BASE_CONTENT_CLASSES)
            ?: return
        val maxHeightField = findFieldInHierarchy(baseClass, "expandedViewMaxHeight") ?: return

        val methods = try {
            baseClass.declaredMethods
        } catch (_: Throwable) {
            return
        }

        val targetMethod = methods.firstOrNull { method ->
            method.name == "updateExpandedSize" &&
                method.parameterTypes.size == 3 &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType &&
                !method.parameterTypes[2].isPrimitive
        } ?: return

        val dataClass = targetMethod.parameterTypes[2]
        val getExtrasMethod = SystemUiDexHelper.findMethodOrNull(dataClass, "getExtras")
        val getKeyMethod = SystemUiDexHelper.findMethodOrNull(dataClass, "getKey")
        if (getExtrasMethod == null && getKeyMethod == null) return

        // Prevent ART from inlining updateExpandedSize into DynamicIslandWindowView.updateExpandedView.
        SystemUiDexHelper.findClassOrNull(cl, *DYNAMIC_ISLAND_WINDOW_VIEW_CLASSES)?.let { windowClass ->
            try {
                for (m in windowClass.declaredMethods) {
                    if (m.name == "updateExpandedView") {
                        SystemUiDexHelper.safeDeoptimize(module, m)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (SystemUiDexHelper.safeHook(module, targetMethod, "hyperos_expanded_size") { chain ->
                val self = chain.thisObject
                val islandData = chain.args.getOrNull(2)
                if (self !is View || !isModuleExpandedIsland(islandData, getExtrasMethod, getKeyMethod)) {
                    return@safeHook chain.proceed()
                }

                val density = self.context?.resources?.displayMetrics?.density ?: 0f
                if (density <= 0f) {
                    return@safeHook chain.proceed()
                }
                val targetMaxPx = (MODULE_EXPANDED_MAX_HEIGHT_DP * density + 0.5f).toInt()
                val origMaxPx = maxHeightField.getInt(self)
                if (targetMaxPx <= origMaxPx) {
                    return@safeHook chain.proceed()
                }

                try {
                    maxHeightField.setInt(self, targetMaxPx)
                    chain.proceed()
                } finally {
                    maxHeightField.setInt(self, origMaxPx)
                }
            }
        ) {
            expandedHeightUnlocked.set(true)
            Log.i(TAG, "Hooked ${baseClass.name}.updateExpandedSize (max=${MODULE_EXPANDED_MAX_HEIGHT_DP}dp, plugin=$isPlugin)")
        }
    }

    /**
     * Suppresses HyperOS 3's frosted `MiBlurCompat` blend (`#ff7a7a7a` LINEAR_LIGHT +
     * `#ff338000` LAB + `#b30d0d0d` wallpaper blur) STRICTLY on [MODULE_PACKAGE]'s expanded
     * card (`DynamicIslandExpandedView` / fake expanded view) so our deep midnight `#060E19`
     * radial gradient renders true-to-color without grey-blue wallpaper bleed along the edges.
     * Mirrors HyperOS's own non-blur branch (`setMiViewBlurModeCompat(view, 0)` +
     * `clearMiBackgroundBlendColorCompat(view)` + solid `#060E19` background). Never affects
     * collapsed pills or any other app/system island.
     */
    private fun hookExpandedIslandBackground(
        module: XposedInterface,
        cl: ClassLoader,
        isPlugin: Boolean,
    ) {
        val baseClass = SystemUiDexHelper.findClassOrNull(cl, *DYNAMIC_ISLAND_BASE_CONTENT_CLASSES)
            ?: return
        val updateBgMethod = SystemUiDexHelper.findMethodOrNull(
            baseClass,
            "updateBackgroundBg",
            View::class.java,
            Boolean::class.javaPrimitiveType!!,
        ) ?: return
        val getCurrentData = SystemUiDexHelper.findMethodOrNull(baseClass, "getCurrentIslandData")
            ?: return
        val getExpandedView = SystemUiDexHelper.findMethodOrNull(baseClass, "getExpandedView")
        val getFakeExpandedView = SystemUiDexHelper.findMethodOrNull(baseClass, "getFakeExpandedView")
        if (getExpandedView == null && getFakeExpandedView == null) return

        val dataClass = getCurrentData.returnType
        val getExtrasMethod = SystemUiDexHelper.findMethodOrNull(dataClass, "getExtras")
        val getKeyMethod = SystemUiDexHelper.findMethodOrNull(dataClass, "getKey")
        if (getExtrasMethod == null && getKeyMethod == null) return

        val blurCompatClass = SystemUiDexHelper.findClassOrNull(cl, *MI_BLUR_COMPAT_CLASSES)
        val setBlurModeCompat = blurCompatClass?.let {
            SystemUiDexHelper.findMethodOrNull(
                it,
                "setMiViewBlurModeCompat",
                View::class.java,
                Int::class.javaPrimitiveType!!,
            )
        }
        val clearBlendCompat = blurCompatClass?.let {
            SystemUiDexHelper.findMethodOrNull(
                it,
                "clearMiBackgroundBlendColorCompat",
                View::class.java,
            )
        }

        // Prevent ART from inlining updateBackgroundBg into its synthetic $default or ContentView caller.
        try {
            for (m in baseClass.declaredMethods) {
                if (m.name == "updateBackgroundBg\$default") {
                    SystemUiDexHelper.safeDeoptimize(module, m)
                }
            }
        } catch (_: Throwable) {
        }
        SystemUiDexHelper.findClassOrNull(cl, *DYNAMIC_ISLAND_CONTENT_VIEW_CLASSES)?.let { contentClass ->
            try {
                for (m in contentClass.declaredMethods) {
                    if (m.name == "updateExpandedView") {
                        SystemUiDexHelper.safeDeoptimize(module, m)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (SystemUiDexHelper.safeHook(module, updateBgMethod, "hyperos_expanded_bg") { chain ->
                val self = chain.thisObject
                val targetView = chain.args.getOrNull(0) as? View
                if (self == null || targetView == null) {
                    return@safeHook chain.proceed()
                }
                val expanded = getExpandedView?.let { runCatching { it.invoke(self) }.getOrNull() }
                val fakeExpanded = getFakeExpandedView?.let { runCatching { it.invoke(self) }.getOrNull() }
                if (targetView !== expanded && targetView !== fakeExpanded) {
                    return@safeHook chain.proceed()
                }
                val currentData = runCatching { getCurrentData.invoke(self) }.getOrNull()
                if (!isModuleExpandedIsland(currentData, getExtrasMethod, getKeyMethod)) {
                    return@safeHook chain.proceed()
                }

                runCatching { setBlurModeCompat?.invoke(null, targetView, 0) }
                runCatching { clearBlendCompat?.invoke(null, targetView) }
                targetView.setBackgroundColor(MODULE_EXPANDED_BG_COLOR)
                null
            }
        ) {
            expandedBgClean.set(true)
            Log.i(TAG, "Hooked ${baseClass.name}.updateBackgroundBg (opaque=#060E19, plugin=$isPlugin)")
        }
    }

    private fun isModuleExpandedIsland(
        islandData: Any?,
        getExtrasMethod: Method?,
        getKeyMethod: Method?,
    ): Boolean {
        if (islandData == null) return false
        val extras = if (getExtrasMethod != null) {
            runCatching { getExtrasMethod.invoke(islandData) as? Bundle }.getOrNull()
        } else {
            null
        }
        val pkg = extras?.getString(EXTRA_MIUI_PKG)
        if (!pkg.isNullOrEmpty()) {
            return pkg == MODULE_PACKAGE
        }
        val key = if (getKeyMethod != null) {
            runCatching { getKeyMethod.invoke(islandData) as? String }.getOrNull()
        } else {
            null
        }
        if (!key.isNullOrEmpty() && key.contains("|$MODULE_PACKAGE|")) {
            return true
        }
        return false
    }

    private fun findFieldInHierarchy(startClass: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = startClass
        while (cur != null && cur != Any::class.java) {
            try {
                val field = cur.getDeclaredField(fieldName)
                if (field.type == Int::class.javaPrimitiveType) {
                    field.isAccessible = true
                    return field
                }
            } catch (_: Throwable) {
            }
            cur = cur.superclass
        }
        return null
    }

    private fun buildProbeBundle(): Bundle {
        return Bundle().apply {
            putBoolean("active", isActive())
            putString("vendor", "hyperos")
            // The display probe has no authority to certify a sender.
            putBoolean("customFocus", false)
            putBoolean("passXms", false)
            putBoolean("expandedHeight", expandedHeightUnlocked.get())
            putBoolean("expandedBgClean", expandedBgClean.get())
            putBoolean("safeMode", SystemUiCrashGuard.isSafeMode())
            putBoolean("pluginLoaded", pluginLoaded.get())
            putString("summary", statusSummary())
        }
    }
}
