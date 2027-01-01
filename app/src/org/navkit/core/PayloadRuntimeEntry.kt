package org.navkit.core

import android.app.Application
import android.app.Instrumentation
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hot-updatable runtime entrypoint invoked inside the active payload ClassLoader (or directly
 * from the bundled shell when no hot payload is active or when running under Root LSPosed).
 *
 * <p>Owns all map-vendor hook forwarding, floating orb wiring, Live Activity / Island hooks,
 * parent-child JNI mask provider registration, and post-startup health confirmation for the
 * 2-crash rollback circuit breaker.
 */
object PayloadRuntimeEntry {

    private const val TAG = "NKCore"

    @Volatile
    private var loadedProcess: String? = null

    private val appCreateHooked = AtomicBoolean(false)
    private val healthConfirmArmed = AtomicBoolean(false)

    @JvmStatic
    fun onModuleLoaded(module: XposedModule, param: XposedModuleInterface.ModuleLoadedParam) {
        loadedProcess = param.processName
        try {
            org.navkit.geoassist.MainHook.onModuleLoaded(module, param)
        } catch (t: Throwable) {
            Log.w(TAG, "amap module_loaded failed", t)
        }
        // 百度那一半同样要收到 onModuleLoaded：它的 H.module 必须在挂钩之前被赋值，
        // 否则每一次 hook 都会以 "miss <id> (module null)" 失败 —— 装了等于没装。
        try {
            org.navkit.bgeo.MainHook.onModuleLoaded(module, param)
        } catch (t: Throwable) {
            Log.w(TAG, "baidu module_loaded failed", t)
        }
        // 腾讯那一半同样要收到 onModuleLoaded：tmapclean.H.module 必须在挂钩之前被赋值，
        // 否则每一次 hook 都会以 "miss <id> (module null)" 失败 —— 装了等于没装。
        try {
            org.navkit.tgeo.MainHook.onModuleLoaded(module, param)
        } catch (t: Throwable) {
            Log.w(TAG, "tencent module_loaded failed", t)
        }
    }

    @JvmStatic
    fun onPackageReady(module: XposedModule, param: XposedModuleInterface.PackageReadyParam) {
        val pkg: String = param.packageName ?: return
        val process = loadedProcess
        if (isUtilitySubprocess(process)) {
            return
        }

        var dataDir: String? = null
        try {
            val info = param.javaClass.getMethod("getApplicationInfo").invoke(param)
            if (info is android.content.pm.ApplicationInfo) {
                dataDir = info.dataDir
            }
        } catch (_: Throwable) {
        }
        HostPrefs.hintPackage(pkg, dataDir)

        val isSubprocess = process != null && process.contains(":")
        if (isSubprocess) {
            if (shouldForwardSubprocess(pkg, process!!)) {
                try {
                    org.navkit.geoassist.MainHook.onPackageReady(module, param)
                } catch (t: Throwable) {
                    Log.e(TAG, "subprocess forward failed", t)
                }
            }
            return
        }

        // Bridge live POI mask providers from this runtime (child payload or bundled) into the
        // parent-first JNI holder NativeLabelAssets before arming libnavkit_style.so.
        try {
            PayloadHostBridge.setNativeMaskProviders(
                amapMask = { AmapPanel.mapPoiHiddenMask() },
                baiduVisible = { BaiduPanel.mapPoiVisible() }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "native mask provider bridge failed", t)
        }

        retryNativeLabels(param)

        EmbeddedSettings.install(module, param, process)

        // 免 root 内置版：把悬浮窗入口挂进地图自己的窗口。
        if (EmbeddedSettingsPolicy.integrated(module.frameworkName, null)) {
            FloatingHooks.install(module, pkg, true)
        }

        // 仅在百度主进程挂载 UI 入口（避免 :SandBoxProcess / :bdservice_v1 子进程挂载无效 UI 钩子）。
        if (org.navkit.geoassist.MainHook.PKG_BMAP == pkg) {
            try {
                BaiduMineEntry.install(module, pkg, param.classLoader)
            } catch (t: Throwable) {
                Log.w(TAG, "baidu mine entry install failed", t)
            }
        }

        try {
            org.navkit.geoassist.MainHook.onPackageReady(module, param)
        } catch (t: Throwable) {
            Log.e(TAG, "amap install failed", t)
        }

        // 实况活动通知增强（小米 HyperOS 超级岛 / OPPO ColorOS 流体云 / Android 16+ Live Updates）：
        // 仅在三大地图主进程安装，子进程不挂。
        if (EmbeddedSettingsPolicy.isHostPackage(pkg)) {
            try {
                LiveActivityHook.install(module, param)
            } catch (t: Throwable) {
                Log.w(TAG, "live activity install failed", t)
            }
        }

        // #81-2 修复：在普通 LSPosed 模式下不装 FloatingHooks，补检高德实验特性。
        if (org.navkit.geoassist.MainHook.PKG_AMAP == pkg &&
            appCreateHooked.compareAndSet(false, true)
        ) {
            try {
                val m = Instrumentation::class.java.getDeclaredMethod(
                    "callApplicationOnCreate", Application::class.java
                )
                module.hook(m).setId("core_amap_app_create").intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            val app = chain.getArg(0) as? Application
                            if (app != null && org.navkit.geoassist.MainHook.PKG_AMAP == app.packageName) {
                                HostPrefs.remember(app)
                                org.navkit.geoassist.MainHook.ensureAmapExperimentalHooks()
                            }
                        } catch (_: Throwable) {
                        }
                        return chain.proceed()
                    }
                })
            } catch (t: Throwable) {
                Log.w(TAG, "amap app create hook failed", t)
            }
        }

        // Hot payload health confirmation: clear boot.json immediately once host
        // Application.onCreate completes without throwing so intentional host self-restarts
        // (e.g. Baidu 1.3s network restart or Amap 0.3s splash restart) never falsely trip the
        // 2-crash rollback guard, while genuine boot crashes during DEX load / onModuleLoaded /
        // onPackageReady / Application.onCreate still never reach markRuntimeHealthy().
        if (PayloadHostBridge.isHotPayloadActive() &&
            EmbeddedSettingsPolicy.isHostPackage(pkg) &&
            healthConfirmArmed.compareAndSet(false, true)
        ) {
            armHealthConfirmation(module)
        }
    }

    private fun armHealthConfirmation(module: XposedModule) {
        try {
            HostPrefs.onContextReady(Runnable { PayloadHostBridge.markRuntimeHealthy() })
        } catch (_: Throwable) {
        }
        try {
            val m = Instrumentation::class.java.getDeclaredMethod(
                "callApplicationOnCreate", Application::class.java
            )
            module.hook(m).setId("core_payload_health").intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    PayloadHostBridge.markRuntimeHealthy()
                    return result
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "payload health hook unavailable", t)
        }
    }

    private fun retryNativeLabels(param: XposedModuleInterface.PackageReadyParam) {
        try {
            var directory: String? = null
            try {
                val m = param.javaClass.getMethod("getApplicationInfo")
                val info = m.invoke(param)
                if (info is android.content.pm.ApplicationInfo) {
                    directory = info.nativeLibraryDir
                }
            } catch (_: Throwable) {
            }
            Class.forName("org.navkit.core.NativeLabelAssets")
                .getMethod("start", String::class.java, String::class.java)
                .invoke(null, loadedProcess, directory)
        } catch (t: Throwable) {
            Log.i(TAG, "native label library not re-checked: $t")
        }
    }

    internal fun isUtilitySubprocess(process: String?): Boolean {
        if (process == null) return false
        val colon = process.indexOf(':')
        if (colon < 0) return false
        val suffix = process.substring(colon + 1).lowercase(Locale.ROOT)
        return suffix == "pushservice" ||
            suffix.contains("crash") ||
            suffix.startsWith("lite") ||
            suffix.startsWith("download") ||
            suffix.startsWith("remote") ||
            suffix == "qqplayerprocess" ||
            suffix == "installerror" ||
            suffix.startsWith("bdservice")
    }

    internal fun shouldForwardSubprocess(pkg: String, process: String): Boolean {
        if (org.navkit.geoassist.MainHook.PKG_AMAP == pkg) {
            return process.endsWith(":locationservice") || process.endsWith(":widgetProvider")
        }
        if (org.navkit.geoassist.MainHook.PKG_BMAP == pkg) {
            return process.endsWith(":SandBoxProcess")
        }
        return false
    }
}
