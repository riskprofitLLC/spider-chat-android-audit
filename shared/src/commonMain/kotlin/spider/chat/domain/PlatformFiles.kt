package spider.chat.domain

// Платформенный файловый слой для file-backed медиа (v5): минимальный набор операций.
// jvmMain и androidMain оба реализуют через java.io.File.

// Атомарная запись: tmp-файл + rename (crash между ними не портит целевой файл).
expect fun writeFileAtomic(path: String, bytes: ByteArray)

// Чтение файла; null — файла нет.
expect fun readFileBytes(path: String): ByteArray?

// Существует ли файл.
expect fun fileExists(path: String): Boolean

// Рекурсивное удаление каталога (для wipe); несуществующий каталог — ок.
expect fun deleteRecursively(path: String)

// Список относительных путей файлов в каталоге (рекурсивно); пусто — каталога нет.
expect fun listFilesRecursive(dir: String): List<String>

// Безопасное удаление файла: затирание содержимого нулями + удаление (wipe/seal-образ);
// несуществующий файл — ок.
expect fun secureDeleteFile(path: String)

// Ограничить доступ владельцем (0600) — для расшифрованного образа хранилища.
// На Android каталог app-private уже приватный — там no-op.
expect fun restrictToOwner(path: String)
