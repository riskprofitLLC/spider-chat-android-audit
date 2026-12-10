package spider.chat.android.data

import spider.chat.domain.RoomOpsCodec

// Единый контракт шлюза файлового слоя ядра живёт в shared (spider.chat.domain.CoreFileGateway,
// F8 аудита); здесь — алиасы для совместимости импортов и реализация поверх uniffi.
typealias CoreFileGateway = spider.chat.domain.CoreFileGateway
typealias CompletedFile = spider.chat.domain.CoreFileGateway.CompletedFile

// Реальный шлюз файлового слоя ядра (C5 v2): только fileSendChunk/fileTakeCompleted/
// fileWantChunks; прогресс отправки живёт в домене и зовётся драйвером напрямую.
class UniffiCoreFileGateway : CoreFileGateway {
    override fun sendChunk(
        peerKeyHex: String, transferIdHex: String, index: Long, total: Long,
        blob: ByteArray, chainHash: ByteArray
    ) {
        uniffi.spider_core.fileSendChunk(
            RoomOpsCodec.hexToBytes(peerKeyHex),
            RoomOpsCodec.hexToBytes(transferIdHex),
            index.toULong(), total.toULong(), blob, chainHash
        )
    }

    override fun takeCompleted(): List<CompletedFile> =
        uniffi.spider_core.fileTakeCompleted().map { rec ->
            CompletedFile(
                transferIdHex = RoomOpsCodec.bytesToHex(rec.transferId),
                data = rec.data,
                finalHashHex = RoomOpsCodec.bytesToHex(rec.finalHash)
            )
        }

    override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) {
        uniffi.spider_core.fileWantChunks(
            RoomOpsCodec.hexToBytes(peerKeyHex),
            RoomOpsCodec.hexToBytes(transferIdHex),
            indices.map { it.toULong() }
        )
    }
}
