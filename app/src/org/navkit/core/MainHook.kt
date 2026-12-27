package org.navkit.core

import android.app.Application
import android.app.Instrumentation
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * v2.0.0 合并版的**唯一 Xposed 入口**（`META-INF/xposed/java_init.list` 只有这一行）。
 *
 * 两个模块的 hook 代码原样保留，各自仍用自己的：
 *   - 日志 TAG（BMapClean / MapAdKiller）
 *   - 配置 group（nk_bgeo_prefs / nk_amap_prefs）
 *   - 静态工具类（H / Config / Spec …）
 * 这里只做分发 + 顶层日志，**不做任何合并改写**，把回归风险压到最低。
 *
 * 进程视角（免 root 内置版：只并入高德）：
 *   com.autonavi.minimap → mapadkiller（去广告 + 首页/我的页 UI）+ 悬浮窗入口
 *
 * 三家都要收到回调，**转发一次都不能少**：一个 APK 只能有一个
 * `META-INF/xposed/java_init.list` 入口，另外两半自己没有入口。
 * 免 root 精简构建会把百度/腾讯的代码换成 no-op 桩类
 * （见 tools/build_variant.py 的 STUBS），所以这里的转发在两种构建里都能编译 ——
 * 曾经为了省事直接把转发删掉，结果完整模块的百度也跟着失效了。
 */
class MainHook : XposedModule() {

    @Volatile
    private var loadedProcess: String? = null
    private val appCreateHooked = AtomicBoolean(false)

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        loadedProcess = param.processName
        Log.i(TAG, "event=module_loaded process=" + loadedProcess +
            " api=" + getApiVersion() + " framework=" + getFrameworkName())
        // 免 root 内置版（LSPatch）：在 LoadedApk 打开 cache/lspatch/origin/<crc>.apk 之前
        // 校验其完整性；若被系统清缓存或子进程并发截断，则加进程锁原子重建（修复 #72 次日闪退）。
        try {
            LspatchOriginGuard.ensureValid(loadedProcess, getFrameworkName())
        } catch (t: Throwable) {
            Log.w(TAG, "lspatch origin guard failed", t)
        }
        try {
            org.navkit.geoassist.MainHook.onModuleLoaded(this, param)
        } catch (t: Throwable) {
            Log.w(TAG, "amap module_loaded failed", t)
        }
        // 百度那一半同样要收到 onModuleLoaded：它的 H.module 必须在挂钩之前被赋值，
        // 否则每一次 hook 都会以 "miss <id> (module null)" 失败 —— 装了等于没装。
        try {
            org.navkit.bgeo.MainHook.onModuleLoaded(this, param)
        } catch (t: Throwable) {
            Log.w(TAG, "baidu module_loaded failed", t)
        }
        // 腾讯那一半同样要收到 onModuleLoaded：tmapclean.H.module 必须在挂钩之前被赋值，
        // 否则每一次 hook 都会以 "miss <id> (module null)" 失败 —— 装了等于没装。
        try {
            org.navkit.tgeo.MainHook.onModuleLoaded(this, param)
        } catch (t: Throwable) {
            Log.w(TAG, "tencent module_loaded failed", t)
        }
        // ★ 2.4.0（Android 17 + LSPosed 启动闪退修复）：
        // 不再在 onModuleLoaded（进程 <pre-initialized> 阶段）提前 dlopen libnavkit_style.so。
        // Android 17 上此阶段宿主 ApplicationInfo / linker namespace 尚未就绪，提前
        // System.loadLibrary 会触发启动崩溃。统一延后到 onPackageReady 里的 retryNativeLabels
        // 启动（高德 map_assets/style_X_Main* 远在 onPackageReady 之后才打开，功能完全无损）。
    }

    /**
     * Retry the native label library once the host's {@code ApplicationInfo} exists.
     *
     * <p>At module-load time there is no ApplicationInfo, so the only paths available are the
     * linker search path and the module APK. In an integrated LSPatch build neither can supply
     * the library: the patcher drops the {@code lib/} level from the nested module APK, and the
     * module class loader never searches the host's own native library directory. The patched
     * host APK therefore also carries a copy at {@code lib/<abi>/libnavkit_style.so}, which
     * the platform extracts -- this is where that copy is picked up.
     */
    private fun retryNativeLabels(param: XposedModuleInterface.PackageReadyParam) {
        try {
            var directory: String? = null
            // ⚠ 不要写 param.getApplicationInfo()：编译 stub 与运行时都没有这个方法
            // （同一族接口实测缺方法，见 stub-src 里的说明），调用即 NoSuchMethodError。
            // 这条路径本身只是"再试一次"，反射拿不到就保持 null，让
            // NativeLabelAssets 走它自己的其余候选目录。
            try {
                val m = param.javaClass.getMethod("getApplicationInfo")
                val info = m.invoke(param)
                if (info is android.content.pm.ApplicationInfo) {
                    directory = info.nativeLibraryDir
                }
            } catch (ignored: Throwable) {
                // 方法不存在：directory 保持 null。
            }
            Class.forName("org.navkit.core.NativeLabelAssets")
                .getMethod("start", String::class.java, String::class.java)
                .invoke(null, loadedProcess, directory)
        } catch (t: Throwable) {
            Log.i(TAG, "native label library not re-checked: $t")
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val pkg: String? = param.packageName
        if (pkg == null) return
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
                    org.navkit.geoassist.MainHook.onPackageReady(this, param)
                } catch (t: Throwable) {
                    Log.e(TAG, "subprocess forward failed", t)
                }
            }
            return
        }

        retryNativeLabels(param)

        EmbeddedSettings.install(this, param, process)

        // 免 root 内置版：把悬浮窗入口挂进地图自己的窗口。
        // 只在集成模式下有意义（LSPatch 把模块并进宿主），普通 LSPosed 安装时
        // 模块自带设置页，不需要也不应该在别人的窗口里画东西。
        //
        // 注意：这里不能用 App.app() 做宿主探测 —— onPackageReady 时宿主 Application
        // 还没创建，拿到的是 null。框架名是此时唯一可用的信号。
        if (EmbeddedSettingsPolicy.integrated(getFrameworkName(), null)) {
            FloatingHooks.install(this, pkg, true)
        }

        // 百度内置版：长按底部「我的」那一格 ≈750ms 弹出面板 —— 这是「关掉悬浮球之后」
        // 唯一的找回入口（百度内置版没有 MainActivity、也没有 tab 入口）。
        // 内部自带三道门控：模块模式跳过 / 非百度进程跳过 / 锚点缺失跳过，任何一道不满足都
        // 一条 hook 都不装。
        //
        // ★ 2.3.1：在调用前再过滤一次。BaiduMineEntry 内部的门控本身是安全的（不满足就
        //   一条 hook 都不装），但每个进程都仍要付一次 Vendor.host() 状态机 + 一行 Log.i：
        //   腾讯地图 5 个进程 ⇒ 每次冷启动 5 行
        //   `baidu_mine_entry_skipped reason=not_baidu host=com.tencent.map`。
        //   排障时这些噪音还会盖住真正有用的行；一个字符串比较就能全省掉。
        // 仅在百度主进程挂载 UI 入口（避免 :SandBoxProcess / :bdservice_v1 子进程挂载无效 UI 钩子）。
        if (org.navkit.geoassist.MainHook.PKG_BMAP == pkg) {
            try {
                BaiduMineEntry.install(this, pkg, param.classLoader)
            } catch (t: Throwable) {
                Log.w(TAG, "baidu mine entry install failed", t)
            }
        }

        // 高德 / 百度 / 腾讯：去广告基线（含 SDK 自动检索）。
        // 本变体（免 root 内置版）只并入高德，但仍保留 mapadkiller 自己的基线分发，
        // 它内部已经按包名分别处理三家，不会重复安装。
        try {
            org.navkit.geoassist.MainHook.onPackageReady(this, param)
        } catch (t: Throwable) {
            Log.e(TAG, "amap install failed", t)
        }

        // 实况活动通知增强（小米 HyperOS 超级岛 / OPPO ColorOS 流体云 / Android 16+ Live Updates）：
        // 仅在三大地图主进程安装，子进程不挂。
        if (EmbeddedSettingsPolicy.isHostPackage(pkg)) {
            try {
                LiveActivityHook.install(this, param)
            } catch (t: Throwable) {
                Log.w(TAG, "live activity install failed", t)
            }
        }

        // #81-2 修复：在普通 LSPosed 模式下不装 FloatingHooks，导致 Application 创建后
        // HostPrefs.remember(app) 未及时触发，实验特性（3D 建筑去除/锁帧）可能因冷启早期拿不到
        // Context/配置而偶发漏装。挂一次 callApplicationOnCreate 即可在 Application 就绪瞬间补检。
        if (org.navkit.geoassist.MainHook.PKG_AMAP == pkg
                && appCreateHooked.compareAndSet(false, true)) {
            try {
                val m = Instrumentation::class.java.getDeclaredMethod(
                        "callApplicationOnCreate", Application::class.java)
                hook(m).setId("core_amap_app_create").intercept(object : XposedInterface.Hooker {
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
    }

    private fun isUtilitySubprocess(process: String?): Boolean {
        if (process == null) return false
        val colon = process.indexOf(':')
        if (colon < 0) return false
        val suffix = process.substring(colon + 1).lowercase(java.util.Locale.ROOT)
        return suffix == "pushservice" ||
            suffix.contains("crash") ||
            suffix.startsWith("lite") ||
            suffix.startsWith("download") ||
            suffix.startsWith("remote") ||
            suffix == "qqplayerprocess" ||
            suffix == "installerror" ||
            suffix.startsWith("bdservice")
    }

    private fun shouldForwardSubprocess(pkg: String, process: String): Boolean {
        if (org.navkit.geoassist.MainHook.PKG_AMAP == pkg) {
            return process.endsWith(":locationservice") || process.endsWith(":widgetProvider")
        }
        if (org.navkit.geoassist.MainHook.PKG_BMAP == pkg) {
            return process.endsWith(":SandBoxProcess")
        }
        return false
    }

    companion object {
        const val TAG = "NKCore"
    }
}