package org.navkit.core

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipFile
import org.json.JSONObject

/**
 * Embedded non-root dynamic payload hot-updater (staging, download, verification, rollback).
 *
 * <p>Zero vendor imports and zero {@code Floating*} imports so Root module pruning stays clean.
 * All file mutations are gated by an exclusive {@link java.nio.channels.FileLock} inside
 * {@code <filesDir>/nk_payload/.lock} and must only run on background threads in the main process.
 */
object PayloadUpdater {

    private const val TAG = "NKPayloadUpdater"
    private const val MAX_PAYLOAD_BYTES = 16L * 1024L * 1024L
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val LOCK_FILE = ".lock"
    private const val SLOTS_DIR = "slots"
    private const val STAGED_TMP = "staged.tmp"
    private const val DOWNLOAD_TMP = "download.tmp"
    private const val CR: Byte = 13
    private const val LF: Byte = 10

    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

    data class PayloadRelease @JvmOverloads constructor(
        @JvmField val versionCode: Int,
        @JvmField val versionName: String,
        @JvmField val minShellCode: Int,
        @JvmField val abiEpoch: Int,
        @JvmField val url: String,
        @JvmField val sha256: String,
        @JvmField val bytes: Long = 0L,
        @JvmField val notes: String = ""
    )

    data class StageResult @JvmOverloads constructor(
        @JvmField val ok: Boolean,
        @JvmField val needsRestart: Boolean,
        @JvmField val versionCode: Int,
        @JvmField val versionName: String,
        @JvmField val message: String
    )

    /**
     * Checks whether [release] can be applied as a hot payload over the current shell & active slot.
     */
    @JvmStatic
    @JvmOverloads
    fun isEligible(
        release: PayloadRelease?,
        shellCode: Int = PayloadHostBridge.shellVersionCode,
        activeCode: Int = PayloadHostBridge.activePayloadVersionCode,
        abiEpoch: Int = PayloadHostBridge.ABI_EPOCH
    ): Boolean {
        if (release == null) return false
        if (release.versionCode <= activeCode || release.versionCode <= shellCode) return false
        if (release.versionName.isBlank()) return false
        if (shellCode < release.minShellCode) return false
        if (release.abiEpoch != abiEpoch) return false
        if (release.url.isBlank() || !ServerFetch.allowed(release.url)) return false
        if (!SHA256_HEX.matches(release.sha256.trim())) return false
        if (release.bytes < 0L || release.bytes > MAX_PAYLOAD_BYTES) return false
        return true
    }

    /**
     * The picker grants access only to this stream. Never use a provider's display name or
     * reported size as version or trust data. Parse metadata only after signature validation.
     */
    @JvmStatic
    fun importLocal(rootDir: File, source: InputStream): StageResult {
        fun reject(reason: String) = StageResult(false, false, 0, "", reason)
        if (!rootDir.isDirectory && !rootDir.mkdirs()) return reject("无法创建更新目录")
        val file = File.createTempFile("import-", ".apk", rootDir)
        return try {
            val error = streamToFile(source, file, -1L, null)
            if (error != null) return reject(if (error == "empty") "文件为空" else "更新包不能超过 16 MB")
            val sha = PayloadSignatureVerifier.computeFileSha256(file)
            if (sha.isBlank() || !PayloadSignatureVerifier.verifyApk(file).ok) {
                return reject("签名校验失败，请选择官方模块热更新包")
            }
            val info = ZipFile(file).use { zip ->
                val entry = zip.getEntry("META-INF/xposed/payload.json")
                    ?: return reject("请选择带版本信息的模块热更新包")
                if (entry.size !in 1L..4096L) return reject("更新包版本信息异常")
                JSONObject(zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() })
            }
            val code = info.getInt("versionCode")
            val name = info.getString("versionName").trim()
            val minShell = info.getInt("minShellCode")
            val shell = PayloadHostBridge.shellVersionCode
            when {
                info.getString("package") != "org.navkit.geoassist" || minShell <= 0 ||
                    name.isBlank() || name.length > 64 -> reject("更新包格式不正确")
                minShell > shell || info.getInt("abiEpoch") != PayloadHostBridge.ABI_EPOCH ->
                    reject("内置版本不兼容，请先升级完整包")
                code <= maxOf(shell, PayloadHostBridge.activePayloadVersionCode) ->
                    reject("请选择比当前版本更新的热更新包")
                else -> stageLocalApk(rootDir, file, code, name, sha, minShell, shell)
            }
        } catch (e: Exception) {
            Log.w(TAG, "event=payload_import_failed error=" + e.javaClass.simpleName)
            reject("读取失败，请检查文件是否完整")
        } finally {
            file.delete()
        }
    }

    /**
     * Verifies, hardens (`0444`), atomically stages, and activates a local payload APK inside [rootDir].
     */
    @JvmStatic
    @JvmOverloads
    fun stageLocalApk(
        rootDir: File,
        sourceApk: File,
        expectedVersionCode: Int,
        expectedVersionName: String,
        expectedSha256: String = "",
        minShellCode: Int = 0,
        shellCode: Int = PayloadHostBridge.shellVersionCode,
        expectedCertSha256: String = PayloadSignatureVerifier.PINNED_CERT_SHA256
    ): StageResult {
        val cleanName = expectedVersionName.trim()
        if (cleanName.isEmpty() || expectedVersionCode <= 0) {
            return StageResult(false, false, 0, "", "invalid_version_metadata")
        }
        if (shellCode < minShellCode) {
            return StageResult(
                false, false, expectedVersionCode, cleanName,
                "shell_too_old(shell=$shellCode,min=$minShellCode)"
            )
        }
        if (expectedVersionCode <= shellCode) {
            return StageResult(
                false, false, expectedVersionCode, cleanName,
                "payload_not_newer_than_shell(payload=$expectedVersionCode,shell=$shellCode)"
            )
        }
        if (!sourceApk.isFile || !sourceApk.canRead()) {
            return StageResult(false, false, expectedVersionCode, cleanName, "source_apk_missing")
        }
        val sourceLen = sourceApk.length()
        if (sourceLen <= 0L || sourceLen > MAX_PAYLOAD_BYTES) {
            return StageResult(false, false, expectedVersionCode, cleanName, "source_size_invalid($sourceLen)")
        }

        val cleanExpectedSha = expectedSha256.trim().lowercase(Locale.US)
        if (cleanExpectedSha.isNotEmpty() && !SHA256_HEX.matches(cleanExpectedSha)) {
            return StageResult(false, false, expectedVersionCode, cleanName, "invalid_expected_sha256")
        }

        if (!rootDir.exists() && !rootDir.mkdirs()) {
            return StageResult(false, false, expectedVersionCode, cleanName, "root_dir_mkdir_failed")
        }

        return withLock(rootDir) {
            // Two windows may finish a download/import in either order.
            val existing = PayloadBootstrap.readActiveSlot(rootDir)
            if (existing != null && existing.versionCode >= expectedVersionCode &&
                existing.apkPath !in PayloadBootstrap.readBadPaths(rootDir) && File(existing.apkPath).isFile
            ) {
                return@withLock StageResult(false, false, expectedVersionCode, cleanName, "已有相同或更高版本待生效")
            }
            val tmpFile = File(rootDir, STAGED_TMP)
            try {
                // Make sure any previous read-only staged.tmp can be replaced cleanly.
                if (tmpFile.exists()) {
                    runCatching { tmpFile.setWritable(true, false) }
                    tmpFile.delete()
                }
                copyWithFsync(sourceApk, tmpFile)

                val actualSha = PayloadSignatureVerifier.computeFileSha256(tmpFile).lowercase(Locale.US)
                if (actualSha.length != 64) {
                    return@withLock StageResult(false, false, expectedVersionCode, cleanName, "sha256_failed")
                }
                if (cleanExpectedSha.isNotEmpty() && actualSha != cleanExpectedSha) {
                    return@withLock StageResult(
                        false, false, expectedVersionCode, cleanName,
                        "sha256_mismatch(got=${actualSha.take(12)})"
                    )
                }

                val sigResult = PayloadSignatureVerifier.verifyApk(tmpFile, expectedCertSha256)
                if (!sigResult.ok) {
                    return@withLock StageResult(
                        false, false, expectedVersionCode, cleanName,
                        "sig_verify_failed(${sigResult.reason})"
                    )
                }

                val dexResult = PayloadSignatureVerifier.verifyPayloadDexSanity(tmpFile)
                if (!dexResult.ok) {
                    return@withLock StageResult(
                        false, false, expectedVersionCode, cleanName,
                        "dex_sanity_failed(${dexResult.reason})"
                    )
                }

                if (!PayloadBootstrap.ensureReadOnly0444(tmpFile)) {
                    return@withLock StageResult(false, false, expectedVersionCode, cleanName, "chmod_0444_failed")
                }

                val slotsDir = File(rootDir, SLOTS_DIR)
                val slotFolder = File(slotsDir, "v${expectedVersionCode}_${actualSha.take(12)}")
                if (!slotFolder.exists() && !slotFolder.mkdirs()) {
                    return@withLock StageResult(false, false, expectedVersionCode, cleanName, "slot_mkdir_failed")
                }
                val finalApk = File(slotFolder, "payload.apk")
                if (finalApk.exists()) {
                    runCatching { finalApk.setWritable(true, false) }
                    finalApk.delete()
                }
                if (!tmpFile.renameTo(finalApk)) {
                    copyWithFsync(tmpFile, finalApk)
                    tmpFile.delete()
                }
                if (!PayloadBootstrap.ensureReadOnly0444(finalApk)) {
                    return@withLock StageResult(false, false, expectedVersionCode, cleanName, "final_chmod_0444_failed")
                }

                val keepPrev = existing != null &&
                    existing.apkPath.isNotBlank() &&
                    existing.apkPath != finalApk.absolutePath &&
                    File(existing.apkPath).isFile

                val nextSlot = PayloadBootstrap.ActiveSlot(
                    versionCode = expectedVersionCode,
                    versionName = cleanName,
                    apkPath = finalApk.absolutePath,
                    sha256 = actualSha,
                    minShellCode = minShellCode,
                    prevApkPath = if (keepPrev) existing!!.apkPath else "",
                    prevVersionCode = if (keepPrev) existing!!.versionCode else 0,
                    prevVersionName = if (keepPrev) existing!!.versionName else "",
                    prevSha256 = if (keepPrev) existing!!.sha256 else ""
                )

                // Re-installing a previously quarantined path explicitly un-blacklists it.
                PayloadBootstrap.removeBadPath(rootDir, finalApk.absolutePath)
                PayloadBootstrap.clearBootAttempt(rootDir)

                if (!PayloadBootstrap.writeActiveSlotAtomic(rootDir, nextSlot)) {
                    return@withLock StageResult(false, false, expectedVersionCode, cleanName, "write_active_failed")
                }

                pruneSlots(slotsDir, finalApk.absolutePath, nextSlot.prevApkPath)

                Log.i(
                    TAG,
                    "event=payload_staged version=$cleanName($expectedVersionCode) sha=${actualSha.take(12)} scheme=${sigResult.scheme}"
                )
                StageResult(
                    ok = true,
                    needsRestart = true,
                    versionCode = expectedVersionCode,
                    versionName = cleanName,
                    message = "热更新 v$cleanName 已就绪，请重启地图生效"
                )
            } catch (t: Throwable) {
                Log.w(TAG, "event=payload_stage_err err=${t.javaClass.simpleName}: ${t.message}")
                StageResult(false, false, expectedVersionCode, cleanName, "stage_exception(${t.javaClass.simpleName})")
            } finally {
                if (tmpFile.exists()) {
                    runCatching { tmpFile.setWritable(true, false) }
                    runCatching { tmpFile.delete() }
                }
            }
        }
    }

    /**
     * Downloads an eligible [PayloadRelease] using the allowlisted HTTP/HTTPS stack and stages it.
     */
    @JvmStatic
    @JvmOverloads
    fun downloadAndStage(
        context: Context,
        release: PayloadRelease,
        onProgress: ((Int) -> Unit)? = null
    ): StageResult {
        val url = release.url.trim()
        if (!ServerFetch.allowed(url)) {
            return StageResult(false, false, release.versionCode, release.versionName, "url_not_allowed")
        }
        if (!isEligible(release)) {
            return StageResult(false, false, release.versionCode, release.versionName, "release_not_eligible")
        }

        val rootDir = PayloadHostBridge.payloadRootDir(context)
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            return StageResult(false, false, release.versionCode, release.versionName, "root_dir_mkdir_failed")
        }

        val dlFile = File(rootDir, DOWNLOAD_TMP)
        try {
            if (dlFile.exists()) {
                runCatching { dlFile.setWritable(true, false) }
                dlFile.delete()
            }
            onProgress?.invoke(1)
            val err = downloadFile(url, dlFile, release.bytes, onProgress)
            if (err != null) {
                return StageResult(false, false, release.versionCode, release.versionName, "download_failed($err)")
            }
            onProgress?.invoke(95)
            val staged = stageLocalApk(
                rootDir = rootDir,
                sourceApk = dlFile,
                expectedVersionCode = release.versionCode,
                expectedVersionName = release.versionName,
                expectedSha256 = release.sha256,
                minShellCode = release.minShellCode,
                shellCode = PayloadHostBridge.shellVersionCode,
                expectedCertSha256 = PayloadSignatureVerifier.PINNED_CERT_SHA256
            )
            if (staged.ok) onProgress?.invoke(100)
            return staged
        } finally {
            if (dlFile.exists()) {
                runCatching { dlFile.setWritable(true, false) }
                runCatching { dlFile.delete() }
            }
        }
    }

    /** Clears active hot-update slot and boot counters, returning to bundled factory shell code on next start. */
    @JvmStatic
    fun rollbackToFactory(rootDir: File): Boolean {
        if (!rootDir.exists()) return true
        return withLock(rootDir) {
            PayloadBootstrap.clearBootAttempt(rootDir)
            val cleared = PayloadBootstrap.clearActiveSlot(rootDir)
            Log.i(TAG, "event=payload_rollback_factory cleared=$cleared")
            cleared
        }
    }

    /**
     * Promotes the previous verified slot (`prev*`) back to active; if none exists or verification fails,
     * falls back cleanly to bundled factory code.
     */
    @JvmStatic
    @JvmOverloads
    fun rollbackToPrevious(
        rootDir: File,
        expectedCertSha256: String = PayloadSignatureVerifier.PINNED_CERT_SHA256
    ): Boolean {
        if (!rootDir.exists()) return true
        return withLock(rootDir) {
            val current = PayloadBootstrap.readActiveSlot(rootDir)
            PayloadBootstrap.clearBootAttempt(rootDir)
            if (current == null || current.prevApkPath.isBlank() || current.prevVersionCode <= 0) {
                return@withLock PayloadBootstrap.clearActiveSlot(rootDir)
            }
            val prevFile = File(current.prevApkPath)
            if (!prevFile.isFile || !prevFile.canRead()) {
                return@withLock PayloadBootstrap.clearActiveSlot(rootDir)
            }
            val actualSha = PayloadSignatureVerifier.computeFileSha256(prevFile).lowercase(Locale.US)
            val shaOk = current.prevSha256.isBlank() || actualSha == current.prevSha256.lowercase(Locale.US)
            val sigOk = shaOk && PayloadSignatureVerifier.verifyApk(prevFile, expectedCertSha256).ok
            val dexOk = sigOk && PayloadSignatureVerifier.verifyPayloadDexSanity(prevFile).ok
            if (!dexOk) {
                return@withLock PayloadBootstrap.clearActiveSlot(rootDir)
            }
            PayloadBootstrap.ensureReadOnly0444(prevFile)
            val promoted = PayloadBootstrap.ActiveSlot(
                versionCode = current.prevVersionCode,
                versionName = current.prevVersionName.ifBlank { current.prevVersionCode.toString() },
                apkPath = prevFile.absolutePath,
                sha256 = actualSha,
                minShellCode = 0,
                prevApkPath = "",
                prevVersionCode = 0,
                prevVersionName = "",
                prevSha256 = ""
            )
            val ok = PayloadBootstrap.writeActiveSlotAtomic(rootDir, promoted)
            Log.i(TAG, "event=payload_rollback_previous ok=$ok target=${promoted.versionName}")
            ok
        }
    }

    /** Human-readable diagnostic summary of active/staged payload state for logs and UI. */
    @JvmStatic
    fun statusSummary(rootDir: File): String {
        val active = PayloadBootstrap.readActiveSlot(rootDir)
        val badCount = PayloadBootstrap.readBadPaths(rootDir).size
        return buildString {
            append("source=").append(PayloadHostBridge.activeSource)
            append(" shell=v").append(PayloadHostBridge.shellVersionName)
                .append("(").append(PayloadHostBridge.shellVersionCode).append(")")
            append(" active=v").append(PayloadHostBridge.activePayloadVersionName)
                .append("(").append(PayloadHostBridge.activePayloadVersionCode).append(")")
            if (active != null) {
                append(" staged=v").append(active.versionName)
                    .append("(").append(active.versionCode).append(")")
                if (active.prevVersionCode > 0) {
                    append(" prev=v").append(active.prevVersionName)
                }
            } else {
                append(" staged=none")
            }
            if (badCount > 0) append(" bad=").append(badCount)
            if (PayloadHostBridge.lastFallbackReason.isNotBlank()) {
                append(" fallback=").append(PayloadHostBridge.lastFallbackReason)
            }
        }
    }

    // ── Internal File Lock, Pruning, Download & Atomic Copy Helpers ──────────

    private fun <T> withLock(rootDir: File, block: () -> T): T {
        if (!rootDir.exists()) rootDir.mkdirs()
        val lockFile = File(rootDir, LOCK_FILE)
        var raf: RandomAccessFile? = null
        var lock: java.nio.channels.FileLock? = null
        return try {
            raf = RandomAccessFile(lockFile, "rw")
            lock = raf.channel.lock()
            block()
        } finally {
            runCatching { lock?.release() }
            runCatching { raf?.close() }
        }
    }

    private fun copyWithFsync(src: File, dst: File) {
        FileInputStream(src).use { fis ->
            FileOutputStream(dst).use { fos ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                }
                fos.flush()
                runCatching { fos.fd.sync() }
            }
        }
    }

    private fun pruneSlots(slotsDir: File, keepActiveApk: String, keepPrevApk: String) {
        runCatching {
            val activeDir = File(keepActiveApk).parentFile?.canonicalPath
            val prevDir = keepPrevApk.takeIf { it.isNotBlank() }?.let { File(it).parentFile?.canonicalPath }
            val children = slotsDir.listFiles() ?: return
            for (child in children) {
                val canon = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                if (canon == activeDir || canon == prevDir) continue
                deleteRecursive(child)
            }
        }
    }

    private fun deleteRecursive(target: File) {
        if (target.isDirectory) {
            target.listFiles()?.forEach { deleteRecursive(it) }
        }
        runCatching { target.setWritable(true, false) }
        runCatching { target.delete() }
    }

    /**
     * Streams payload binary over allowlisted HTTP (raw Socket to bypass host cleartext policy)
     * or HTTPS ([HttpURLConnection] with strict TLS & no redirects), enforcing [MAX_PAYLOAD_BYTES].
     */
    private fun downloadFile(
        url: String,
        dst: File,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)?
    ): String? {
        return try {
            if (url.startsWith("http://")) {
                plainDownload(url, dst, expectedBytes, onProgress)
            } else {
                tlsDownload(url, dst, expectedBytes, onProgress)
            }
        } catch (t: Throwable) {
            t.javaClass.simpleName
        }
    }

    private fun tlsDownload(
        url: String,
        dst: File,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)?
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "Mapadkiller/${Version.NAME}")
            conn.setRequestProperty("Accept", "application/vnd.android.package-archive,application/octet-stream,*/*")
            val code = conn.responseCode
            if (code !in 200..299) return "http$code"
            val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: expectedBytes
            if (contentLen > MAX_PAYLOAD_BYTES) return "too_large($contentLen)"
            streamToFile(conn.inputStream, dst, contentLen, onProgress)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun plainDownload(
        url: String,
        dst: File,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)?
    ): String? {
        val u = URL(url)
        val host = u.host
        val port = if (u.port > 0) u.port else 80
        val path = u.file.takeIf { !it.isNullOrEmpty() } ?: "/"
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            val req = StringBuilder(256)
                .append("GET ").append(path).append(" HTTP/1.1\r\n")
                .append("Host: ").append(host)
            if (port != 80) req.append(':').append(port)
            req.append("\r\n")
                .append("User-Agent: Mapadkiller/").append(Version.NAME).append("\r\n")
                .append("Accept: application/vnd.android.package-archive,application/octet-stream,*/*\r\n")
                .append("Connection: close\r\n\r\n")
            val os = socket.getOutputStream()
            os.write(req.toString().toByteArray(StandardCharsets.UTF_8))
            os.flush()

            val bis = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val statusLine = readHeaderLine(bis) ?: return "badhead"
            val parts = statusLine.split(' ')
            val code = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return "badstatus"
            var chunked = false
            var contentLen = -1L
            while (true) {
                val line = readHeaderLine(bis) ?: return "badhead"
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                if (name == "transfer-encoding" && value.lowercase(Locale.US).contains("chunked")) {
                    chunked = true
                } else if (name == "content-length") {
                    contentLen = value.toLongOrNull() ?: -1L
                }
            }
            if (code !in 200..299) return "http$code"
            if (contentLen > MAX_PAYLOAD_BYTES) return "too_large($contentLen)"
            val totalExpected = contentLen.takeIf { it > 0L } ?: expectedBytes
            if (chunked) {
                streamChunkedToFile(bis, dst, totalExpected, onProgress)
            } else {
                streamToFile(bis, dst, totalExpected, onProgress, exactLimit = contentLen)
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readHeaderLine(input: InputStream): String? {
        val sb = StringBuilder(96)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == LF.toInt() && prev == CR.toInt()) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            if (sb.length > 4096) return null
            sb.append(b.toChar())
            prev = b
        }
    }

    private fun streamToFile(
        input: InputStream,
        dst: File,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)?,
        exactLimit: Long = -1L
    ): String? {
        var total = 0L
        var lastPct = 1
        FileOutputStream(dst).use { fos ->
            BufferedOutputStream(fos, 16 * 1024).use { bos ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val toRead = if (exactLimit >= 0L) {
                        minOf(buf.size.toLong(), exactLimit - total).toInt()
                    } else {
                        buf.size
                    }
                    if (toRead <= 0) break
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_PAYLOAD_BYTES) return "too_large($total)"
                    bos.write(buf, 0, n)
                    if (onProgress != null && expectedBytes > 0L) {
                        val pct = ((total * 90L) / expectedBytes).toInt().coerceIn(1, 90)
                        if (pct >= lastPct + 5) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
                bos.flush()
            }
            runCatching { fos.fd.sync() }
        }
        if (total <= 0L) return "empty"
        if (exactLimit >= 0L && total != exactLimit) return "truncated($total/$exactLimit)"
        return null
    }

    private fun streamChunkedToFile(
        input: InputStream,
        dst: File,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)?
    ): String? {
        var total = 0L
        var lastPct = 1
        FileOutputStream(dst).use { fos ->
            BufferedOutputStream(fos, 16 * 1024).use { bos ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val sizeLine = readHeaderLine(input)?.substringBefore(';')?.trim() ?: return "badchunk"
                    val chunkSize = sizeLine.toIntOrNull(16) ?: return "badchunk"
                    if (chunkSize == 0) break
                    if (chunkSize < 0) return "badchunk"
                    var remaining = chunkSize
                    while (remaining > 0) {
                        val n = input.read(buf, 0, minOf(buf.size, remaining))
                        if (n <= 0) return "truncated_chunk"
                        total += n
                        if (total > MAX_PAYLOAD_BYTES) return "too_large($total)"
                        bos.write(buf, 0, n)
                        remaining -= n
                    }
                    // Consume trailing CRLF after chunk payload
                    readHeaderLine(input)
                    if (onProgress != null && expectedBytes > 0L) {
                        val pct = ((total * 90L) / expectedBytes).toInt().coerceIn(1, 90)
                        if (pct >= lastPct + 5) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
                bos.flush()
            }
            runCatching { fos.fd.sync() }
        }
        return if (total <= 0L) "empty" else null
    }
}
