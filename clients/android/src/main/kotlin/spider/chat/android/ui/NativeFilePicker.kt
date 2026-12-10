package spider.chat.android.ui

import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import spider.chat.domain.RoomOpsCodec
import java.io.File
import java.security.MessageDigest

// Результат выбора через нативный пикер: content Uri + имя + размер (байт) +
// SHA-256 содержимого (final_hash для media_ref; null — поток не прочитан) +
// путь к кэш-копии содержимого — из него реальная отправка читает байты файла.
data class PickedFile(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val sha256Hex: String?,
    val cachePath: String? = null
)

// Нативный пикер файлов Android: системный Intent ACTION_OPEN_DOCUMENT.
// Результат — content://-Uri; чтение через ContentResolver стороны вызова
// (временное разрешение на чтение выдаётся системой вместе с Uri).
// Скелет медиа-слоя: копия содержимого во временный файл кэша synchronously
// в колбэке результата пикера.
class NativeFilePicker(
    private val activity: ComponentActivity,
    private val onPicked: (PickedFile) -> Unit
) {

    private val launcher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { pickedUri -> onPicked(readFileInfo(activity, pickedUri)) }
        }

    fun pick() = launcher.launch(arrayOf("*/*"))

    // Имя через DISPLAY_NAME, размер — копия потока во временный файл кэша.
    private fun readFileInfo(activity: ComponentActivity, uri: Uri): PickedFile {
        val resolver = activity.contentResolver
        val name = resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor != null && cursor.moveToFirst()) {
                cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            } else {
                "файл"
            }
        } ?: "файл"

        var size = -1L
        var hash: String? = null
        var cachePath: String? = null
        resolver.openInputStream(uri)?.use { input ->
            val file = File(activity.cacheDir, "spider-pick-${SystemClock.elapsedRealtime()}")
            cachePath = file.absolutePath
            // Один проход: копия в кэш и параллельный SHA-256 — содержимое читаем once.
            val digest = MessageDigest.getInstance("SHA-256")
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                }
            }
            size = file.length()
            hash = RoomOpsCodec.bytesToHex(digest.digest())
        }
        return PickedFile(uri, name, size, hash, cachePath)
    }
}
