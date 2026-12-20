package com.musicsync.app

import android.content.res.AssetManager
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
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
    private val pairingCode: String,
    private val allowReverseSyncProvider: () -> Boolean,
    private val logger: (String) -> Unit
) : NanoHTTPD(port) {

    // 内存中的有效会话 Token 集合（不依赖 Cookie / localStorage）
    private val validTokens = ConcurrentHashMap.newKeySet<String>()
    private val random = SecureRandom()

    companion object {
        private const val FINGERPRINT_CHUNK_BYTES = 1024 * 1024 // 1 MiB
        private const val STREAM_BUFFER_SIZE = 64 * 1024 // 64 KiB

        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "wav", "m4a", "aac", "ogg", "opus",
            "wma", "alac", "ape", "aiff", "aif", "dsf", "dff",
            "wv", "mka", "m4b", "mp4", "webm"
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
            method == Method.GET && uri == "/api/list" -> handleList()
            method == Method.GET && uri == "/api/file" -> handleFileDownload(session)
            method == Method.POST && uri == "/api/fingerprint" -> handleFingerprint(session)
            method == Method.POST && uri == "/api/op" -> handleOp(session)
            method == Method.POST && uri == "/api/upload" -> handleUpload(session)
            else -> jsonResponse(Response.Status.NOT_FOUND, JSONObject().put("error", "Unknown API"))
        }
    }

    private fun serveIndexHtml(): Response {
        val bytes = assets.open("index.html").use { it.readBytes() }
        val resp = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", bytes.inputStream(), bytes.size.toLong())
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    private fun handleUnlock(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val code = body?.optString("code", "")?.trim() ?: ""
        if (code != pairingCode) {
            logger("配对码验证失败（收到: $code）")
            return jsonResponse(Response.Status.FORBIDDEN, JSONObject().put("error", "配对码错误"))
        }
        val token = generateToken()
        validTokens.add(token)
        logger("网页端配对成功，已下发会话 Token")
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("token", token)
                .put("allowReverseSync", allowReverseSyncProvider())
        )
    }

    private fun handleList(): Response {
        val rootDir = rootDirProvider()
        if (!rootDir.exists() || !rootDir.isDirectory || !rootDir.canRead()) {
            val msg = "音乐目录不可用或无读取权限: ${rootDir.absolutePath}"
            logger(msg)
            return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", msg))
        }

        val items = runBlocking(Dispatchers.IO) {
            val result = mutableListOf<JSONObject>()
            val rootCanonical = rootDir.canonicalPath
            scanDirectory(rootDir, rootCanonical, result)
            result
        }

        val arr = JSONArray()
        for (item in items) {
            arr.put(item)
        }
        logger("扫描完成，共发现 ${items.size} 个音频文件")
        return jsonArrayResponse(Response.Status.OK, arr)
    }

    private fun scanDirectory(dir: File, rootCanonical: String, out: MutableList<JSONObject>) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            val name = child.name
            // 跳过隐藏文件/文件夹及 .nomedia
            if (name.startsWith(".") || name.equals(".nomedia", ignoreCase = true)) {
                continue
            }
            if (child.isDirectory) {
                scanDirectory(child, rootCanonical, out)
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext in AUDIO_EXTENSIONS) {
                    val canonical = child.canonicalPath
                    if (canonical.startsWith(rootCanonical + File.separator)) {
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
    }

    private fun handleFileDownload(session: IHTTPSession): Response {
        val rel = session.parms["rel"]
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
            for (rel in relList) {
                val file = PathSecurity.resolveSafeRelativeFile(rootDir, rel) ?: continue
                if (file.exists() && file.isFile && file.canRead()) {
                    map.put(rel, computeFileFingerprint(file))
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
        val rel = session.parms["rel"]
        val rootDir = rootDirProvider()
        val targetFile = PathSecurity.resolveSafeRelativeFile(rootDir, rel)
            ?: return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "非法相对路径"))

        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength < 0) {
            return jsonResponse(Response.Status.BAD_REQUEST, JSONObject().put("error", "缺少 Content-Length"))
        }

        val parentDir = targetFile.parentFile
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs()) {
            return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", "无法创建目录"))
        }

        val tempFile = File(parentDir, ".tmp_upload_${System.nanoTime()}")
        try {
            val input = session.inputStream
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var remaining = contentLength
            FileOutputStream(tempFile).use { fos ->
                while (remaining > 0) {
                    val toRead = min(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read <= 0) break
                    fos.write(buffer, 0, read)
                    remaining -= read
                }
            }
            if (remaining != 0L) {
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
            logger("已接收电脑覆盖文件: $rel ($contentLength B)")
            return jsonResponse(Response.Status.OK, JSONObject().put("ok", true))
        } catch (e: Exception) {
            tempFile.delete()
            logger("接收上传失败 [$rel]: ${e.message}")
            return jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: "上传失败"))
        }
    }

    /**
     * 计算文件快速指纹：size + 前 1MiB SHA-256 + 后 1MiB SHA-256
     */
    private fun computeFileFingerprint(file: File): String {
        val size = file.length()
        val headLen = min(size, FINGERPRINT_CHUNK_BYTES.toLong()).toInt()
        val tailOffset = if (size > FINGERPRINT_CHUNK_BYTES) size - FINGERPRINT_CHUNK_BYTES else 0L
        val tailLen = (size - tailOffset).toInt()

        RandomAccessFile(file, "r").use { raf ->
            val headBuf = ByteArray(headLen)
            raf.seek(0)
            raf.readFully(headBuf)
            val headHash = sha256Hex(headBuf)

            val tailHash = if (tailOffset == 0L) {
                headHash
            } else {
                val tailBuf = ByteArray(tailLen)
                raf.seek(tailOffset)
                raf.readFully(tailBuf)
                sha256Hex(tailBuf)
            }
            return "$size-$headHash-$tailHash"
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun isAuthorized(session: IHTTPSession): Boolean {
        val headerToken = session.headers["x-token"]
        val queryToken = session.parms["token"]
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
