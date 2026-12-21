package com.musicsync.app

import android.content.res.AssetManager
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.math.min

/**
 * 内嵌 HTTPS 服务端（基于 NanoHTTPD）。
 * 提供局域网网页控制台及音乐文件列表、流式下载、指纹校验与可选反向操作接口。
 */
class MusicSyncServer(
    port: Int,
    private val assets: AssetManager,
    private val rootDirProvider: () -> File,
    initialPairingCode: String,
    private val allowReverseSyncProvider: () -> Boolean,
    private val onPairingCodeRotated: (String) -> Unit,
    private val logger: (String) -> Unit
) : NanoHTTPD(port) {

    // 内存中的有效会话 Token 集合（不依赖 Cookie / localStorage）
    private val validTokens = ConcurrentHashMap.newKeySet<String>()
    private val random = SecureRandom()

    // 配对码防爆破状态锁
    private val authLock = Any()
    @Volatile
    private var activePairingCode: String = initialPairingCode
    private var consecutiveFailures: Int = 0
    private var lockoutUntilMs: Long = 0L

    companion object {
        private const val FINGERPRINT_CHUNK_BYTES = 1024 * 1024 // 1 MiB
        private const val STREAM_BUFFER_SIZE = 64 * 1024 // 64 KiB
        private const val LOCKOUT_DURATION_MS = 30_000L // 锁定 30 秒
        private const val LOCKOUT_THRESHOLD = 5
        private const val ROTATE_THRESHOLD = 10

        val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "wav", "m4a", "aac", "ogg", "opus",
            "wma", "alac", "ape", "aiff", "aif", "dsf", "dff",
            "wv", "mka", "m4b", "mp4", "webm"
        )

        val SIDECAR_EXTENSIONS = setOf(
            "lrc", "jpg", "jpeg", "png", "webp", "cue", "m3u", "m3u8"
        )
    }

    /**
     * 加载 assets/keystore.p12 并启用 TLS。
     */
    fun enableTls() {
        val keyStore = KeyStore.getInstance("PKCS12")
        assets.open("keystore.p12").use { input ->
            keyStore.load(input, "musicsync".toCharArray())
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, "musicsync".toCharArray())
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.getKeyManagers(), null, null)
        makeSecure(sslContext.serverSocketFactory, null)
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method

        return try {
            when {
                method == Method.GET && uri == "/" -> serveIndexHtml()
                method == Method.POST && uri == "/api/unlock" -> handleUnlock(session)
                uri.startsWith("/api/") -> {
                    if (!isAuthorized(session)) {
                        jsonResponse(Response.Status.UNAUTHORIZED, JSONObject().put("error", "未授权或 Token 无效"))
                    } else {
                        routeAuthorizedApi(session, method, uri)
                    }
                }
                else -> jsonResponse(Response.Status.NOT_FOUND, JSONObject().put("error", "Not Found"))
            }
        } catch (e: Exception) {
            logger("请求处理异常 [$method $uri]: ${e.message}")
            jsonResponse(
                Response.Status.INTERNAL_ERROR,
                JSONObject().put("error", e.message ?: "Internal Server Error")
            )
        }
    }

    private fun routeAuthorizedApi(session: IHTTPSession, method: Method, uri: String): Response {
        return when {
            method == Method.GET && uri == "/api/status" -> handleStatus()
            method == Method.GET && uri == "/api/list" -> handleList(session)
            method == Method.GET && uri == "/api/file" -> handleFileDownload(session)
            method == Method.POST && uri == "/api/fingerprint" -> handleFingerprint(session)
            method == Method.POST && uri == "/api/op" -> handleOp(session)
            method == Method.POST && uri == "/api/upload" -> handleUpload(session)
            else -> jsonResponse(Response.Status.NOT_FOUND, JSONObject().put("error", "Unknown API"))
        }
    }

    private fun serveIndexHtml(): Response {
        val bytes = assets.open("index.html").use { it.readBytes() }
        val resp = newFixedLengthResponse(
            Response.Status.OK,
            "text/html; charset=utf-8",
            bytes.inputStream(),
            bytes.size.toLong()
        )
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    private fun handleUnlock(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val code = body?.optString("code", "")?.trim() ?: ""
        val now = System.currentTimeMillis()

        synchronized(authLock) {
            if (now < lockoutUntilMs) {
                val remainSec = ((lockoutUntilMs - now + 999) / 1000).coerceAtLeast(1)
                return jsonResponse(
                    Response.Status.TOO_MANY_REQUESTS,
                    JSONObject().put("error", "尝试次数过多，请 ${remainSec} 秒后重试")
                )
            }

            val expectedBytes = activePairingCode.toByteArray(StandardCharsets.UTF_8)
            val inputBytes = code.toByteArray(StandardCharsets.UTF_8)
            val matched = MessageDigest.isEqual(expectedBytes, inputBytes)

            if (!matched) {
                consecutiveFailures++
                if (consecutiveFailures >= ROTATE_THRESHOLD) {
                    val newCode = "%06d".format(random.nextInt(1_000_000))
                    activePairingCode = newCode
                    consecutiveFailures = 0
                    lockoutUntilMs = now + LOCKOUT_DURATION_MS
                    logger("配对码连续输错达上限，已锁定 30 秒并自动更换新配对码: $newCode")
                    onPairingCodeRotated(newCode)
                    return jsonResponse(
                        Response.Status.TOO_MANY_REQUESTS,
                        JSONObject().put("error", "连续错误过多，手机端已自动刷新配对码，请 30 秒后查看手机重试")
                    )
                }
                if (consecutiveFailures >= LOCKOUT_THRESHOLD) {
                    lockoutUntilMs = now + LOCKOUT_DURATION_MS
                    logger("配对码连续输错 $consecutiveFailures 次，已锁定 30 秒")
                    return jsonResponse(
                        Response.Status.TOO_MANY_REQUESTS,
                        JSONObject().put("error", "配对码连续错误 $consecutiveFailures 次，请 30 秒后重试")
                    )
                }
                val left = LOCKOUT_THRESHOLD - consecutiveFailures
                logger("配对码验证失败（剩余尝试次数: $left）")
                return jsonResponse(
                    Response.Status.FORBIDDEN,
                    JSONObject().put("error", "配对码错误（再错 $left 次将锁定 30 秒）")
                )
            }

            // 配对成功，清零失败计数
            consecutiveFailures = 0
            lockoutUntilMs = 0L
        }

        val token = generateToken()
        validTokens.add(token)
        logger("网页端配对成功，已下发会话 Token")
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("token", token)
                .put("allowReverseSync", allowReverseSyncProvider())
                .put("audioExtensions", JSONArray(AUDIO_EXTENSIONS.sorted()))
                .put("sidecarExtensions", JSONArray(SIDECAR_EXTENSIONS.sorted()))
        )
    }

    private fun handleStatus(): Response {
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("allowReverseSync", allowReverseSyncProvider())
                .put("audioExtensions", JSONArray(AUDIO_EXTENSIONS.sorted()))
                .put("sidecarExtensions", JSONArray(SIDECAR_EXTENSIONS.sorted()))
        )
    }

    private fun handleList(session: IHTTPSession): Response {
        val rootDir = rootDirProvider()
        if (!rootDir.exists() || !rootDir.isDirectory || !rootDir.canRead()) {
            val msg = "音乐目录不可用或无读取权限: ${rootDir.absolutePath}"
            logger(msg)
            return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", msg))
        }

        val includeSidecar = queryParam(session, "includeSidecar") == "1"
        val allowedExts = if (includeSidecar) {
            AUDIO_EXTENSIONS + SIDECAR_EXTENSIONS
        } else {
            AUDIO_EXTENSIONS
        }

        val items = runBlocking(Dispatchers.IO) {
            val result = mutableListOf<JSONObject>()
            val rootCanonical = rootDir.canonicalPath
            val visitedDirs = HashSet<String>()
            visitedDirs.add(rootCanonical)
            scanDirectory(rootDir, rootCanonical, allowedExts, visitedDirs, result)
            result
        }

        val arr = JSONArray()
        for (item in items) {
            arr.put(item)
        }
        logger("扫描完成（${if (includeSidecar) "含歌词封面" else "仅音频"}），共发现 ${items.size} 个文件")
        val resp = jsonArrayResponse(Response.Status.OK, arr)
        resp.addHeader("X-Allow-Reverse-Sync", allowReverseSyncProvider().toString())
        return resp
    }

    private fun scanDirectory(
        dir: File,
        rootCanonical: String,
        allowedExts: Set<String>,
        visitedDirs: MutableSet<String>,
        out: MutableList<JSONObject>
    ) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            val name = child.name
            // 跳过隐藏文件/文件夹及 .nomedia
            if (name.startsWith(".") || name.equals(".nomedia", ignoreCase = true)) {
                continue
            }
            val canonical = try {
                child.canonicalPath
            } catch (_: Exception) {
                continue
            }
            // 仅允许位于根目录内的真实路径（阻止软链接跳出根目录）
            if (!canonical.startsWith(rootCanonical + File.separator)) {
                continue
            }
            if (child.isDirectory) {
                // 防止循环符号链接导致无限递归
                if (visitedDirs.add(canonical)) {
                    scanDirectory(child, rootCanonical, allowedExts, visitedDirs, out)
                }
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext in allowedExts) {
                    val relPath = canonical
                        .removePrefix(rootCanonical + File.separator)
                        .replace(File.separatorChar, '/')
                    out.add(
                        JSONObject()
                            .put("relPath", relPath)
                            .put("size", child.length())
                            .put("mtime", child.lastModified())
                    )
                }
            }
        }
    }

    private fun handleFileDownload(session: IHTTPSession): Response {
        val rel = queryParam(session, "rel")
        val rootDir = rootDirProvider()
        val file = PathSecurity.resolveSafeRelativeFile(rootDir, rel)
            ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "非法相对路径"))

        if (!file.exists() || !file.isFile || !file.canRead()) {
            return jsonResponse(Response.Status.NOT_FOUND, JSONObject().put("error", "文件不存在或不可读"))
        }

        val fileLen = file.length()
        val mime = guessMimeType(file.name)
        val rangeHeader = session.headers["range"]

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").trim()
            val parts = spec.split('-', limit = 2)
            val start = parts.getOrNull(0)?.toLongOrNull() ?: 0L
            val end = if (parts.size > 1 && parts[1].isNotEmpty()) {
                parts[1].toLongOrNull() ?: (fileLen - 1)
            } else {
                fileLen - 1
            }

            if (fileLen == 0L || start < 0 || start >= fileLen || end < start) {
                val resp = newFixedLengthResponse(
                    Response.Status.RANGE_NOT_SATISFIABLE,
                    "text/plain",
                    ""
                )
                resp.addHeader("Content-Range", "bytes */$fileLen")
                return resp
            }

            val clampedEnd = min(end, fileLen - 1)
            val contentLen = clampedEnd - start + 1
            val stream = BoundedFileInputStream(file, start, contentLen)
            val resp = newFixedLengthResponse(
                Response.Status.PARTIAL_CONTENT,
                mime,
                stream,
                contentLen
            )
            resp.addHeader("Accept-Ranges", "bytes")
            resp.addHeader("Content-Range", "bytes $start-$clampedEnd/$fileLen")
            return resp
        }

        // 流式返回完整文件（NanoHTTPD 分块写出，不整文件读入内存）
        val stream = FileInputStream(file)
        val resp = newFixedLengthResponse(Response.Status.OK, mime, stream, fileLen)
        resp.addHeader("Accept-Ranges", "bytes")
        return resp
    }

    private fun handleFingerprint(session: IHTTPSession): Response {
        val body = readJsonBody(session)
            ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "无效 JSON"))
        val rels = body.optJSONArray("rels")
            ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "缺少 rels 数组"))

        val rootDir = rootDirProvider()
        val relList = mutableListOf<String>()
        for (i in 0 until rels.length()) {
            val rel = rels.optString(i, "")
            if (PathSecurity.resolveSafeRelativeFile(rootDir, rel) == null) {
                return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "非法路径: $rel"))
            }
            relList.add(rel)
        }

        val fingerprints = runBlocking(Dispatchers.IO) {
            val map = JSONObject()
            // 复用单个 1MiB 缓冲区与 MessageDigest，避免批量校验产生大量临时内存分配
            val reusableBuf = ByteArray(FINGERPRINT_CHUNK_BYTES)
            val sha256 = MessageDigest.getInstance("SHA-256")
            for (rel in relList) {
                val file = PathSecurity.resolveSafeRelativeFile(rootDir, rel) ?: continue
                if (file.exists() && file.isFile && file.canRead()) {
                    map.put(rel, computeFileFingerprint(file, reusableBuf, sha256))
                }
            }
            map
        }

        return jsonResponse(Response.Status.OK, JSONObject().put("fingerprints", fingerprints))
    }

    private fun handleOp(session: IHTTPSession): Response {
        if (!allowReverseSyncProvider()) {
            return jsonResponse(
                Response.Status.FORBIDDEN,
                JSONObject().put("error", "手机端未开启删除/反向覆盖功能")
            )
        }
        val body = readJsonBody(session)
            ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "无效 JSON"))
        val op = body.optString("op", "")
        if (op != "delete") {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "不支持的操作: $op"))
        }
        val rels = body.optJSONArray("rels")
            ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "缺少 rels"))

        val rootDir = rootDirProvider()
        val filesToDelete = mutableListOf<Pair<String, File>>()
        for (i in 0 until rels.length()) {
            val rel = rels.optString(i, "")
            val f = PathSecurity.resolveSafeRelativeFile(rootDir, rel)
                ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "非法路径: $rel"))
            filesToDelete.add(rel to f)
        }

        val deleted = JSONArray()
        val failed = JSONArray()
        for ((rel, file) in filesToDelete) {
            if (file.exists() && file.delete()) {
                deleted.put(rel)
                logger("已删除手机文件: $rel")
            } else {
                failed.put(rel)
                logger("删除手机文件失败: $rel")
            }
        }
        return jsonResponse(
            Response.Status.OK,
            JSONObject().put("deleted", deleted).put("failed", failed)
        )
    }

    private fun handleUpload(session: IHTTPSession): Response {
        if (!allowReverseSyncProvider()) {
            return jsonResponse(
                Response.Status.FORBIDDEN,
                JSONObject().put("error", "手机端未开启反向覆盖功能")
            )
        }
        val rel = queryParam(session, "rel")
        val rootDir = rootDirProvider()
        val targetFile = PathSecurity.resolveSafeRelativeFile(rootDir, rel)
            ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "非法相对路径"))

        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: -1L
        val isChunked = session.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        if (contentLength < 0 && !isChunked) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "缺少 Content-Length 或 chunked 编码"))
        }

        val parentDir = targetFile.parentFile
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs()) {
            return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", "无法创建目录"))
        }

        val tempFile = File(parentDir, ".tmp_upload_${System.nanoTime()}")
        try {
            val input = session.inputStream
            val writtenBytes = FileOutputStream(tempFile).use { fos ->
                if (isChunked) {
                    copyChunkedBody(input, fos)
                } else {
                    copyFixedLengthBody(input, fos, contentLength)
                }
            }
            if (!isChunked && writtenBytes != contentLength) {
                tempFile.delete()
                return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "上传数据不完整"))
            }
            if (targetFile.exists() && !targetFile.delete()) {
                tempFile.delete()
                return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", "无法覆盖原文件"))
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.delete()
                return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", "文件落盘失败"))
            }
            logger("已接收电脑覆盖文件: $rel ($writtenBytes B)")
            return jsonResponse(Response.Status.OK, JSONObject().put("ok", true).put("bytes", writtenBytes))
        } catch (e: Exception) {
            tempFile.delete()
            logger("接收上传失败 [$rel]: ${e.message}")
            return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: "上传失败"))
        }
    }

    private fun copyFixedLengthBody(input: InputStream, output: OutputStream, length: Long): Long {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var remaining = length
        var total = 0L
        while (remaining > 0) {
            val toRead = min(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read <= 0) break
            output.write(buffer, 0, read)
            remaining -= read
            total += read
        }
        return total
    }

    /**
     * 流式解析 HTTP/1.1 Transfer-Encoding: chunked 请求体，保持 O(1) 内存。
     */
    private fun copyChunkedBody(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val sizeLine = readAsciiLine(input) ?: throw IOException("Chunked 流意外结束")
            val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw IOException("无效 chunk 长度: $sizeLine")
            if (chunkSize == 0L) {
                // 跳过可选 trailer 直至空行
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            var remaining = chunkSize
            while (remaining > 0) {
                val toRead = min(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read <= 0) throw IOException("Chunk 数据截断")
                output.write(buffer, 0, read)
                remaining -= read
                total += read
            }
            // 读取每个 chunk 结尾的 CRLF
            readAsciiLine(input)
        }
        return total
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(32)
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            b = input.read()
        }
        return baos.toString("US-ASCII")
    }

    /**
     * 计算文件快速指纹：size + 前 1MiB SHA-256 + 后 1MiB SHA-256（复用外部缓冲区）
     */
    private fun computeFileFingerprint(
        file: File,
        buf: ByteArray,
        sha256: MessageDigest
    ): String {
        val size = file.length()
        val headLen = min(size, FINGERPRINT_CHUNK_BYTES.toLong()).toInt()
        val tailOffset = if (size > FINGERPRINT_CHUNK_BYTES) size - FINGERPRINT_CHUNK_BYTES else 0L
        val tailLen = (size - tailOffset).toInt()

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(0)
            raf.readFully(buf, 0, headLen)
            val headHash = sha256Hex(sha256, buf, headLen)

            val tailHash = if (tailOffset == 0L) {
                headHash
            } else {
                raf.seek(tailOffset)
                raf.readFully(buf, 0, tailLen)
                sha256Hex(sha256, buf, tailLen)
            }
            return "$size-$headHash-$tailHash"
        }
    }

    private fun sha256Hex(md: MessageDigest, bytes: ByteArray, len: Int): String {
        md.reset()
        md.update(bytes, 0, len)
        val digest = md.digest()
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append("%02x".format(b))
        }
        return sb.toString()
    }

    private fun queryParam(session: IHTTPSession, key: String): String? {
        return session.parameters[key]?.firstOrNull()
    }

    private fun isAuthorized(session: IHTTPSession): Boolean {
        val headerToken = session.headers["x-token"]
        val queryToken = queryParam(session, "token")
        val token = headerToken ?: queryToken ?: return false
        return validTokens.contains(token)
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject? {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"] ?: return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun guessMimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "m4a", "mp4", "m4b" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "opus" -> "audio/ogg"
            "webm" -> "audio/webm"
            "lrc", "cue", "m3u", "m3u8" -> "text/plain; charset=utf-8"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }
    }

    private fun jsonResponse(status: Response.Status, obj: JSONObject): Response {
        val resp = newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    private fun jsonArrayResponse(status: Response.Status, arr: JSONArray): Response {
        val resp = newFixedLengthResponse(status, "application/json; charset=utf-8", arr.toString())
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    /**
     * 有界文件流：仅读取 [start, start + length) 区间，支持大文件分片与 Range 请求。
     */
    private class BoundedFileInputStream(
        file: File,
        start: Long,
        private var remaining: Long
    ) : InputStream() {
        private val fis = FileInputStream(file).apply {
            channel.position(start)
        }

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = fis.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = min(len.toLong(), remaining).toInt()
            val count = fis.read(b, off, toRead)
            if (count > 0) remaining -= count
            return count
        }

        @Throws(IOException::class)
        override fun close() {
            fis.close()
        }
    }
}
