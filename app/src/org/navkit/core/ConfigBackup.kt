package org.navkit.core

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.LinkedHashMap
import java.util.LinkedHashSet

/** Versioned user settings only. Preference groups keep identically named keys separate. */
class ConfigBackup private constructor() {

    interface Store {
        fun read(group: String): Map<String, *>

        /** A null value removes the key, preserving an unset/default preference. */
        fun write(group: String, values: Map<String, Any?>): Boolean
    }

    companion object {

        const val AMAP = "nk_amap_prefs"
        const val BAIDU = "nk_bgeo_prefs"
        const val TMAP = "nk_tgeo_prefs"
        const val UI = "nk_ui_prefs"
        const val LEARNED = "sdk_learned"

        @JvmField
        val INT_KEYS: Set<String> = LinkedHashSet(listOf(
            "amap_fps_target",
            "navi_info_percent",
            "cruise_min_kmh",
            "cruise_drive_sec",
            LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM,
            LiveActivityConfig.KEY_ISLAND_STYLE
        ))

        /**
         * Slider metrics stored through [FloatingConfig] (an int channel today). Legacy
         * installs can still hold the same key as a Float/Long in SharedPreferences, which
         * used to make export abort with 「配置类型错误：float_ball_size」. Treat all
         * numeric preference groups as numeric and normalise to Int on the way in / out.
         */
        @JvmField
        val FLOAT_KEYS: Set<String> = LinkedHashSet(listOf(
            FloatingConfig.K_FLOAT_BALL_SIZE,
            FloatingConfig.K_FLOAT_BALL_ALPHA,
            FloatingConfig.K_FLOAT_PANEL_WIDTH,
            FloatingConfig.K_FLOAT_PANEL_ALPHA
        ))

        @JvmStatic
        fun isNumericKey(key: String): Boolean = INT_KEYS.contains(key) || FLOAT_KEYS.contains(key)

        private fun coerceInt(value: Any?): Int? = when (value) {
            is Int -> value
            is Long -> if (value >= Int.MIN_VALUE && value <= Int.MAX_VALUE) value.toInt() else null
            is Short -> value.toInt()
            is Byte -> value.toInt()
            is Float -> if (value.isFinite() && value % 1f == 0f &&
                    value >= Int.MIN_VALUE.toFloat() && value <= Int.MAX_VALUE.toFloat()) value.toInt() else null
            is Double -> if (value.isFinite() && value % 1.0 == 0.0 &&
                    value >= Int.MIN_VALUE.toDouble() && value <= Int.MAX_VALUE.toDouble()) value.toInt() else null
            is String -> value.trim().toIntOrNull()
            else -> null
        }

        @JvmStatic
        fun encode(store: Store, schema: Map<String, Set<String>>, app: String?): JSONObject {
            val groups = JSONObject()
            for (group in schema.entries) {
                val stored = store.read(group.key)
                val values = JSONObject()
                for (key in group.value) {
                    val raw = stored[key]
                    val value = if (group.key == AMAP && key == FeedCardConfig.KEY && (raw == null || raw is Boolean))
                        FeedCardConfig.enabled(stored) else raw
                    if (value is Set<*> && LEARNED == key) values.put(key, JSONArray(value))
                    else if (value is String && key == ToolOrderCodec.KEY) values.put(key, ToolOrderCodec.encode(ToolOrderCodec.decode(value)))
                    else if (value == null || value is Boolean) values.put(key, if (value == null) JSONObject.NULL else value)
                    else if (isNumericKey(key)) {
                        val number = coerceInt(value)
                            ?: throw IllegalArgumentException("配置类型错误：" + key)
                        values.put(key, number)
                    }
                    else throw IllegalArgumentException("配置类型错误：" + key)
                }
                if (group.key == BAIDU || group.key == TMAP) {
                    for (entry in stored.entries) {
                        val k = entry.key
                        val v = entry.value
                        if (k.startsWith("tool_") && v is Boolean && !values.has(k)) {
                            values.put(k, v)
                        }
                    }
                }
                groups.put(group.key, values)
            }
            return JSONObject().put("_app", app).put("_ver", 2).put("groups", groups)
        }

        @JvmStatic
        fun decode(backup: JSONObject, schema: Map<String, Set<String>>): MutableMap<String, MutableMap<String, Any?>> {
            val result: MutableMap<String, MutableMap<String, Any?>> = LinkedHashMap()
            if (backup.has("groups")) {
                if (backup.optInt("_ver", 0) != 2) throw IllegalArgumentException("不支持的配置版本")
                val groups = backup.getJSONObject("groups")
                for (group in schema.entries) {
                    if (!groups.has(group.key)) continue
                    val values = decodeGroup(groups.getJSONObject(group.key), group.value, group.key)
                    if (group.key == AMAP && group.value.contains(FeedCardConfig.KEY)) FeedCardConfig.migrateImport(values)
                    if (values.isNotEmpty()) result[group.key] = values
                }
            } else {
                // Legacy flat exports contain AMap settings only; never change Baidu on import.
                val values = decodeGroup(backup, schema[AMAP], AMAP)
                if (schema[AMAP]?.contains(FeedCardConfig.KEY) == true) FeedCardConfig.migrateImport(values)
                if (values.isNotEmpty()) result[AMAP] = values
            }
            if (result.isEmpty()) throw IllegalArgumentException("没有可识别的配置项")
            return result
        }

        private fun decodeGroup(obj: JSONObject, allowed: Set<String>?, groupKey: String? = null): MutableMap<String, Any?> {
            val result: MutableMap<String, Any?> = LinkedHashMap()
            if (allowed == null) return result
            for (key in allowed) {
                if (!obj.has(key)) continue
                var value: Any? = obj.get(key)
                if (value === JSONObject.NULL) value = null
                else if (value is JSONArray && LEARNED == key) {
                    val list = value
                    val roots: MutableSet<String> = LinkedHashSet()
                    for (i in 0 until list.length()) {
                        val item = list.get(i)
                        if (item !is String) throw IllegalArgumentException("SDK 清单类型错误")
                        roots.add(item)
                    }
                    value = roots
                } else if (value is String && key == ToolOrderCodec.KEY) {
                    value = ToolOrderCodec.encode(ToolOrderCodec.decode(value))
                } else if (isNumericKey(key)) {
                    val number = coerceInt(value)
                        ?: throw IllegalArgumentException("数值类型错误：" + key)
                    value = number
                } else if (value !is Boolean) throw IllegalArgumentException("开关类型错误：" + key)
                result[key] = value
            }
            // A legacy backup has no child keys. Remove only stale local overrides
            // belonging to a restored parent. Explicit new choices take precedence.
            if (groupKey == TMAP) {
                for ((parent, children) in mapOf(
                    "transport" to listOf("metro", "bus", "parking", "fuel", "charging", "auto"),
                    "leisure" to listOf("entertainment", "sports"),
                    "services" to listOf("office", "restroom")
                )) {
                    if (!result.containsKey("ui_poi_$parent")) continue
                    for (suffix in children) {
                        val child = "ui_poi_$suffix"
                        if (child in allowed && !obj.has(child)) result[child] = null
                    }
                }
            }
            if (groupKey == BAIDU || groupKey == TMAP) {
                val it = obj.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    if (result.containsKey(key) || !key.startsWith("tool_") || key.length < 6 || key.length > 48) continue
                    val raw = obj.get(key)
                    val parsed: Any? = when {
                        raw === JSONObject.NULL -> null
                        raw is Boolean -> raw
                        else -> throw IllegalArgumentException("开关类型错误：" + key)
                    }
                    result[key] = parsed
                }
            }
            return result
        }

        @JvmStatic
        fun apply(store: Store, groups: Map<String, Map<String, Any?>>): Int {
            val before: MutableMap<String, MutableMap<String, Any?>> = LinkedHashMap()
            for (group in groups.entries) {
                val current = store.read(group.key)
                val values: MutableMap<String, Any?> = LinkedHashMap()
                for (key in group.value.keys) values[key] = current[key]
                before[group.key] = values
            }
            val attempted: MutableList<String> = ArrayList<String>()
            var count = 0
            try {
                for (group in groups.entries) {
                    attempted.add(group.key)
                    if (!store.write(group.key, group.value)) throw IllegalStateException("配置写入失败")
                    count += group.value.size
                }
                return count
            } catch (failure: RuntimeException) {
                var restored = true
                for (i in attempted.size - 1 downTo 0) {
                    val group = attempted[i]
                    try {
                        val snapshot = before[group]
                        restored = restored and (snapshot != null && store.write(group, snapshot))
                    } catch (ignored: RuntimeException) {
                        restored = false
                    }
                }
                throw IllegalStateException(
                    if (restored) "恢复失败，已保留原配置" else "恢复失败，部分配置回退失败，请重新导入", failure
                )
            }
        }

        // ══════════════════════════════════════════════════════════════════════════
        // 文件导入 / 导出（SAF：ACTION_CREATE_DOCUMENT / ACTION_OPEN_DOCUMENT）
        // ══════════════════════════════════════════════════════════════════════════
        //
        // 为什么用 SAF 而不是直接写路径：免 root 内置版没有存储权限，也不该申请；
        // SAF 让用户自己选位置，系统把流交给我们 —— 零权限、零路径猜测。
        //
        // 旧格式兼容：encode() 产出的就是 {"_app":..,"_ver":2,"groups":{..}}，
        // 所以**历史上复制粘贴出去的文本本身就是合法 JSON**，可以直接当文件导入。
        // 另外额外接受 {"app":..,"version":..,"values":{..}} 这种扁平形态（见 decodeAny）。

        /** requestCode：导出 / 导入。 */
        const val REQ_EXPORT = 0x4A01
        const val REQ_IMPORT = 0x4A02

        /** 超过这个大小直接拒绝（防误选大文件）。 */
        const val MAX_BYTES: Long = 256L * 1024L

        /** 由设置页在启动时绑定一次（Store/schema/app 都在那边）。 */
        @Volatile
        private var boundStore: Store? = null

        @Volatile
        private var boundSchema: Map<String, Set<String>>? = null

        @Volatile
        private var boundApp = "Mapadkiller"

        /** 导入预览（解析成功但尚未写入）。 */
        @Volatile
        private var pending: MutableMap<String, MutableMap<String, Any?>>? = null

        @Volatile
        private var pendingUnknown = ""

        @Volatile
        private var lastError: String? = null

        @JvmStatic
        fun bind(store: Store?, schema: Map<String, Set<String>>?, app: String?) {
            boundStore = store
            boundSchema = schema
            if (!app.isNullOrEmpty()) boundApp = app
        }

        /** 导出：弹系统「保存到…」对话框。 */
        @JvmStatic
        fun startExport(a: Activity, reqCode: Int) {
            try {
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                    .format(java.util.Date())
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
                i.addCategory(Intent.CATEGORY_OPENABLE)
                i.type = "application/json"
                i.putExtra(Intent.EXTRA_TITLE, "Mapadkiller-" + stamp + ".json")
                a.startActivityForResult(i, reqCode)
            } catch (t: Throwable) {
                lastError = "无法打开保存对话框：" + t.javaClass.simpleName
            }
        }

        /** 导入：弹系统「选择文件」对话框。 */
        @JvmStatic
        fun startImport(a: Activity, reqCode: Int) {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                i.addCategory(Intent.CATEGORY_OPENABLE)
                // 有些文件管理器给 .json 的 MIME 是 application/octet-stream，
                // 用 */* + 内容校验更稳。
                i.type = "*/*"
                a.startActivityForResult(i, reqCode)
            } catch (t: Throwable) {
                lastError = "无法打开选择文件对话框：" + t.javaClass.simpleName
            }
        }

        /** 取走上一次 start* 的失败原因（没有就返回 null）。 */
        @JvmStatic
        fun takeError(): String? {
            val e = lastError
            lastError = null
            return e
        }

        /** 处理导出结果。返回**给用户看的文案**。 */
        @JvmStatic
        fun handleExportResult(a: Activity, reqCode: Int, resultCode: Int, data: Intent?): String {
            try {
                val uri = if (resultCode != Activity.RESULT_OK || data == null) null else data.data
                if (uri == null) {
                    return "已取消导出"
                }
                val store = boundStore
                val schema = boundSchema
                if (store == null || schema == null) return "导出失败：设置页未初始化"
                val out = encode(store, schema, boundApp).toString(2).toByteArray(Charsets.UTF_8)
                val os = (try { a.contentResolver.openOutputStream(uri, "wt") } catch (_: Throwable) { null })
                    ?: a.contentResolver.openOutputStream(uri)
                    ?: return "导出失败：无法写入所选位置"
                try {
                    os.write(out)
                    os.flush()
                } finally {
                    try {
                        os.close()
                    } catch (ignored: Throwable) {
                    }
                }
                val rawName = try {
                    uri.lastPathSegment
                } catch (ignored: Throwable) {
                    null
                }
                var total = 0
                for (group in schema.entries) total += group.value.size
                return "已导出 " + (if (rawName.isNullOrEmpty()) "配置文件" else rawName) +
                        "（" + total + " 项，" + out.size + " 字节）"
            } catch (t: Throwable) {
                return "导出失败：" + reason(t)
            }
        }

        /**
         * 处理导入结果：**只解析 + 预览，不写入**。
         * 用户确认后调用 [confirmImport] 才真正写。
         */
        @JvmStatic
        fun handleImportResult(a: Activity, reqCode: Int, resultCode: Int, data: Intent?): String {
            pending = null
            pendingUnknown = ""
            try {
                val uri = if (resultCode != Activity.RESULT_OK || data == null) null else data.data
                if (uri == null) {
                    return "已取消导入"
                }
                val raw = readAll(a, uri)
                    ?: return "导入失败：无法读取文件（或超过 " + (MAX_BYTES / 1024) + " KB）"
                val schema = boundSchema ?: return "导入失败：设置页未初始化"
                val text = String(raw, Charsets.UTF_8)
                val groups = parseImportText(text, schema)
                pending = groups

                var known = 0
                var unknown = 0
                val uk = StringBuilder()
                for (g in groups.entries) {
                    val allowed = schema[g.key]
                    for (k in g.value.keys) {
                        if (allowed != null && allowed.contains(k)) {
                            known++
                        } else {
                            unknown++
                            if (uk.length < 200) uk.append(if (uk.length == 0) "" else ", ").append(k)
                        }
                    }
                }
                pendingUnknown = if (unknown == 0) "" else "；忽略未知键 " + unknown + " 项（" + uk + "）"
                return "解析成功：可导入 " + known + " 项" + pendingUnknown + "。确认后会覆盖同名配置。"
            } catch (t: Throwable) {
                pending = null
                return "导入失败：" + reason(t)
            }
        }

        /** 有没有待确认的导入。 */
        @JvmStatic
        fun hasPendingImport(): Boolean = pending != null

        /** 待确认导入的分组明细，例如「高德 42 项 · 百度 18 项」。 */
        @JvmStatic
        fun pendingSummary(): String {
            val p = pending ?: return ""
            val sb = StringBuilder()
            for (group in p.entries) {
                if (sb.length > 0) sb.append(" · ")
                sb.append(label(group.key)).append(' ').append(group.value.size).append(" 项")
            }
            return sb.toString()
        }

        private fun label(group: String): String {
            if (AMAP == group) return "高德"
            if (BAIDU == group) return "百度"
            if (TMAP == group) return "腾讯"
            if (UI == group) return "界面"
            return group
        }

        @JvmStatic
        fun parseImportText(rawText: String, schema: Map<String, Set<String>>): MutableMap<String, MutableMap<String, Any?>> {
            var clean = rawText.trim().removePrefix("\uFEFF").trim()
            if (clean.isEmpty()) throw IllegalArgumentException("配置内容为空")
            if (!clean.startsWith("{")) {
                val start = clean.indexOf('{')
                val end = clean.lastIndexOf('}')
                if (start >= 0 && end > start) {
                    clean = clean.substring(start, end + 1)
                }
            }
            if (!clean.startsWith("{")) throw IllegalArgumentException("未找到 JSON 对象（需以 { 开头）")
            val root = try {
                JSONObject(clean)
            } catch (t: Throwable) {
                throw IllegalArgumentException("JSON 格式错误：" + reason(t))
            }
            val parsed = decodeAny(root, schema)
            if (parsed == null || parsed.isEmpty()) {
                throw IllegalArgumentException("没有可识别的配置项")
            }
            return parsed
        }

        @JvmStatic
        fun copyToClipboard(ctx: Context, store: Store, schema: Map<String, Set<String>>, app: String?): Int {
            val encoded = encode(store, schema, app)
            val json = encoded.toString(2)
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: throw IllegalStateException("系统剪贴板不可用")
            cm.setPrimaryClip(ClipData.newPlainText("Mapadkiller配置", json))
            var count = 0
            val groups = encoded.optJSONObject("groups")
            if (groups != null) {
                val it = groups.keys()
                while (it.hasNext()) {
                    val obj = groups.optJSONObject(it.next())
                    if (obj != null) count += obj.length()
                }
            }
            return count
        }

        @JvmStatic
        @JvmOverloads
        fun exportToDownloads(ctx: Context, store: Store, schema: Map<String, Set<String>>, app: String?, suffix: String = ""): String {
            val bytes = encode(store, schema, app).toString(2).toByteArray(Charsets.UTF_8)
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
            val tag = if (suffix.isEmpty()) "" else suffix + "-"
            val fileName = "Mapadkiller-" + tag + stamp + ".json"

            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Mapadkiller")
                    }
                    val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        val os = ctx.contentResolver.openOutputStream(uri, "wt") ?: ctx.contentResolver.openOutputStream(uri)
                        if (os != null) {
                            os.use { it.write(bytes); it.flush() }
                            return "Download/Mapadkiller/" + fileName
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            try {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Mapadkiller")
                if (dir.exists() || dir.mkdirs()) {
                    val target = File(dir, fileName)
                    FileOutputStream(target).use { it.write(bytes); it.flush() }
                    return target.absolutePath
                }
            } catch (_: Throwable) {
            }

            val fallbackDir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "backups")
            if (!fallbackDir.exists()) fallbackDir.mkdirs()
            val fallbackFile = File(fallbackDir, fileName)
            FileOutputStream(fallbackFile).use { it.write(bytes); it.flush() }
            return fallbackFile.absolutePath
        }

        @JvmStatic
        fun listDownloadBackups(ctx: Context): List<Pair<Uri, String>> {
            val out = ArrayList<Pair<Uri, String>>()
            val seenNames = LinkedHashSet<String>()
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    val proj = arrayOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DISPLAY_NAME
                    )
                    ctx.contentResolver.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        proj,
                        "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                        arrayOf("Mapadkiller%.json"),
                        "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                    )?.use { cur ->
                        val idIdx = cur.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                        val nameIdx = cur.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                        while (cur.moveToNext() && out.size < 15) {
                            val id = cur.getLong(idIdx)
                            val name = cur.getString(nameIdx) ?: continue
                            if (seenNames.add(name)) {
                                out.add(Pair(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), name))
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            val dirs = listOf(
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Mapadkiller"),
                File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "backups")
            )
            for (dir in dirs) {
                val files = dir.listFiles() ?: continue
                files.filter { it.isFile && it.name.endsWith(".json", ignoreCase = true) }
                    .sortedByDescending { it.lastModified() }
                    .forEach { f ->
                        if (out.size < 15 && seenNames.add(f.name)) {
                            out.add(Pair(Uri.fromFile(f), f.name))
                        }
                    }
            }
            return out
        }

        @JvmStatic
        fun readTextFromUri(ctx: Context, uri: Uri): String {
            val bytes = readAll(ctx, uri)
                ?: throw IllegalArgumentException("无法读取备份文件（或文件超过 " + (MAX_BYTES / 1024) + " KB）")
            return String(bytes, Charsets.UTF_8)
        }

        /** 用户确认后真正写入；返回文案。 */
        @JvmStatic
        fun confirmImport(): String {
            val p = pending ?: return "没有待导入的配置"
            val store = boundStore ?: return "导入失败：设置页未初始化"
            try {
                val detail = pendingSummary()
                val n = apply(store, p)
                val extra = pendingUnknown
                pending = null
                pendingUnknown = ""
                return "已导入 " + n + " 项" + (if (detail.isEmpty()) "" else "（" + detail + "）") + extra
            } catch (t: Throwable) {
                pending = null
                return "导入失败：" + reason(t)
            }
        }

        // ── 内部工具 ────────────────────────────────────────────────────────────

        private fun readAll(a: Context, uri: Uri): ByteArray? {
            try {
                val input = (if ("file" == uri.scheme && uri.path != null) {
                    java.io.FileInputStream(File(uri.path!!))
                } else {
                    a.contentResolver.openInputStream(uri)
                }) ?: return null
                try {
                    val bos = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var n = input.read(buf)
                    var total = 0L
                    while (n > 0) {
                        total += n
                        if (total > MAX_BYTES) return null   // 超限直接放弃
                        bos.write(buf, 0, n)
                        n = input.read(buf)
                    }
                    return bos.toByteArray()
                } finally {
                    try {
                        input.close()
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (t: Throwable) {
                return null
            }
        }

        /**
         * 接受两种形态：
         * <ol>
         *   <li>本模块的 {"_app":..,"_ver":2,"groups":{..}}（encode 产出，也是旧版复制粘贴的文本）；</li>
         *   <li>扁平形态 {"app":..,"version":..,"values":{..}} 或旧版 v1 扁平 JSON —— 归到 [AMAP] 组。</li>
         * </ol>
         */
        private fun decodeAny(
            root: JSONObject,
            schema: Map<String, Set<String>>
        ): MutableMap<String, MutableMap<String, Any?>>? {
            if (root.has("groups")) return decode(root, schema)
            if (root.has("values")) {
                val groups = JSONObject()
                groups.put(AMAP, root.getJSONObject("values"))
                return decode(JSONObject().put("_app", boundApp).put("_ver", 2).put("groups", groups), schema)
            }
            return decode(root, schema)
        }

        private fun reason(t: Throwable?): String {
            if (t == null) return "未知错误"
            val m = t.message
            return if (m.isNullOrEmpty()) t.javaClass.simpleName else m
        }
    }
}
