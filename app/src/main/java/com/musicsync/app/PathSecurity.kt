package com.musicsync.app

import java.io.File

/**
 * 路径安全校验工具：
 * 严格限制所有操作只能发生在选定的音乐根目录内部，防止路径穿越攻击。
 */
object PathSecurity {

    private val WINDOWS_DRIVE_REGEX = Regex("^[A-Za-z]:.*")

    /**
     * 将客户端传入的相对路径解析为根目录下的安全 File。
     * 若路径非法（绝对路径、包含 ..、包含 NUL 字节或越出根目录），返回 null。
     */
    fun resolveSafeRelativeFile(rootDir: File, rawRelPath: String?): File? {
        if (rawRelPath.isNullOrBlank()) return null
        if (rawRelPath.indexOf('\u0000') >= 0) return null
        if (rawRelPath.startsWith("/") || rawRelPath.startsWith("\\")) return null
        if (WINDOWS_DRIVE_REGEX.matches(rawRelPath)) return null

        // 统一斜杠并逐段检查，拒绝 "."、".." 和空段
        val normalized = rawRelPath.replace('\\', '/')
        val segments = normalized.split('/')
        if (segments.isEmpty()) return null
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") {
                return null
            }
        }

        return try {
            val rootCanonical = rootDir.canonicalPath
            val target = File(rootDir, segments.joinToString(File.separator))
            val targetCanonical = target.canonicalPath
            // 二次校验：规范化后的完整路径必须严格以 rootCanonical + "/" 开头
            if (!targetCanonical.startsWith(rootCanonical + File.separator)) {
                null
            } else {
                target
            }
        } catch (_: Exception) {
            null
        }
    }
}
