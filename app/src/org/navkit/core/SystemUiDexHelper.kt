package org.navkit.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clean-room dynamic plugin ClassLoader discovery and structural reflection utilities for
 * SystemUI hooks (shared across HyperOS and ColorOS root hooks).
 *
 * All ClassLoader and Executable caches use weak references so dynamically unloaded SystemUI
 * plugins are never pinned in memory.
 */
object SystemUiDexHelper {

    private const val TAG = "NKCoreSysUiDex"
    private const val MAX_REMEMBERED_PLUGINS = 16

    private val pluginFactoryClasses = arrayOf(
        "com.android.systemui.shared.plugins.PluginInstance\$PluginFactory",
        "com.android.systemui.shared.plugins.PluginInstance\$Factory",
    )

    private val pluginFactoryMethods = setOf(
        "createPlugin",
        "createPluginContext",
        "createClassLoader",
        "access\$getCacheClassLoader",
    )

    private val dexLoaderClasses = arrayOf(
        "dalvik.system.BaseDexClassLoader",
        "dalvik.system.PathClassLoader",
    )

    private class PluginObserver(
        val targetPluginPkg: String,
        val onLoaded: (ClassLoader, Context?) -> Unit,
    ) {
        val notifiedLoaders: MutableSet<ClassLoader> =
            Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>()))
    }

    private data class KnownPlugin(
        val loaderRef: WeakReference<ClassLoader>,
        val contextRef: WeakReference<Context?>,
        val packageHint: String?,
    )

    private val observers = CopyOnWriteArrayList<PluginObserver>()
    private val knownPlugins = CopyOnWriteArrayList<KnownPlugin>()

    private val hookedHostLoaders: MutableSet<ClassLoader> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>()))

    private val dexConstructorsInstalled = AtomicBoolean(false)

    private val hookedMembers: MutableMap<Executable, MutableSet<String>> =
        Collections.synchronizedMap(WeakHashMap<Executable, MutableSet<String>>())

    private val hookCounter = AtomicInteger(0)

    private val dexCtorDepth = ThreadLocal<IdentityHashMap<ClassLoader, Int>>()
    private val dexDispatchGuard = ThreadLocal<Boolean>()

    fun observePluginClassLoader(
        module: XposedInterface,
        hostCl: ClassLoader,
        targetPluginPkg: String,
        onLoaded: (ClassLoader, Context?) -> Unit,
    ) {
        if (SystemUiCrashGuard.isSafeMode()) return

        val observer = PluginObserver(targetPluginPkg, onLoaded)
        observers.add(observer)

        // Replay any already-observed plugin ClassLoaders to newly registered observers.
        replayKnownPlugins(observer)

        // Install PluginInstance$PluginFactory / Factory hooks once per host ClassLoader.
        if (hookedHostLoaders.add(hostCl)) {
            installPluginFactoryHooks(module, hostCl)
        }

        // Install BaseDexClassLoader / PathClassLoader fallback once per process.
        if (dexConstructorsInstalled.compareAndSet(false, true)) {
            installDexLoaderFallback(module)
        }
    }

    fun findClassOrNull(cl: ClassLoader, vararg candidates: String): Class<*>? {
        for (name in candidates) {
            if (name.isEmpty()) continue
            try {
                return Class.forName(name, false, cl)
            } catch (_: Throwable) {
            }
            try {
                return cl.loadClass(name)
            } catch (_: Throwable) {
            }
        }
        return null
    }

    fun findMethodOrNull(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                val method = current.getDeclaredMethod(name, *paramTypes)
                method.isAccessible = true
                return method
            } catch (_: Throwable) {
            }
            current = current.superclass
        }
        return null
    }

    fun findMethodsBySignature(
        clazz: Class<*>,
        returnType: Class<*>?,
        vararg paramTypes: Class<*>,
    ): List<Method> {
        val result = ArrayList<Method>()
        val seenKeys = HashSet<String>()
        var current: Class<*>? = clazz
        while (current != null) {
            val declared = try {
                current.declaredMethods
            } catch (_: Throwable) {
                emptyArray()
            }
            for (method in declared) {
                if (returnType != null && method.returnType != returnType) continue
                if (!method.parameterTypes.contentEquals(paramTypes)) continue
                val key = buildSignatureKey(method)
                if (seenKeys.add(key)) {
                    try {
                        method.isAccessible = true
                    } catch (_: Throwable) {
                    }
                    result.add(method)
                }
            }
            current = current.superclass
        }
        return result
    }

    fun safeHook(
        module: XposedInterface,
        member: Executable,
        tag: String,
        callback: (XposedInterface.Chain) -> Any?,
    ): Boolean {
        if (SystemUiCrashGuard.isSafeMode() || SystemUiCrashGuard.isHookDisabled(tag)) {
            return false
        }

        val shouldInstall = synchronized(hookedMembers) {
            val tags = hookedMembers.getOrPut(member) { HashSet() }
            tags.add(tag)
        }
        if (!shouldInstall) {
            return true
        }

        return try {
            try {
                member.isAccessible = true
            } catch (_: Throwable) {
            }
            val hookId = "nk_sysui_${tag}_${hookCounter.incrementAndGet()}"
            val builder = module.hook(member)
                .setId(hookId)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)

            builder.intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (SystemUiCrashGuard.isSafeMode() || SystemUiCrashGuard.isHookDisabled(tag)) {
                        return chain.proceed()
                    }
                    val tracked = TrackedChain(chain)
                    return try {
                        callback(tracked)
                    } catch (t: Throwable) {
                        if (tracked.proceedThrew) {
                            throw t
                        }
                        SystemUiCrashGuard.recordHookError(tag, t)
                        if (tracked.proceeded) {
                            tracked.proceedResult
                        } else {
                            chain.proceed()
                        }
                    }
                }
            })
            true
        } catch (t: Throwable) {
            synchronized(hookedMembers) {
                hookedMembers[member]?.remove(tag)
            }
            SystemUiCrashGuard.recordHookError(tag, t)
            false
        }
    }

    fun safeDeoptimize(module: XposedInterface, member: Executable): Boolean {
        return try {
            module.deoptimize(member)
        } catch (_: Throwable) {
            false
        }
    }

    private fun installPluginFactoryHooks(module: XposedInterface, hostCl: ClassLoader) {
        for (className in pluginFactoryClasses) {
            val factoryClass = findClassOrNull(hostCl, className) ?: continue
            val methods = try {
                factoryClass.declaredMethods
            } catch (_: Throwable) {
                continue
            }
            for (method in methods) {
                if (method.name !in pluginFactoryMethods) continue
                val tag = "plugin_factory_${factoryClass.simpleName}_${method.name}"
                safeHook(module, method, tag) { chain ->
                    val result = chain.proceed()
                    runCatching {
                        handlePluginFactoryResult(chain.thisObject, result)
                    }
                    result
                }
            }
        }
    }

    private fun handlePluginFactoryResult(factoryObj: Any?, result: Any?) {
        if (result == null) return
        val pkgHint = extractPluginPackageHint(factoryObj)
        when (result) {
            is Context -> {
                val cl = result.classLoader ?: return
                val pkg = runCatching { result.packageName }.getOrNull() ?: pkgHint
                dispatchPluginCandidate(cl, result, pkg)
            }
            is ClassLoader -> {
                dispatchPluginCandidate(result, null, pkgHint)
            }
            else -> {
                val cl = result.javaClass.classLoader ?: return
                dispatchPluginCandidate(cl, null, pkgHint)
            }
        }
    }

    private fun installDexLoaderFallback(module: XposedInterface) {
        val bootCl = ClassLoader.getSystemClassLoader() ?: return
        for (className in dexLoaderClasses) {
            val loaderClass = findClassOrNull(bootCl, className) ?: continue
            val ctors = try {
                loaderClass.declaredConstructors
            } catch (_: Throwable) {
                continue
            }
            for (ctor in ctors) {
                safeHook(module, ctor, "dex_loader_${loaderClass.simpleName}") { chain ->
                    val cl = chain.thisObject as? ClassLoader ?: return@safeHook chain.proceed()
                    var depths = dexCtorDepth.get()
                    if (depths == null) {
                        depths = IdentityHashMap()
                        dexCtorDepth.set(depths)
                    }
                    val depth = depths[cl] ?: 0
                    depths[cl] = depth + 1
                    var completed = false
                    try {
                        val result = chain.proceed()
                        completed = true
                        result
                    } finally {
                        if (depth == 0) {
                            depths.remove(cl)
                            if (depths.isEmpty()) dexCtorDepth.remove()
                        } else {
                            depths[cl] = depth
                        }
                        if (completed && depth == 0 && dexDispatchGuard.get() != true) {
                            dexDispatchGuard.set(true)
                            try {
                                dispatchPluginCandidate(cl, null, null)
                            } finally {
                                dexDispatchGuard.remove()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun dispatchPluginCandidate(loader: ClassLoader, ctx: Context?, packageHint: String?) {
        val desc = runCatching { loader.toString() }.getOrDefault("")
        if (isEmptyDexLoader(desc) && packageHint == null && ctx == null) return

        var matchedAny = false
        for (observer in observers) {
            if (!matchesPluginTarget(observer.targetPluginPkg, loader, ctx, packageHint, desc)) {
                continue
            }
            matchedAny = true
            notifyObserverOnce(observer, loader, ctx)
        }

        if (matchedAny) {
            rememberPlugin(loader, ctx, packageHint ?: runCatching { ctx?.packageName }.getOrNull())
        }
    }

    private fun notifyObserverOnce(observer: PluginObserver, loader: ClassLoader, ctx: Context?) {
        if (!observer.notifiedLoaders.add(loader)) return
        SystemUiCrashGuard.runSafe("plugin_observer_${observer.targetPluginPkg}", Unit) {
            Log.i(TAG, "Plugin ClassLoader matched target=${observer.targetPluginPkg} loader=${loader.javaClass.simpleName}")
            observer.onLoaded(loader, ctx)
        }
    }

    private fun replayKnownPlugins(observer: PluginObserver) {
        val stale = ArrayList<KnownPlugin>()
        for (entry in knownPlugins) {
            val loader = entry.loaderRef.get()
            if (loader == null) {
                stale.add(entry)
                continue
            }
            val ctx = entry.contextRef.get()
            val desc = runCatching { loader.toString() }.getOrDefault("")
            if (matchesPluginTarget(observer.targetPluginPkg, loader, ctx, entry.packageHint, desc)) {
                notifyObserverOnce(observer, loader, ctx)
            }
        }
        if (stale.isNotEmpty()) {
            knownPlugins.removeAll(stale.toSet())
        }
    }

    private fun rememberPlugin(loader: ClassLoader, ctx: Context?, packageHint: String?) {
        val exists = knownPlugins.any { it.loaderRef.get() === loader }
        if (exists) return
        while (knownPlugins.size >= MAX_REMEMBERED_PLUGINS) {
            knownPlugins.removeAt(0)
        }
        knownPlugins.add(KnownPlugin(WeakReference(loader), WeakReference(ctx), packageHint))
    }

    private fun matchesPluginTarget(
        targetPkg: String,
        loader: ClassLoader,
        ctx: Context?,
        packageHint: String?,
        loaderDesc: String,
    ): Boolean {
        val ctxPkg = runCatching { ctx?.packageName }.getOrNull()
        if (ctxPkg != null && ctxPkg == targetPkg) return true
        if (packageHint != null && packageHint == targetPkg) return true
        if (loaderDesc.contains(targetPkg, ignoreCase = true)) return true

        // APK folder names often differ from the plugin package name (e.g. MIUISystemUIPlugin.apk
        // for miui.systemui.plugin, or OplusSystemUIPlugin / SystemUIPlugin for com.oplus.systemui.plugins).
        if (targetPkg == "miui.systemui.plugin") {
            if (loaderDesc.contains("MIUISystemUIPlugin", ignoreCase = true) ||
                loaderDesc.contains("MiuiSystemUIPlugin", ignoreCase = true)
            ) {
                return true
            }
            if (loaderDesc.contains(".apk", ignoreCase = true) &&
                findClassOrNull(
                    loader,
                    "miui.systemui.notification.NotificationSettingsManager",
                    "miui.systemui.notification.focus.FocusNotificationController",
                ) != null
            ) {
                return true
            }
        } else if (targetPkg == "com.oplus.systemui.plugins") {
            if (loaderDesc.contains("OplusSystemUIPlugin", ignoreCase = true) ||
                loaderDesc.contains("SystemUIPlugins", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun extractPluginPackageHint(factoryObj: Any?): String? {
        if (factoryObj == null) return null
        return runCatching {
            var clazz: Class<*>? = factoryObj.javaClass
            while (clazz != null && clazz != Any::class.java) {
                for (field in clazz.declaredFields) {
                    val fieldType = field.type
                    if (fieldType == ApplicationInfo::class.java) {
                        field.isAccessible = true
                        val info = field.get(factoryObj) as? ApplicationInfo
                        if (!info?.packageName.isNullOrEmpty()) return@runCatching info!!.packageName
                    } else if (fieldType.name == "android.content.ComponentName") {
                        field.isAccessible = true
                        val cn = field.get(factoryObj)
                        val pkg = cn?.javaClass?.getMethod("getPackageName")?.invoke(cn) as? String
                        if (!pkg.isNullOrEmpty()) return@runCatching pkg
                    }
                }
                clazz = clazz.superclass
            }
            null
        }.getOrNull()
    }

    private fun isEmptyDexLoader(desc: String): Boolean {
        return desc.isEmpty() ||
            desc.contains("DexPathList[[],") ||
            desc.contains("DexPathList[[directory \".\"],")
    }

    private fun buildSignatureKey(method: Method): String {
        val sb = StringBuilder(method.name).append('(')
        for (p in method.parameterTypes) {
            sb.append(p.name).append(',')
        }
        return sb.append(')').toString()
    }

    private class TrackedChain(
        private val delegate: XposedInterface.Chain,
    ) : XposedInterface.Chain {
        var proceeded: Boolean = false
            private set
        var proceedThrew: Boolean = false
            private set
        var proceedResult: Any? = null
            private set

        override fun getExecutable(): Executable = delegate.executable

        override fun getThisObject(): Any? = delegate.thisObject

        override fun getArgs(): List<Any?> = delegate.args

        override fun getArg(index: Int): Any? = delegate.getArg(index)

        override fun proceed(): Any? {
            proceeded = true
            return try {
                delegate.proceed().also { proceedResult = it }
            } catch (t: Throwable) {
                proceedThrew = true
                throw t
            }
        }

        override fun proceed(args: Array<out Any?>): Any? {
            proceeded = true
            return try {
                delegate.proceed(args).also { proceedResult = it }
            } catch (t: Throwable) {
                proceedThrew = true
                throw t
            }
        }

        override fun proceedWith(thisObject: Any): Any? {
            proceeded = true
            return try {
                delegate.proceedWith(thisObject).also { proceedResult = it }
            } catch (t: Throwable) {
                proceedThrew = true
                throw t
            }
        }

        override fun proceedWith(thisObject: Any, args: Array<out Any?>): Any? {
            proceeded = true
            return try {
                delegate.proceedWith(thisObject, args).also { proceedResult = it }
            } catch (t: Throwable) {
                proceedThrew = true
                throw t
            }
        }
    }
}
