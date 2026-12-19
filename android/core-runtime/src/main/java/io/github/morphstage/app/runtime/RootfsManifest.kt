package io.github.morphstage.app.runtime

import com.google.gson.JsonParser
import java.io.IOException

class RootfsManifestException(message: String) : IOException(message)

/**
 * Validated rootfs download contract packaged at `assets/morphstage-runtime/rootfs-manifest.json`.
 * Stage 0 only accepts arm64-v8a glibc rootfs archives with a pinned SHA-256 and HTTPS mirrors.
 */
data class RootfsManifest(
    val version: String,
    val arch: String,
    val libc: String,
    val nodeVersion: String,
    val sha256: String,
    val mirrors: List<String>,
) {
    companion object {
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        // Accepts "24.x", "22.18", "22.18.0", "22.18+"; the trailing "+" means
        // "this version or newer" (Node.js engines often use the `22.18+` shorthand).
        private val NODE_SEMVER_REGEX = Regex("^(\\d+)\\.(?:(x)|(\\d+)(?:\\.(\\d+))?)\\+?$")

        /** Matches linux-kernel/package.json engines requirement: Node.js >= 22.18.0. */
        fun isSupportedNodeVersion(raw: String): Boolean {
            val match = NODE_SEMVER_REGEX.matchEntire(raw) ?: return false
            val major = match.groupValues[1].toIntOrNull() ?: return false
            if (major > 22) return true
            if (major < 22) return false
            val minor = match.groupValues[3].toIntOrNull() ?: return false
            return minor >= 18
        }

        fun parse(json: String): RootfsManifest {
            val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
                ?: throw RootfsManifestException("rootfs 清单未就绪（未发布镜像/待配置）：JSON 无效")
            val version = obj.get("version")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val arch = obj.get("arch")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val libc = obj.get("libc")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val nodeVersion = obj.get("nodeVersion")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val sha256 = obj.get("sha256")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val mirrors = runCatching {
                obj.getAsJsonArray("mirrors")
                    ?.mapNotNull { el -> el.takeIf { it.isJsonPrimitive }?.asString?.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()
            }.getOrDefault(emptyList())

            if (version.isEmpty()) {
                throw RootfsManifestException("rootfs 清单未就绪（未发布镜像/待配置）：缺少 version")
            }
            if (arch != "arm64-v8a") {
                throw RootfsManifestException("rootfs 清单架构不匹配：期望 arm64-v8a，实际 $arch")
            }
            if (libc != "glibc") {
                throw RootfsManifestException("rootfs 清单 libc 不匹配：期望 glibc，实际 $libc")
            }
            if (!isSupportedNodeVersion(nodeVersion)) {
                throw RootfsManifestException("rootfs 清单 Node 版本不支持：期望 >=22.18，实际 $nodeVersion")
            }
            if (!SHA256_REGEX.matches(sha256)) {
                // An empty sha256 is the expected placeholder until the cloud rootfs release exists.
                throw RootfsManifestException("rootfs 清单未就绪（未发布镜像/待配置）：sha256 必须是 64 位小写十六进制")
            }
            if (mirrors.isEmpty()) {
                throw RootfsManifestException("rootfs 清单未就绪（未发布镜像/待配置）：mirrors 为空")
            }
            if (mirrors.any { !it.startsWith("https://") }) {
                throw RootfsManifestException("rootfs 清单镜像必须使用 HTTPS：$mirrors")
            }
            return RootfsManifest(version, arch, libc, nodeVersion, sha256, mirrors)
        }
    }
}
