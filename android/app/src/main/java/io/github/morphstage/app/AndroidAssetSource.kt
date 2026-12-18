package io.github.morphstage.app

import android.content.res.AssetManager
import io.github.morphstage.app.runtime.RuntimeAssetSource
import java.io.InputStream

/** Reads packaged runtime assets from the APK `assets/` tree. */
class AndroidAssetSource(private val assets: AssetManager) : RuntimeAssetSource {
    override fun list(prefix: String): List<String> = listRecursive(prefix)

    override fun open(assetPath: String): InputStream = assets.open(assetPath)

    private fun listRecursive(path: String): List<String> {
        val children = runCatching { assets.list(path) }.getOrNull() ?: return emptyList()
        if (children.isEmpty()) return emptyList()
        val result = mutableListOf<String>()
        for (child in children) {
            val full = "$path/$child"
            val nested = runCatching { assets.list(full) }.getOrNull().orEmpty()
            if (nested.isNotEmpty()) {
                result.addAll(listRecursive(full))
            } else {
                result.add(full)
            }
        }
        return result
    }
}
