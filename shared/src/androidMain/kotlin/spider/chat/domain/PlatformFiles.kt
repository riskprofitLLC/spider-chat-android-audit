package spider.chat.domain

import java.io.File

actual fun writeFileAtomic(path: String, bytes: ByteArray) {
    val target = File(path)
    target.parentFile?.mkdirs()
    val tmp = File(path + ".tmp")
    tmp.writeBytes(bytes)
    if (target.exists()) target.delete()
    tmp.renameTo(target)
}

actual fun readFileBytes(path: String): ByteArray? =
    File(path).takeIf { it.isFile }?.readBytes()

actual fun fileExists(path: String): Boolean = File(path).isFile

actual fun deleteRecursively(path: String) {
    File(path).deleteRecursively()
}

actual fun listFilesRecursive(dir: String): List<String> {
    val root = File(dir)
    if (!root.isDirectory) return emptyList()
    return root.walkTopDown().filter { it.isFile }
        .map { root.toPath().relativize(it.toPath()).toString() }.toList()
}

actual fun secureDeleteFile(path: String) {
    val f = File(path)
    if (!f.isFile) return
    runCatching {
        val len = f.length()
        if (len > 0) {
            java.io.RandomAccessFile(f, "rw").use { raf ->
                val zeros = ByteArray(minOf(len, 1L shl 20).toInt())
                var written = 0L
                while (written < len) {
                    val n = minOf(zeros.size.toLong(), len - written).toInt()
                    raf.write(zeros, 0, n)
                    written += n
                }
            }
        }
    }
    f.delete()
}

// Каталог app-private уже приватный — отдельного chmod не нужно.
actual fun restrictToOwner(path: String) {}
