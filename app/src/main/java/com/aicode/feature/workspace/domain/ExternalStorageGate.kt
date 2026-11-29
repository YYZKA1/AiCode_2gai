package com.aicode.feature.workspace.domain

import android.os.Environment
import java.io.File

/**
 * 共享存储（外部存储）的路径映射与安全边界。
 *
 * 文件工具默认把所有未识别的绝对路径当作容器内路径，落到 rootfs 下；
 * `/storage/emulated/0/...`、`/sdcard/...` 因此被误判为不存在。本类把它们映射到宿主真实路径，
 * 同时限制可访问范围，避免 AI 通过软链接或跨用户路径读写整个设备。
 *
 * 仅放行主存储公共目录；`Android/data`、`Android/obb`、其他用户（`/storage/emulated/10`）
 * 与非主卷（SD 卡 `/storage/XXXX-XXXX`）一律拒绝。
 */
object ExternalStorageGate {

    /** 主存储在容器视角下的标准路径。 */
    private const val PRIMARY_EMULATED = "/storage/emulated/0"

    /** 主存储宿主根目录；JVM 单测下 [Environment] 返回 null 时回退到标准路径。 */
    private fun primaryRoot(): String =
        runCatching { Environment.getExternalStorageDirectory()?.absolutePath }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: PRIMARY_EMULATED

    /**
     * 尝试把容器路径 [path] 解析为共享存储宿主文件。
     *
     * @return 命中共享存储时返回宿主文件；不属于共享存储（如 `/etc/hosts`）返回 null，交回 rootfs 规则。
     * @throws SecurityException 命中共享存储但落在禁止区域（其他用户、非主卷、Android/data、软链接逃逸）。
     */
    fun toHostFile(path: String): File? {
        val p = path.trimEnd('/').ifEmpty { "/" }
        val suffix = when {
            // resolveFile 会逐级调用本方法；这些父目录只用于路径遍历，不能当成越权目标拦截。
            p == "/storage" || p == "/storage/emulated" || p == "/storage/self" -> return null
            p == "/sdcard" || p.startsWith("/sdcard/") -> p.removePrefix("/sdcard")
            p == "/storage/self/primary" || p.startsWith("/storage/self/primary/") ->
                p.removePrefix("/storage/self/primary")
            p == "/mnt/sdcard" || p.startsWith("/mnt/sdcard/") -> p.removePrefix("/mnt/sdcard")
            p == PRIMARY_EMULATED || p.startsWith("$PRIMARY_EMULATED/") -> p.removePrefix(PRIMARY_EMULATED)
            // 其他用户目录：/storage/emulated/10、/storage/emulated/999
            p.startsWith("/storage/emulated/") -> throw denied(path, "仅允许当前用户的主存储")
            // 非主卷（SD 卡、U 盘）：/storage/XXXX-XXXX
            p.startsWith("/storage/") -> throw denied(path, "仅允许主存储")
            // 其他路径不属于共享存储，交回 rootfs 规则。
            else -> return null
        }
        val root = File(primaryRoot())
        val target = if (suffix.isEmpty()) root else File(root, suffix.removePrefix("/"))
        verify(target, path)
        return target
    }

    /** 校验最终路径仍在主存储公共目录内（软链接会先被 canonicalPath 展开）。 */
    private fun verify(target: File, original: String) {
        val canonicalRoot = canonical(File(primaryRoot()))
        val canonicalTarget = canonical(target)
        if (canonicalTarget != canonicalRoot && !canonicalTarget.startsWith("$canonicalRoot/")) {
            throw denied(original, "路径越出主存储")
        }
        val relative = canonicalTarget.removePrefix("$canonicalRoot/")
        if (relative == "Android/data" || relative.startsWith("Android/data/")) {
            throw denied(original, "不允许访问 Android/data")
        }
        if (relative == "Android/obb" || relative.startsWith("Android/obb/")) {
            throw denied(original, "不允许访问 Android/obb")
        }
    }

    private fun canonical(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath).replace('\\', '/')

    private fun denied(path: String, reason: String) =
        SecurityException("拒绝访问：$path（$reason）")
}
