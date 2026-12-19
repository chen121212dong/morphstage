package io.github.morphstage.app.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/** Host-side rootfs configuration access. Never follows guest symlinks on the host. */
internal object RootfsConfigFiles {
    fun ensureDirectory(root: File, relative: String): File {
        var path = root.toPath()
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Rootfs is not a regular directory: $root")
        }
        for (segment in relative.split('/').filter { it.isNotEmpty() }) {
            require(segment != "." && segment != ".." && !segment.contains('\\'))
            path = path.resolve(segment)
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(path)
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Guest directory is a symlink or not a directory: /$relative")
            }
        }
        return path.toFile()
    }

    private fun target(root: File, relative: String): File {
        val name = relative.substringAfterLast('/')
        require(name.isNotEmpty() && name != "." && name != ".." && !name.contains('\\'))
        return File(ensureDirectory(root, relative.substringBeforeLast('/', "")), name)
    }

    fun read(root: File, relative: String): String? {
        val path = target(root, relative).toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        val bytes = ByteArrayOutputStream()
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (bytes.size() + count > MAX_CONFIG_BYTES) throw IOException("Guest configuration is too large: $relative")
                bytes.write(buffer, 0, count)
            }
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    /** Replace the directory entry, including a dangling link, without truncating its target. */
    fun write(root: File, relative: String, text: String) {
        val destination = target(root, relative).toPath()
        val temporary = Files.createTempFile(destination.parent, ".morphstage-config-", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private const val MAX_CONFIG_BYTES = 64 * 1024
}
