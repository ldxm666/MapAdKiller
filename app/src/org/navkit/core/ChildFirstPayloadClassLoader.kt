package org.navkit.core

import dalvik.system.PathClassLoader
import java.net.URL

/**
 * Child-first ClassLoader for signed Non-Root hot-update payload APKs.
 *
 * <p>Platform classes, Kotlin stdlib, libxposed APIs, and the thin parent bootstrap bridge
 * (including JNI holder [NativeLabelAssets]) stay strictly parent-first so Xposed hook
 * contracts and JNI native bindings remain unified across the process. Every other
 * {@code org.navkit.*} class (vendor adapters, Live Activity / Island stack, FloatingPanel,
 * DefaultConfig, UpdateChecker, PayloadUpdater, PayloadRuntimeEntry) resolves child-first from
 * the verified hot payload APK, overriding bundled shell classes cleanly.
 */
class ChildFirstPayloadClassLoader(
    dexPath: String,
    parent: ClassLoader
) : PathClassLoader(dexPath, parent) {

    @Throws(ClassNotFoundException::class)
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        val loaded = findLoadedClass(name)
        if (loaded != null) {
            if (resolve) resolveClass(loaded)
            return loaded
        }

        if (isParentFirst(name)) {
            return super.loadClass(name, resolve)
        }

        try {
            val found = findClass(name)
            if (resolve) resolveClass(found)
            return found
        } catch (_: ClassNotFoundException) {
            // Fall back to parent shell loader if class is absent in payload.
        }

        return super.loadClass(name, resolve)
    }

    override fun getResource(name: String): URL? {
        return findResource(name) ?: super.getResource(name)
    }

    companion object {
        private val PARENT_FIRST_PREFIXES = arrayOf(
            "java.",
            "javax.",
            "sun.",
            "dalvik.",
            "android.",
            "androidx.",
            "org.json.",
            "org.xml.",
            "org.w3c.",
            "org.apache.",
            "kotlin.",
            "kotlinx.",
            "io.github.libxposed.",
            "org.lsposed.",
            "org.matrix.",
        )

        private val SHELL_BRIDGE_CLASSES = arrayOf(
            "org.navkit.core.MainHook",
            "org.navkit.core.LspatchOriginGuard",
            "org.navkit.core.EmbeddedSettingsPolicy",
            "org.navkit.core.NativeLabelAssets",
            "org.navkit.core.NativeLibraryCache",
            "org.navkit.core.PayloadBootstrap",
            "org.navkit.core.ChildFirstPayloadClassLoader",
            "org.navkit.core.PayloadSignatureVerifier",
            "org.navkit.core.PayloadHostBridge",
        )

        @JvmStatic
        fun isParentFirst(name: String): Boolean {
            for (prefix in PARENT_FIRST_PREFIXES) {
                if (name.startsWith(prefix)) return true
            }
            for (cls in SHELL_BRIDGE_CLASSES) {
                if (name == cls) return true
                if (name.length > cls.length && name.startsWith(cls) && name[cls.length] == '$') {
                    return true
                }
            }
            return false
        }
    }
}
