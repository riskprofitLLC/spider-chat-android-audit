package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

// BLOCKER #24: stale uniffi-биндинги относительно libspider_core.so должны давать
// громкий actionable отказ, а не крипто-краш. Плюс: bindings после перегенерации
// содержат checksum-функции по всем экспортам (рост ядра покрыт).
class BindingsFreshnessTest {

    // Сбой инициализации шлюза оборачивается в сообщение с командой перегенерации.
    @Test
    fun staleBindingsFailLoudAndActionable() {
        val e = assertThrows(IllegalStateException::class.java) {
            SpiderCoreRuntime.createCoreGatewaySafely {
                throw RuntimeException("UniFFI API checksum mismatch for function call_envelope_build")
            }
        }
        assertTrue(e.message!!.contains("checksum mismatch"), e.message)
        assertTrue(e.message!!.contains("gen-bindings.sh"), "сообщение actionable: ${e.message}")
        assertTrue(e.message!!.contains("BLOCKER #24"))
        assertEquals("UniFFI API checksum mismatch for function call_envelope_build", e.cause?.message)
    }

    // Успешная инициализация проходит без обёртки.
    @Test
    fun successfulInitPassesThrough() {
        assertEquals("ok", SpiderCoreRuntime.createCoreGatewaySafely { "ok" })
    }

    // Перегенерированные биндинги содержат checksum-константы для экспортов ядра
    // (сегодня 31 уникальная функция, 62 упоминания incl. file/call-экспорты F-z55).
    @Test
    fun regeneratedBindingsCoverCoreExports() {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "shared/generated/uniffi").isDirectory) dir = dir.parentFile
        val bindings = File(dir, "shared/generated/uniffi/uniffi/spider_core/spider_core.kt").readText()
        val checksums = Regex("uniffi_spider_core_checksum_func_[a-z_]+").findAll(bindings).map { it.value }.toSet()
        assertTrue(checksums.size >= 30, "checksum-функций: ${checksums.size}")
        for (export in listOf("call_envelope_build", "call_signal_encode", "file_send_chunk", "file_take_completed", "file_want_chunks", "sf_seal_blob")) {
            assertTrue(checksums.any { it.endsWith(export) }, "checksum для $export")
        }
    }
}
