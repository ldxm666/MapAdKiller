package org.navkit.tgeo

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** Tencent downloads Personal Center independently of its base APK and creates a new class loader. */
internal object TmapMineDynamic {
    private const val LOADER = "com.tencent.kuikly.core.render.android.context.dynamic.KuiklyDexClassLoader"
    private const val PAGE_VERSION = "920001287"
    private const val TOOLBAR_BRANCH = "x2.h\$d\$c\$b\$c\$d\$c\$c\$c\$b"
    private val installed = WeakHashMap<ClassLoader, Boolean>()
    private val factories = arrayOf(
        Factory("y2.d1", "a", Spec.K_MY_POINTS),
        Factory("y2.y0", "b", Spec.K_MY_PERSONALIZATION),
        Factory("y2.y", "a", Spec.K_MY_MINIPROGRAM),
        Factory("y2.d", "a", Spec.K_MY_ACTIVITY_ZONE),
        Factory("y2.r1", "a", Spec.K_MY_VEHICLE)
    )

    private data class Factory(val name: String, val method: String, val key: String)

    fun install(host: ClassLoader) {
        val loaderType = H.cls(host, LOADER) ?: return
        val factory = H.method(H.cls(host, "$LOADER\$Companion"), "a", String::class.java, ClassLoader::class.java)
        if (factory?.returnType != loaderType) return
        H.hook(factory, "tmap_mine_dynamic_loader") { chain ->
            val path = chain.getArg(0) as? String
            val loader = chain.proceed()
            if (loader is ClassLoader) {
                val version = pageVersion(path)
                val poiVersion = bundleVersion(path, "kuiklyPoi")
                val routeVersion = bundleVersion(path, "kuiklyRoute")
                try {
                    if (version != null) bind(loader, version)
                    else if (poiVersion != null) bindPoi(loader, poiVersion)
                    else if (routeVersion != null) bindRoute(loader, routeVersion)
                } catch (e: Exception) {
                    H.log("tmap_mine_dynamic bind_failed=${e.javaClass.simpleName}")
                } catch (e: LinkageError) {
                    H.log("tmap_mine_dynamic bind_failed=${e.javaClass.simpleName}")
                }
            }
            loader
        }
    }

    @JvmStatic
    fun pageVersion(path: String?): String? = bundleVersion(path, "kuiklyPersonalCenter")

    @JvmStatic
    fun bundleVersion(path: String?, prefix: String): String? {
        val normalized = path?.replace('\\', '/') ?: return null
        if (normalized.substringAfterLast('/') != "kuikly_dynamic.apk") return null
        val parent = normalized.substringBeforeLast('/').substringAfterLast('/')
        if (!parent.startsWith("$prefix.")) return null
        return parent.substringAfter('.').takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    @Synchronized
    private fun bindPoi(loader: ClassLoader, version: String) {
        if (installed.put(loader, true) != null) return
        val ads = TmapAds.installPoiDynamic(loader)
        val look = TmapLookAndLook.installDynamic(loader)
        H.log("tmap_poi_dynamic version=$version installed=${ads + look}")
    }

    @Synchronized
    private fun bindRoute(loader: ClassLoader, version: String) {
        if (installed.put(loader, true) != null) return
        val ads = TmapAds.installRouteDynamic(loader)
        H.log("tmap_route_dynamic version=$version installed=$ads")
    }

    @Synchronized
    private fun bind(loader: ClassLoader, version: String) {
        if (installed.put(loader, true) != null) return
        if (version != PAGE_VERSION) {
            H.log("tmap_mine_dynamic unsupported_version=$version")
            return
        }
        val parent = H.cls(loader, "k0.n0") ?: return
        val block = H.cls(loader, "w3.l") ?: return
        val row = H.cls(loader, "p0.d") ?: return
        var count = 0
        for (entry in factories) {
            val owner = H.cls(loader, entry.name)?.takeIf { it.classLoader === loader }
            val method = H.method(owner, entry.method, parent, block) ?: continue
            if (method.returnType == Void.TYPE && Modifier.isStatic(method.modifiers) &&
                H.hook(method, "tmap_mine_dynamic_${entry.key}", filter(entry.key))) count++
        }
        // Both toolbar branches use z2.d with different models. Intercept each call site.
        for (branch in arrayOf("k", "l")) {
            val owner = H.cls(loader, "$TOOLBAR_BRANCH\$$branch")?.takeIf { it.classLoader === loader }
            val method = H.method(owner, "d", row) ?: continue
            if (method.returnType == Void.TYPE && H.hook(method, "tmap_mine_dynamic_toolbar_$branch",
                    filter(Spec.K_MY_FAVORITES))) count++
        }
        // Unlogged-in login subtitle ("前往积分中心领取奖励"): ApolloLoginConfig -> g3.d.a()
        val loginCfg = H.cls(loader, "g3.d")?.takeIf { it.classLoader === loader }
        val getGuideText = H.method(loginCfg, "a")
        if (getGuideText != null && getGuideText.returnType == String::class.java &&
            H.hook(getGuideText, "tmap_mine_dynamic_login_subtitle", XposedInterface.Hooker { chain ->
                val raw = chain.proceed() as? String
                if (TmapMine.isPromoLoginSubtitle(raw)) "" else raw
            })) count++
        H.log("tmap_mine_dynamic version=$version installed=$count/${factories.size + 3}")
    }

    private fun filter(key: String) = XposedInterface.Hooker { chain ->
        if (Cfg.visible(key)) chain.proceed()
        else {
            Diag.count("mine_dynamic_$key", 1, 1)
            null
        }
    }
}
