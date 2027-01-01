package org.navkit.core

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Pure-JDK APK Signature Scheme v2/v3 verifier and DEX sanity checker for Non-Root hot payloads.
 *
 * <p>Runs offline with zero Android {@code Context} so cold-start {@code onModuleLoaded} can
 * cryptographically verify a staged payload APK before opening a ClassLoader on it:
 * <ol>
 *   <li>Locates ZIP EOCD + APK Signing Block ({@code "APK Sig Block 42"});</li>
 *   <li>Parses v3 ({@code 0xf05368c0} / {@code 0x7109871b}) or v2 ({@code 0x7109871a}) signer;</li>
 *   <li>Pins signer X.509 certificate SHA-256 against [PINNED_CERT_SHA256] and verifies
 *       certificate public key equality + RSA/ECDSA/DSA signature over {@code signedData};</li>
 *   <li>Computes and checks full-file 1 MiB chunked SHA-256 / SHA-512 Merkle content digest across
 *       ZIP Sections 1, 3, and patched Section 4 (EOCD).</li>
 * </ol>
 */
object PayloadSignatureVerifier {

    const val PINNED_CERT_SHA256 =
        "d22c658646a73aa151b19577b2e6e7ae8b981bb0ddca77ddc719648fe50dd51f"

    private const val APK_SIG_BLOCK_V2_ID = 0x7109871a
    private const val APK_SIG_BLOCK_V3_ID = -0x0fac9740 // 0xf05368c0
    private const val APK_SIG_BLOCK_V3_ALT_ID = 0x7109871b
    private const val STRIPPING_PROTECTION_ATTR_ID = -0x41100ff3 // 0xbeeff00d

    private const val ZIP_EOCD_MAGIC = 0x06054b50
    private const val ZIP64_EOCD_LOCATOR_MAGIC = 0x07064b50
    private const val EOCD_MIN_SIZE = 22
    private const val EOCD_MAX_COMMENT = 65535
    private const val CHUNK_SIZE = 1024 * 1024
    private const val MAX_SIGNING_BLOCK_BYTES = 16L * 1024L * 1024L
    private const val MAX_DEX_BYTES = 32L * 1024L * 1024L

    private val APK_SIG_MAGIC = byteArrayOf(
        0x41, 0x50, 0x4b, 0x20, 0x53, 0x69, 0x67, 0x20,
        0x42, 0x6c, 0x6f, 0x63, 0x6b, 0x20, 0x34, 0x32
    ) // "APK Sig Block 42"

    private const val REQUIRED_ENTRY_DESCRIPTOR = "Lorg/navkit/core/PayloadRuntimeEntry;"

    private val FORBIDDEN_PAYLOAD_DESCRIPTORS = setOf(
        "Lorg/navkit/core/SystemUiIslandHook;",
        "Lorg/navkit/core/HyperOsSystemUiHook;",
        "Lorg/navkit/core/ColorOsFluidCloudHook;",
        "Lorg/navkit/core/SystemUiCrashGuard;",
        "Lorg/navkit/core/SystemUiDexHelper;",
        "Lorg/navkit/core/NavigationOverlay;",
        "Lorg/navkit/core/NavigationHostWindow;",
    )

    data class VerifyResult(
        val ok: Boolean,
        val certSha256: String,
        val scheme: String,
        val reason: String
    )

    private data class SigAlg(
        val jcaSigAlg: String,
        val digestAlg: String,
        val digestSize: Int,
        val pssSpec: PSSParameterSpec? = null
    )

    private data class ZipSections(
        val sigBlockStart: Long,
        val cdOffset: Long,
        val eocdOffset: Long,
        val eocdBytes: ByteArray
    )

    @JvmStatic
    @JvmOverloads
    fun verifyApk(
        apkFile: File,
        expectedCertSha256: String = PINNED_CERT_SHA256
    ): VerifyResult {
        if (expectedCertSha256.isBlank()) {
            return VerifyResult(false, "", "none", "empty_expected_cert")
        }
        if (!apkFile.isFile || apkFile.length() < EOCD_MIN_SIZE.toLong()) {
            return VerifyResult(false, "", "none", "file_missing_or_too_small")
        }
        val expectedNorm = expectedCertSha256.trim().lowercase(Locale.ROOT)
        return try {
            RandomAccessFile(apkFile, "r").use { raf ->
                verifyRaf(raf, expectedNorm)
            }
        } catch (t: Throwable) {
            VerifyResult(false, "", "none", "error:${t.javaClass.simpleName}:${t.message ?: ""}")
        }
    }

    @JvmStatic
    fun computeFileSha256(file: File): String {
        if (!file.isFile) return ""
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            toHex(md.digest())
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Parses `class_defs` across every `classes*.dex` entry inside the payload APK.
     *
     * <p>Using DEX `class_defs` (instead of raw string search) guarantees that string literals in
     * verifier/bootstrap code can never trigger false positives while still catching any forbidden
     * Root SystemUI hook or deleted overlay class defined in any multidex shard.
     */
    @JvmStatic
    fun verifyPayloadDexSanity(apkFile: File): VerifyResult {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return VerifyResult(false, "", "dex", "file_missing")
        }
        return try {
            ZipFile(apkFile).use { zip ->
                val dexEntries = ArrayList<String>()
                val en = zip.entries()
                while (en.hasMoreElements()) {
                    val name = en.nextElement().name
                    if (name == "classes.dex" || (name.startsWith("classes") && name.endsWith(".dex") && !name.contains('/'))) {
                        dexEntries.add(name)
                    }
                }
                if (dexEntries.isEmpty() || !dexEntries.contains("classes.dex")) {
                    return VerifyResult(false, "", "dex", "missing_classes_dex")
                }

                var hasEntry = false
                for (name in dexEntries) {
                    val entry = zip.getEntry(name) ?: continue
                    if (entry.size <= 0L || entry.size > MAX_DEX_BYTES) {
                        return VerifyResult(false, "", "dex", "invalid_dex_size:$name")
                    }
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    val defined = parseDexClassDefs(bytes)
                        ?: return VerifyResult(false, "", "dex", "invalid_dex_header:$name")
                    for (desc in defined) {
                        if (desc == REQUIRED_ENTRY_DESCRIPTOR) {
                            hasEntry = true
                        }
                        if (FORBIDDEN_PAYLOAD_DESCRIPTORS.contains(desc)) {
                            return VerifyResult(false, "", "dex", "forbidden_class:$desc")
                        }
                    }
                }

                if (!hasEntry) {
                    return VerifyResult(false, "", "dex", "missing_payload_runtime_entry")
                }
                VerifyResult(true, "", "dex", "ok")
            }
        } catch (t: Throwable) {
            VerifyResult(false, "", "dex", "dex_error:${t.javaClass.simpleName}")
        }
    }

    // ───────────────────────────────────────────── APK Signing Block v2 / v3

    private fun verifyRaf(raf: RandomAccessFile, expectedCertHex: String): VerifyResult {
        val fileLen = raf.length()
        val eocd = findEocd(raf, fileLen)
            ?: return VerifyResult(false, "", "none", "eocd_not_found")
        val (eocdOffset, eocdBytes) = eocd

        // Reject ZIP64 EOCD locator (consistent with AOSP ApkSigningBlockUtils).
        if (eocdOffset >= 20L) {
            raf.seek(eocdOffset - 20L)
            val loc = ByteArray(4)
            raf.readFully(loc)
            if (readIntLE(loc, 0) == ZIP64_EOCD_LOCATOR_MAGIC) {
                return VerifyResult(false, "", "none", "zip64_unsupported")
            }
        }

        val cdSize = readUInt32LE(eocdBytes, 12)
        val cdOffset = readUInt32LE(eocdBytes, 16)
        if (cdOffset < 32L || cdOffset > eocdOffset || cdOffset + cdSize > eocdOffset) {
            return VerifyResult(false, "", "none", "invalid_central_dir")
        }

        // APK Signing Block footer sits immediately before Central Directory.
        raf.seek(cdOffset - 24L)
        val footer = ByteArray(24)
        raf.readFully(footer)
        for (i in 0 until 16) {
            if (footer[8 + i] != APK_SIG_MAGIC[i]) {
                return VerifyResult(false, "", "none", "no_apk_signing_block")
            }
        }

        val sizeInFooter = readLongLE(footer, 0)
        if (sizeInFooter < 24L || sizeInFooter > MAX_SIGNING_BLOCK_BYTES || sizeInFooter + 8L > cdOffset) {
            return VerifyResult(false, "", "none", "invalid_signing_block_size")
        }
        val totalSize = (sizeInFooter + 8L).toInt()
        val sigBlockStart = cdOffset - (sizeInFooter + 8L)
        if (sigBlockStart < 0L) {
            return VerifyResult(false, "", "none", "invalid_signing_block_offset")
        }

        val blockBytes = ByteArray(totalSize)
        raf.seek(sigBlockStart)
        raf.readFully(blockBytes)
        val blockBuf = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
        val sizeInHeader = blockBuf.long
        if (sizeInHeader != sizeInFooter) {
            return VerifyResult(false, "", "none", "signing_block_size_mismatch")
        }

        // Scan ID-value pairs between header (8 bytes) and footer (24 bytes).
        blockBuf.limit(totalSize - 24)
        var v3Block: ByteBuffer? = null
        var v3AltBlock: ByteBuffer? = null
        var v2Block: ByteBuffer? = null

        while (blockBuf.hasRemaining()) {
            if (blockBuf.remaining() < 8) {
                return VerifyResult(false, "", "none", "truncated_signing_pair")
            }
            val pairLen = blockBuf.long
            if (pairLen < 4L || pairLen > blockBuf.remaining().toLong()) {
                return VerifyResult(false, "", "none", "invalid_signing_pair_length")
            }
            val id = blockBuf.int
            val valueLen = (pairLen - 4L).toInt()
            val valuePos = blockBuf.position()
            val valueSlice = blockBuf.slice().order(ByteOrder.LITTLE_ENDIAN)
            valueSlice.limit(valueLen)
            blockBuf.position(valuePos + valueLen)

            when (id) {
                APK_SIG_BLOCK_V3_ID -> v3Block = valueSlice
                APK_SIG_BLOCK_V3_ALT_ID -> v3AltBlock = valueSlice
                APK_SIG_BLOCK_V2_ID -> v2Block = valueSlice
            }
        }

        val sections = ZipSections(sigBlockStart, cdOffset, eocdOffset, eocdBytes)
        return when {
            v3Block != null -> verifySchemeBlock(raf, sections, v3Block, true, "v3", expectedCertHex)
            v3AltBlock != null -> verifySchemeBlock(raf, sections, v3AltBlock, true, "v3", expectedCertHex)
            v2Block != null -> verifySchemeBlock(raf, sections, v2Block, false, "v2", expectedCertHex)
            else -> VerifyResult(false, "", "none", "no_v2_v3_block")
        }
    }

    private fun verifySchemeBlock(
        raf: RandomAccessFile,
        sections: ZipSections,
        schemeBuf: ByteBuffer,
        isV3: Boolean,
        schemeLabel: String,
        expectedCertHex: String
    ): VerifyResult {
        val signers = readLengthPrefixedSlice(schemeBuf)
            ?: return VerifyResult(false, "", schemeLabel, "malformed_signers")
        if (!signers.hasRemaining()) {
            return VerifyResult(false, "", schemeLabel, "no_signers")
        }

        val computedDigests = HashMap<String, ByteArray>()
        var verifiedSignerCount = 0
        var lastCertHex = ""

        while (signers.hasRemaining()) {
            val signer = readLengthPrefixedSlice(signers)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "malformed_signer")
            val signedDataBytes = readLengthPrefixedBytes(signer)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "malformed_signed_data")

            var signerMinSdk = 0
            var signerMaxSdk = Int.MAX_VALUE
            if (isV3) {
                if (signer.remaining() < 8) {
                    return VerifyResult(false, lastCertHex, schemeLabel, "malformed_v3_sdk_range")
                }
                signerMinSdk = signer.int
                signerMaxSdk = signer.int
            }

            val signaturesSlice = readLengthPrefixedSlice(signer)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "malformed_signatures")
            val publicKeyBytes = readLengthPrefixedBytes(signer)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "malformed_public_key")

            val signedData = ByteBuffer.wrap(signedDataBytes).order(ByteOrder.LITTLE_ENDIAN)
            val digestsSlice = readLengthPrefixedSlice(signedData)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "malformed_digests")
            val certsSlice = readLengthPrefixedSlice(signedData)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "malformed_certs")

            if (isV3) {
                if (signedData.remaining() < 8) {
                    return VerifyResult(false, lastCertHex, schemeLabel, "malformed_v3_sd_sdk_range")
                }
                val sdMinSdk = signedData.int
                val sdMaxSdk = signedData.int
                if (sdMinSdk != signerMinSdk || sdMaxSdk != signerMaxSdk) {
                    return VerifyResult(false, lastCertHex, schemeLabel, "v3_sdk_range_mismatch")
                }
            }

            val attrsSlice = readLengthPrefixedSlice(signedData)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "malformed_attrs")
            if (!isV3 && hasV3StrippingAttr(attrsSlice)) {
                return VerifyResult(false, lastCertHex, schemeLabel, "v3_stripping_detected")
            }

            // First certificate is the signer's leaf certificate.
            val certBytes = readLengthPrefixedBytes(certsSlice)
                ?: return VerifyResult(false, lastCertHex, schemeLabel, "missing_cert")
            val certHex = sha256Hex(certBytes)
            lastCertHex = certHex
            if (certHex != expectedCertHex) {
                return VerifyResult(false, certHex, schemeLabel, "cert_mismatch")
            }

            val certFactory = CertificateFactory.getInstance("X.509")
            val x509 = certFactory.generateCertificate(ByteArrayInputStream(certBytes)) as? X509Certificate
                ?: return VerifyResult(false, certHex, schemeLabel, "invalid_x509")
            if (!MessageDigest.isEqual(x509.publicKey.encoded, publicKeyBytes)) {
                return VerifyResult(false, certHex, schemeLabel, "pubkey_cert_mismatch")
            }

            // Parse digest map from signedData.
            val digestMap = HashMap<Int, ByteArray>()
            while (digestsSlice.hasRemaining()) {
                val entry = readLengthPrefixedSlice(digestsSlice)
                    ?: return VerifyResult(false, certHex, schemeLabel, "malformed_digest_entry")
                if (entry.remaining() < 4) {
                    return VerifyResult(false, certHex, schemeLabel, "truncated_digest_entry")
                }
                val algId = entry.int
                val digest = readLengthPrefixedBytes(entry)
                    ?: return VerifyResult(false, certHex, schemeLabel, "malformed_digest_bytes")
                digestMap[algId] = digest
            }

            // Verify every supported signature algorithm present for this signer.
            var verifiedAlgCount = 0
            while (signaturesSlice.hasRemaining()) {
                val entry = readLengthPrefixedSlice(signaturesSlice)
                    ?: return VerifyResult(false, certHex, schemeLabel, "malformed_sig_entry")
                if (entry.remaining() < 4) {
                    return VerifyResult(false, certHex, schemeLabel, "truncated_sig_entry")
                }
                val algId = entry.int
                val sigBytes = readLengthPrefixedBytes(entry)
                    ?: return VerifyResult(false, certHex, schemeLabel, "malformed_sig_bytes")

                val alg = resolveSignatureAlgorithm(algId) ?: continue
                val expectedDigest = digestMap[algId]
                    ?: return VerifyResult(false, certHex, schemeLabel, "missing_digest_for_alg:$algId")

                val verifier = Signature.getInstance(alg.jcaSigAlg)
                if (alg.pssSpec != null) {
                    verifier.setParameter(alg.pssSpec)
                }
                verifier.initVerify(x509.publicKey)
                verifier.update(signedDataBytes)
                if (!verifier.verify(sigBytes)) {
                    return VerifyResult(false, certHex, schemeLabel, "signature_invalid:$algId")
                }

                val computed = computedDigests[alg.digestAlg] ?: run {
                    val d = computeChunkedApkDigest(raf, sections, alg.digestAlg, alg.digestSize)
                    computedDigests[alg.digestAlg] = d
                    d
                }
                if (!MessageDigest.isEqual(computed, expectedDigest)) {
                    return VerifyResult(false, certHex, schemeLabel, "content_digest_mismatch")
                }
                verifiedAlgCount++
            }

            if (verifiedAlgCount == 0) {
                return VerifyResult(false, certHex, schemeLabel, "no_supported_signature_alg")
            }
            verifiedSignerCount++
        }

        if (verifiedSignerCount == 0) {
            return VerifyResult(false, lastCertHex, schemeLabel, "no_verified_signers")
        }
        return VerifyResult(true, lastCertHex, schemeLabel, "ok")
    }

    private fun hasV3StrippingAttr(attrs: ByteBuffer): Boolean {
        while (attrs.hasRemaining()) {
            val attr = readLengthPrefixedSlice(attrs) ?: return false
            if (attr.remaining() < 4) return false
            val id = attr.int
            if (id == STRIPPING_PROTECTION_ATTR_ID && attr.remaining() >= 4) {
                val ver = attr.int
                if (ver >= 3) return true
            }
        }
        return false
    }

    private fun resolveSignatureAlgorithm(algId: Int): SigAlg? = when (algId) {
        0x0101 -> SigAlg(
            "SHA256withRSA/PSS", "SHA-256", 32,
            PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1)
        )
        0x0102 -> SigAlg(
            "SHA512withRSA/PSS", "SHA-512", 64,
            PSSParameterSpec("SHA-512", "MGF1", MGF1ParameterSpec.SHA512, 64, 1)
        )
        0x0103 -> SigAlg("SHA256withRSA", "SHA-256", 32)
        0x0104 -> SigAlg("SHA512withRSA", "SHA-512", 64)
        0x0201 -> SigAlg("SHA256withECDSA", "SHA-256", 32)
        0x0202 -> SigAlg("SHA512withECDSA", "SHA-512", 64)
        0x0301 -> SigAlg("SHA256withDSA", "SHA-256", 32)
        else -> null
    }

    /**
     * Computes AOSP 1 MiB chunked Merkle digest over:
     * - Section 1: [0, sigBlockStart)
     * - Section 3: [cdOffset, eocdOffset)
     * - Section 4: EOCD bytes with central-directory offset patched to sigBlockStart
     */
    private fun computeChunkedApkDigest(
        raf: RandomAccessFile,
        sections: ZipSections,
        digestAlg: String,
        digestSize: Int
    ): ByteArray {
        val sec1Len = sections.sigBlockStart
        val sec3Len = sections.eocdOffset - sections.cdOffset
        val patchedEocd = sections.eocdBytes.copyOf()
        writeIntLE(patchedEocd, 16, sections.sigBlockStart.toInt())
        val sec4Len = patchedEocd.size.toLong()

        val totalChunksLong = chunkCount(sec1Len) + chunkCount(sec3Len) + chunkCount(sec4Len)
        if (totalChunksLong > Int.MAX_VALUE.toLong()) {
            throw IllegalStateException("too many chunks")
        }
        val totalChunks = totalChunksLong.toInt()
        val topLevel = ByteArray(5 + totalChunks * digestSize)
        topLevel[0] = 0x5a.toByte()
        writeIntLE(topLevel, 1, totalChunks)

        val chunkMd = MessageDigest.getInstance(digestAlg)
        val prefix = ByteArray(5)
        prefix[0] = 0xa5.toByte()
        val ioBuf = ByteArray(64 * 1024)
        var chunkIdx = 0

        chunkIdx = digestFileRange(raf, 0L, sec1Len, chunkMd, prefix, ioBuf, topLevel, chunkIdx, digestSize)
        chunkIdx = digestFileRange(raf, sections.cdOffset, sec3Len, chunkMd, prefix, ioBuf, topLevel, chunkIdx, digestSize)
        digestByteArrayRange(patchedEocd, chunkMd, prefix, topLevel, chunkIdx, digestSize)

        return MessageDigest.getInstance(digestAlg).digest(topLevel)
    }

    private fun digestFileRange(
        raf: RandomAccessFile,
        startOffset: Long,
        length: Long,
        md: MessageDigest,
        prefix: ByteArray,
        ioBuf: ByteArray,
        outTopLevel: ByteArray,
        startChunkIndex: Int,
        digestSize: Int
    ): Int {
        var remaining = length
        var offset = startOffset
        var chunkIdx = startChunkIndex
        while (remaining > 0L) {
            val chunkLen = minOf(remaining, CHUNK_SIZE.toLong()).toInt()
            md.reset()
            writeIntLE(prefix, 1, chunkLen)
            md.update(prefix, 0, 5)
            raf.seek(offset)
            var left = chunkLen
            while (left > 0) {
                val n = raf.read(ioBuf, 0, minOf(left, ioBuf.size))
                if (n <= 0) throw IllegalStateException("unexpected EOF during digest")
                md.update(ioBuf, 0, n)
                left -= n
            }
            val written = md.digest(outTopLevel, 5 + chunkIdx * digestSize, digestSize)
            if (written != digestSize) throw IllegalStateException("digest size mismatch")
            offset += chunkLen.toLong()
            remaining -= chunkLen.toLong()
            chunkIdx++
        }
        return chunkIdx
    }

    private fun digestByteArrayRange(
        data: ByteArray,
        md: MessageDigest,
        prefix: ByteArray,
        outTopLevel: ByteArray,
        startChunkIndex: Int,
        digestSize: Int
    ): Int {
        var offset = 0
        var remaining = data.size
        var chunkIdx = startChunkIndex
        while (remaining > 0) {
            val chunkLen = minOf(remaining, CHUNK_SIZE)
            md.reset()
            writeIntLE(prefix, 1, chunkLen)
            md.update(prefix, 0, 5)
            md.update(data, offset, chunkLen)
            val written = md.digest(outTopLevel, 5 + chunkIdx * digestSize, digestSize)
            if (written != digestSize) throw IllegalStateException("digest size mismatch")
            offset += chunkLen
            remaining -= chunkLen
            chunkIdx++
        }
        return chunkIdx
    }

    private fun chunkCount(length: Long): Long {
        if (length <= 0L) return 0L
        return (length + CHUNK_SIZE - 1L) / CHUNK_SIZE
    }

    private fun findEocd(raf: RandomAccessFile, fileLen: Long): Pair<Long, ByteArray>? {
        val searchLen = minOf(fileLen, (EOCD_MIN_SIZE + EOCD_MAX_COMMENT).toLong()).toInt()
        val tailStart = fileLen - searchLen.toLong()
        val tail = ByteArray(searchLen)
        raf.seek(tailStart)
        raf.readFully(tail)
        var pos = searchLen - EOCD_MIN_SIZE
        while (pos >= 0) {
            if (readIntLE(tail, pos) == ZIP_EOCD_MAGIC) {
                val commentLen = (tail[pos + 20].toInt() and 0xFF) or
                    ((tail[pos + 21].toInt() and 0xFF) shl 8)
                if (pos + EOCD_MIN_SIZE + commentLen == searchLen) {
                    val eocdOffset = tailStart + pos.toLong()
                    return Pair(eocdOffset, tail.copyOfRange(pos, searchLen))
                }
            }
            pos--
        }
        return null
    }

    // ───────────────────────────────────────────── DEX class_defs parser

    private fun parseDexClassDefs(dex: ByteArray): Set<String>? {
        if (dex.size < 112) return null
        if (dex[0] != 0x64.toByte() || dex[1] != 0x65.toByte() ||
            dex[2] != 0x78.toByte() || dex[3] != 0x0a.toByte() ||
            dex[7] != 0x00.toByte()
        ) {
            return null
        }
        val stringIdsSize = readIntLE(dex, 56)
        val stringIdsOff = readIntLE(dex, 60)
        val typeIdsSize = readIntLE(dex, 64)
        val typeIdsOff = readIntLE(dex, 68)
        val classDefsSize = readIntLE(dex, 96)
        val classDefsOff = readIntLE(dex, 100)
        if (stringIdsSize < 0 || typeIdsSize < 0 || classDefsSize < 0) return null
        if (stringIdsOff < 0 || typeIdsOff < 0 || classDefsOff < 0) return null
        if (stringIdsOff.toLong() + stringIdsSize.toLong() * 4L > dex.size.toLong()) return null
        if (typeIdsOff.toLong() + typeIdsSize.toLong() * 4L > dex.size.toLong()) return null
        if (classDefsOff.toLong() + classDefsSize.toLong() * 32L > dex.size.toLong()) return null

        val out = HashSet<String>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val classIdx = readIntLE(dex, classDefsOff + i * 32)
            if (classIdx < 0 || classIdx >= typeIdsSize) return null
            val descIdx = readIntLE(dex, typeIdsOff + classIdx * 4)
            if (descIdx < 0 || descIdx >= stringIdsSize) return null
            val strDataOff = readIntLE(dex, stringIdsOff + descIdx * 4)
            if (strDataOff < 0 || strDataOff >= dex.size) return null
            var p = strDataOff
            // Skip ULEB128 UTF-16 length prefix (max 5 bytes).
            var shifts = 0
            while (p < dex.size && shifts < 5) {
                val b = dex[p].toInt() and 0xFF
                p++
                if ((b and 0x80) == 0) break
                shifts++
            }
            val start = p
            while (p < dex.size && dex[p] != 0.toByte()) {
                p++
            }
            if (p > start) {
                out.add(String(dex, start, p - start, Charsets.UTF_8))
            }
        }
        return out
    }

    // ───────────────────────────────────────────── ByteBuffer & hex helpers

    private fun readLengthPrefixedSlice(buf: ByteBuffer): ByteBuffer? {
        if (buf.remaining() < 4) return null
        val len = buf.int
        if (len < 0 || len > buf.remaining()) return null
        val pos = buf.position()
        val slice = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
        slice.limit(len)
        buf.position(pos + len)
        return slice
    }

    private fun readLengthPrefixedBytes(buf: ByteBuffer): ByteArray? {
        if (buf.remaining() < 4) return null
        val len = buf.int
        if (len < 0 || len > buf.remaining()) return null
        val bytes = ByteArray(len)
        buf.get(bytes)
        return bytes
    }

    private fun readIntLE(data: ByteArray, offset: Int): Int {
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readUInt32LE(data: ByteArray, offset: Int): Long {
        return readIntLE(data, offset).toLong() and 0xFFFFFFFFL
    }

    private fun readLongLE(data: ByteArray, offset: Int): Long {
        val lo = readUInt32LE(data, offset)
        val hi = readUInt32LE(data, offset + 4)
        return lo or (hi shl 32)
    }

    private fun writeIntLE(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return toHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }
}
