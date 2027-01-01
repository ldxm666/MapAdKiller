package org.navkit.tgeo

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.WeakHashMap
import java.util.concurrent.Executors

/** A private derivative of Tencent's CURRENT style. Never edits the host's files.
 * The native stylization loader already supports per-point-style `base.disable`.
 * Both LSPatch and LSPosed use this same SDK path; no ABI offsets or fake overlays.
 */
object TmapPoiCategories {
    private class State {
        var context = WeakReference<Context>(null)
        // A known non-home view vetoes a stale home style, and vice versa.
        var home: Boolean? = null
        var scene: Int? = null
        var sceneObserved = false
        var original: String? = null
        var applied: String? = null
        var enabled: Float? = null
        var generation = 0
    }
    private val states = WeakHashMap<Any, State>()
    private val applying = ThreadLocal<Boolean>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "NK-Tencent-POI").apply { isDaemon = true }
    }
    private var catalogueKey = ""
    private var catalogue: Map<Int, Int> = emptyMap()
    private var catalogueHash = ""

    private fun state(controller: Any): State = synchronized(states) {
        states.getOrPut(controller) { State() }
    }

    @JvmStatic fun install(cl: ClassLoader) {
        val controller = H.cls(cl, "com.tencent.mapsdk2.internal.controllers.l")
        H.hookSig(controller, "setStylizationAssetPath", "tmap_poi_category_style",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (applying.get() == true) return chain.proceed()
                    val target = chain.getThisObject() ?: return chain.proceed()
                    val result = chain.proceed()
                    val s = state(target)
                    synchronized(s) {
                        s.original = chain.getArg(0) as? String
                        s.applied = s.original
                    }
                    Diag.note("poi_categories", "native_style_observed")
                    schedule(target, s)
                    return result
                }
            }, String::class.java)
        H.hookSig(controller, "setStylizationParam", "tmap_poi_category_enable",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    if (applying.get() != true && chain.getArg(0) == "enableStylizationConfig") {
                        val target = chain.getThisObject() ?: return result
                        val s = state(target)
                        synchronized(s) { s.enabled = (chain.getArg(1) as? Number)?.toFloat() }
                        schedule(target, s)
                    }
                    return result
                }
            }, String::class.java, java.lang.Float.TYPE)
        // Scene intent arrives before the SDK setter. In particular a navigation
        // style must not inherit the previous home scene during a view transition.
        val sdk = H.cls(cl, "com.tencent.mapsdk2.api.TencentMap") ?: return
        val manager = H.cls(cl, "com.tencent.tencentmap.mapstyle.MapStyleManager")
        H.hookSig(manager, "executeStylization", "tmap_poi_category_scene",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val map = chain.getArg(0)
                    val target = H.call(map, "getStylizationController")
                    if (target != null) {
                        val mapStates = H.field(chain.getThisObject(), "styleStateMap") as? Map<*, *>
                        val scene = H.call(mapStates?.get(map), "getMapMode") as? Int
                        val s = state(target)
                        synchronized(s) {
                            s.scene = scene
                            s.sceneObserved = true
                            // Cancel pending home work before the native setter runs.
                            ++s.generation
                            org.navkit.core.HostPrefs.hostContext()?.let {
                                s.context = WeakReference(it.applicationContext ?: it)
                            }
                        }
                    }
                    val result = chain.proceed()
                    if (target != null) schedule(target, state(target))
                    return result
                }
            }, sdk, String::class.java, Integer.TYPE)
    }

    @JvmStatic fun bind(sdk: Any, home: Boolean, context: Context?) {
        val target = H.call(sdk, "getStylizationController") ?: return
        val s = state(target)
        val changed = synchronized(s) {
            val changed = s.home != home || (context != null && s.context.get() == null)
            s.home = home
            if (context != null) s.context = WeakReference(context.applicationContext ?: context)
            changed
        }
        if (changed) schedule(target, s)
    }

    @JvmStatic fun hiddenMask(): Int {
        if (!Cfg.visible(Spec.K_MAP_ANNOTATIONS, true)) return TmapPoiStyles.ALL
        var mask = 0
        for (i in TmapPoiStyles.KEYS.indices)
            if (!Cfg.visible(TmapPoiStyles.KEYS[i], true)) mask = mask or (1 shl i)
        return mask
    }

    private fun homeStyle(s: State): Boolean {
        // With no scene callback, the view must positively identify the home map.
        // A callback with an unreadable state is ambiguous and stays native.
        return if (s.sceneObserved) s.home != false && (s.scene == 0 || s.scene == 36)
            else s.home == true
    }

    private fun schedule(target: Any, s: State) {
        val original: String
        val context: Context
        val mask: Int
        val generation: Int
        synchronized(s) {
            generation = ++s.generation
            original = s.original?.takeIf { it.isNotEmpty() } ?: run {
                Diag.note("poi_categories", "waiting_native_style"); return
            }
            mask = if (homeStyle(s)) hiddenMask() else 0
            // Leaving home must not queue behind a potentially large style copy.
            // Restoring a path never requires an Android context or disk access.
            val available = s.context.get()
            if (mask == 0 || available == null) {
                if (s.applied != original) {
                    if (Looper.myLooper() == main.looper) applyPath(target, s, original, 0)
                    else main.post { synchronized(s) {
                        if (s.generation == generation) applyPath(target, s, original, 0)
                    } }
                }
                return
            }
            context = available
        }
        val weak = WeakReference(target)
        worker.execute {
            if (synchronized(s) { s.generation != generation }) return@execute
            val desired = try {
                prepare(context, original, mask) ?: run {
                    Diag.note("poi_categories", "unsupported_style_native_kept mask=$mask")
                    original
                }
            } catch (error: Exception) {
                Diag.note("poi_categories", "native_style_kept=${error.javaClass.simpleName}")
                original
            }
            main.post {
                val controller = weak.get() ?: return@post
                synchronized(s) {
                    if (s.generation != generation || s.original != original || s.applied == desired) return@post
                    applyPath(controller, s, desired, mask)
                }
            }
        }
    }

    /** Main thread, synchronized on the controller state. */
    private fun applyPath(controller: Any, s: State, desired: String, mask: Int) {
        val setter = H.method(controller.javaClass, "setStylizationAssetPath", String::class.java) ?: return
        val parameter = H.method(controller.javaClass, "setStylizationParam", String::class.java, java.lang.Float.TYPE)
        val previous = applying.get()
        applying.set(true)
        try {
            setter.invoke(controller, desired)
            s.applied = desired
            // Only repeat the host's observed value, including zero if it disabled stylization.
            s.enabled?.let { parameter?.invoke(controller, "enableStylizationConfig", it) }
            Diag.note("poi_categories", if (desired == s.original) "native_restored" else "native_applied mask=$mask")
            if (Cfg.debug()) Cfg.log("TMPoiCategories mask=$mask applied=${desired != s.original}")
        } catch (error: Exception) {
            Diag.note("poi_categories", "apply_failed=${error.javaClass.simpleName}")
        } finally {
            if (previous == null) applying.remove() else applying.set(previous)
        }
    }

    /** Runs on one worker. Source files and their resources are copied with bounds;
     * all style properties (including day/night, lighting and native disables) survive.
     */
    private fun prepare(context: Context, original: String, mask: Int): String? {
        val config = File(context.filesDir, "config/mapconfig_crc.bin")
        if (!config.isFile || config.length() !in 32..(8L * 1024 * 1024)) return null
        val bytes = config.readBytes()
        val digest = hash(bytes)
        val key = config.canonicalPath + ":" + digest
        if (key != catalogueKey) {
            catalogue = TmapPoiStyles.catalogue(bytes)
            catalogueHash = digest
            catalogueKey = key
            if (Cfg.debug()) Cfg.log("TMPoiCategories catalog_points=${catalogue.size}")
        }
        if (catalogue.isEmpty()) {
            Diag.note("poi_categories", "unsupported_catalog_native_kept")
            return null
        }
        val input = File(original).canonicalFile
        val source = if (input.isDirectory) input else input.parentFile ?: return null
        if (!source.isDirectory) return null
        val rootConfig = File(source, "stylization_config.json")
        if (!rootConfig.isFile || rootConfig.length() !in 2..(1024L * 1024)) return null
        val rootJson = TmapPoiStyles.parseStyle(rootConfig.readText())
        val layer = rootJson.optJSONObject("layers")?.optJSONObject("stylizd_mpcfg") ?: return null
        if (!layer.optBoolean("enable", false)) return null
        val relative = layer.optString("path")
        if (relative.isEmpty()) return null
        val style = File(source, relative).canonicalFile
        if (!style.path.startsWith(source.path + File.separator) || !style.isFile || style.length() !in 2..(2L * 1024 * 1024)) return null
        val filtered = TmapPoiStyles.filter(style.readText(), catalogue, mask) ?: return null
        val files = ArrayList<Pair<File, String>>()
        var total = 0L
        fun visit(dir: File, depth: Int) {
            require(depth <= 8)
            for (file in dir.listFiles() ?: throw IllegalArgumentException("unreadable_style")) {
                require(file.canonicalFile.path.startsWith(source.path + File.separator))
                if (file.isDirectory) visit(file, depth + 1)
                else {
                    require(file.isFile && files.size < 128)
                    total += file.length()
                    require(total <= 8L * 1024 * 1024)
                    files.add(file to file.relativeTo(source).path)
                }
            }
        }
        visit(source, 0)
        val stamp = source.path + "|" + mask + "|" + catalogueHash + "|" + filtered + "|" +
            files.sortedBy { it.second }.joinToString("|") { "${it.second}:${it.first.length()}:${it.first.lastModified()}" }
        val destination = File(context.cacheDir, "nk-poi-styles/" + hash(stamp.toByteArray(Charsets.UTF_8)))
        val marker = File(destination, ".ready")
        if (!marker.isFile) {
            require(destination.mkdirs() || destination.isDirectory)
            for ((file, relativeFile) in files) {
                val copy = File(destination, relativeFile)
                require(copy.parentFile?.mkdirs() == true || copy.parentFile?.isDirectory == true)
                if (file.canonicalFile == style) copy.writeText(filtered)
                else file.copyTo(copy, overwrite = true)
            }
            marker.writeText("1")
        }
        return if (input.isDirectory) destination.path + File.separator else File(destination, input.name).path
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    @JvmStatic fun refresh() {
        val snapshot = synchronized(states) { states.entries.map { it.key to it.value } }
        if (snapshot.isEmpty()) Diag.note("poi_categories", "waiting_native_controller")
        for ((target, s) in snapshot) schedule(target, s)
    }
}
