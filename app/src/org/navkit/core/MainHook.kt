package org.navkit.core

import android.util.Log

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * v2.0.0 合并版的**唯一 Xposed 入口**（`META-INF/xposed/java_init.list` 只有这一行）。
 *
 * <p>分发模型：
 * <ul>
 *   <li><b>SystemUI 进程（Root LSPosed）</b>：严格隔离，仅在 `com.android.systemui` 主进程直接调用
 *       `SystemUiIslandHook.init(...)`，不加载地图或热更代码。</li>
 *   <li><b>Root LSPosed 地图进程</b>：100% 旁路 `PayloadBootstrap`，零额外开销直接调用
 *       [PayloadRuntimeEntry]。</li>
 *   <li><b>免 root 内置版（LSPatch）</b>：先执行 [LspatchOriginGuard] 保护，再由
 *       [PayloadBootstrap] 解析已签名的热更 Payload（或回退到内置工厂代码）并转发至
 *       [PayloadRuntimeEntry]。</li>
 * </ul>
 */
class MainHook : XposedModule() {

    @Volatile
    private var loadedProcess: String? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        loadedProcess = param.processName
        Log.i(TAG, "event=module_loaded process=" + loadedProcess +
            " api=" + getApiVersion() + " framework=" + getFrameworkName())
        // SystemUI 进程严格隔离：跳过 LSPatch 校验、热更引导与三家地图模块初始化，避免任何地图逻辑
        // 或 libnavkit_style.so 在 com.android.systemui 中执行。
        if ("com.android.systemui" == loadedProcess ||
            (loadedProcess != null && loadedProcess!!.startsWith("com.android.systemui:"))) {
            return
        }
        // Root LSPosed 模式：100% 旁路 PayloadBootstrap，零额外 ClassLoader / 磁盘开销。
        if (!EmbeddedSettingsPolicy.integrated(getFrameworkName(), null)) {
            PayloadRuntimeEntry.onModuleLoaded(this, param)
            return
        }
        // 免 root 内置版（LSPatch）：在 LoadedApk 打开 cache/lspatch/origin/<crc>.apk 之前
        // 校验其完整性；若被系统清缓存或子进程并发截断，则加进程锁原子重建（修复 #72 次日闪退）。
        try {
            LspatchOriginGuard.ensureValid(loadedProcess, getFrameworkName())
        } catch (t: Throwable) {
            Log.w(TAG, "lspatch origin guard failed", t)
        }
        PayloadBootstrap.dispatchOnModuleLoaded(this, param)
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val pkg: String = param.packageName ?: return
        val process = loadedProcess
        if ("com.android.systemui" == pkg) {
            if (EmbeddedSettingsPolicy.integrated(getFrameworkName(), null)) {
                return
            }
            val isSysUiSubprocess = process != null && process.contains(":")
            if (!isSysUiSubprocess) {
                try {
                    val hookClass = Class.forName("org.navkit.core.SystemUiIslandHook")
                    val initMethod = hookClass.getDeclaredMethod(
                        "init",
                        XposedInterface::class.java,
                        ClassLoader::class.java
                    )
                    initMethod.invoke(null, this, param.classLoader)
                } catch (t: Throwable) {
                    Log.w(TAG, "systemui island hook init failed", t)
                }
            }
            return
        }
        if (!EmbeddedSettingsPolicy.integrated(getFrameworkName(), null)) {
            PayloadRuntimeEntry.onPackageReady(this, param)
            return
        }
        PayloadBootstrap.dispatchOnPackageReady(this, param)
    }

    private fun isUtilitySubprocess(processName: String?): Boolean =
        PayloadRuntimeEntry.isUtilitySubprocess(processName)

    private fun shouldForwardSubprocess(pkg: String, processName: String): Boolean =
        PayloadRuntimeEntry.shouldForwardSubprocess(pkg, processName)

    companion object {
        const val TAG = "NKCore"
    }
}