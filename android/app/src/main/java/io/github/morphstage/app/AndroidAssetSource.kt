package io.github.morphstage.app

import android.content.res.AssetManager
import io.github.morphstage.app.runtime.RuntimeAssetSource
import java.io.InputStream

/** Reads packaged runtime assets from the APK `assets/` tree. */
class AndroidAssetSource(private val assets: AssetManager) : RuntimeAssetSource {
    override fun list(prefix: String): List<String> = listRecursive(prefix, 0)

    override fun open(assetPath: String): InputStream = assets.open(assetPath)

    private fun listRecursive(path: String, depth: Int): List<String> {
        if (depth > MAX_DEPTH) return emptyList()
        val children = runCatching { assets.list(path) }.getOrNull() ?: return emptyList()
        if (children.isEmpty()) return emptyList()
        val result = mutableListOf<String>()
        for (child in children) {
            val full = if (path.isEmpty()) child else "$path/$child"
            // assets.list() returns an empty array both for files and for empty directories.
            // Probe open() first: success means a readable file; empty directories are skipped.
            val isReadableFile = runCatching { assets.open(full).use { } }.isSuccess
            if (isReadableFile) {
                result.add(full)
                continue
            }
            val nested = runCatching { assets.list(full) }.getOrNull().orEmpty()
            if (nested.isNotEmpty()) {
                result.addAll(listRecursive(full, depth + 1))
            }
        }
        return result
    }

    companion object {
        private const val MAX_DEPTH = 32
    }
}
