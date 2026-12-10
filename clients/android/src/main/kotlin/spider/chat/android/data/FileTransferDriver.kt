package spider.chat.android.data

import spider.chat.domain.CoreError
import spider.chat.domain.CoreGateway
import spider.chat.domain.MediaChunkGapPlanner
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.MediaResumePlanner
import spider.chat.domain.StorageRepository
import spider.chat.domain.toTransferInterrupt
import spider.chat.domain.DomainResult
import spider.chat.domain.SendLogJournal
import spider.chat.domain.MediaTransferLifecycle
import spider.chat.domain.TransferInterrupt
import spider.chat.domain.TransferPhase
import spider.chat.domain.TransferSignal
import spider.chat.domain.TransferSnapshot
import spider.chat.domain.toMediaStatus
import spider.chat.domain.toTransferPhaseOrNull
import java.security.MessageDigest

// Драйвер передачи файлов поверх файлового слоя ядра (F-z55): чанки уходят через
// core fileSendChunk с цепочкой хешей, завершённые сборки забираются через
// fileTakeCompleted и складываются через шов MediaChunkStore; докачка после
// прерывания — fileWantChunks ровно по недостающим индексам. Прогресс — из записи
// в хранилище, которую обновляют события ядра (core state), а не локальные догадки.
class FileTransferDriver(
    private val storage: StorageRepository,
    private val gateway: CoreFileGateway?,
    private val chunkStore: MediaChunkStore,
    // Durable-прогресс исходящих передач (§Ф5): переживает смерть процесса,
    // возобновление продолжает с первого незасланного чанка.
    private val outgoingResumeStore: OutgoingMediaResumeStore? = null,
    // Доменный шлюз для прогресса отправки (§Ф5): единственная точка прогресса —
    // общий CoreGateway (b956859e), в клиентском файловом шлюзе функций прогресса
    // нет намеренно (паритет с десктопом, A5 2081c665).
    private val progressGateway: CoreGateway? = null,
    // Журнал отправки ядра (§Ф5, C5 v3): байты export_send_log переживают рестарт;
    // null — путь не активен.
    private val sendLogJournal: SendLogJournal? = null,
    private val logDebug: (String) -> Unit = {}
) {
    // Байты исходящих передач (§Ф5): держим их в памяти процесса, чтобы после
    // паузы докачка шла по недостающим индексам записи, а не повтор с нуля.
    private val outgoingData = mutableMapOf<String, ByteArray>()

    // Хеш цепи по индексу чанка (§Ф5): прерванная отправка продолжается с верного
    // prevHash — иначе ядро отвергло бы чанк после возобновления.
    private val chainHashes = mutableMapOf<String, MutableMap<Int, ByteArray>>()

    // Пиры исходящих передач (§Ф5): обрыв именно их канала приостанавливает отправку.
    private val outgoingPeers = mutableMapOf<String, String>()

    // Передачи, чей сохранённый прогресс уже влит в реестр ядра этого процесса
    // (§Ф5): повторный влив на каждую отправку был бы шумом по каналу команд.
    private val restoredIntoCore = mutableSetOf<String>()

    // Отказы возобновления для UI (§Ф5): отказ ядра по C7 — с причиной.
    private val resumeRefusals = mutableMapOf<String, String>()

    // Разослать файл пиру чанками через ядро; возвращает transferId.
    fun sendFile(peerKeyHex: String, transferIdHex: String, data: ByteArray): Boolean {
        val g = gateway ?: return false
        val chunkSize = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toLong()
        val total = ((data.size + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
        outgoingData[transferIdHex] = data
        outgoingPeers[transferIdHex] = peerKeyHex
        // Машина переходов общей модели (§Ф5): заявленный объём — инициация,
        // каждый ушедший чанк — рост прогресса множеством принятых индексов.
        var snapshot = snapshots[transferIdHex] ?: startTransfer(transferIdHex, total) ?: return false
        // Вливаем сохранённый прогресс в реестр ядра (§Ф5 durable-resume): после
        // рестарта приложения реестр ядра пуст, а прогресс живёт вне его (C6).
        restoreProgressIntoCore(peerKeyHex, transferIdHex)
        // Долгий рестарт (§Ф5 durable-resume): ушедшие чанки берём из durable-записи,
        // иначе возобновление после смерти процесса слало бы файл заново.
snapshot = seedSentFromDurable(snapshot, transferIdHex, data) ?: return false
        // Пауза и отказ снимаются только явным действием (§Ф5): возобновление
        // сохраняет прогресс, повтор после отказа — осознанный выбор пользователя.
        snapshot = when (snapshot.phase) {
            TransferPhase.PAUSED -> advance(snapshot, TransferSignal.Resume) ?: return false
            TransferPhase.FAILED -> advance(snapshot, TransferSignal.Retry) ?: return false
            else -> snapshot
        }
        for (index in 0 until total) {
            // Внешнее воздействие посреди цикла (§Ф5): пауза или отказ читаются из
            // снимка заново — иначе локальная копия переписала бы их обратно и
            // отправка продолжилась бы после объявленного обрыва.
            val live = snapshots[transferIdHex] ?: break
            if (live.phase == TransferPhase.PAUSED || live.phase == TransferPhase.FAILED) {
                logDebug("file send stopped mid-flight: ${live.phase}")
                return false
            }
            // Ушедшие индексы не шлём повторно (§Ф5): докачка по плану,
            // а не передача файла заново.
            if (index in live.receivedIndices) continue
            val from = (index * chunkSize).toInt()
            val to = minOf(data.size, from + chunkSize.toInt())
            val blob = data.copyOfRange(from, to)
            val chainHash = nextChainHash(transferIdHex, index, blob)
            try {
                g.sendChunk(peerKeyHex, transferIdHex, index.toLong(), total.toLong(), blob, chainHash)
            } catch (e: Exception) {
                logDebug("file send chunk $index failed: ${e.message}")
                // Отказ с причиной в таксономии домена (§Ф5), не немой FAILED.
                // Классификация исключения шлюза — общая функция домена (§Ф5).
                failTransfer(live, transferIdHex, e.toTransferInterrupt())
                return false
            }
            // Пауза или отказ могли прийти посреди отправки этого чанка (§Ф5):
            // снимок перечитывается — иначе цикл переписал бы внешнюю паузу обратно.
            val after = snapshots[transferIdHex] ?: live
            if (after.phase == TransferPhase.PAUSED || after.phase == TransferPhase.FAILED) {
                logDebug("file send stopped mid-flight: ${after.phase}")
                return false
            }
            // Ушедший чанк — прогресс наружу (§Ф5): байты битмапа берём из реестра
            // ядра (единственный авторитет отправки) и пишем в журнал; после смерти
            // процесса возобновление продолжит с этого места, а не начнёт файл заново.
            persistExportedProgress(peerKeyHex, transferIdHex)
            chainHashes.getOrPut(transferIdHex) { mutableMapOf() }[index] = chainHash
            snapshot = advance(after, TransferSignal.Chunk(index)) ?: return false
        }
        // Завершение только при полном наборе чанков (§Ф5).
        if (advance(snapshot, TransferSignal.Complete(hashVerified = true)) == null) return false
        // Передача доправлена (§Ф5): возобновлять нечего — запись из журнала убираем.
        outgoingResumeStore?.close(transferIdHex)
        sendLogJournal?.persist(force = true)
        markStatus(transferIdHex, MediaStatus.RECEIVED, total, total)
        return true
    }

    // Регистрация исходящей передачи (§Ф5): запись с media_id и заявленным объёмом —
    // по ней UI находит реальный прогресс, а причина остановки видна в таксономии
    // домена. Повторная регистрация прогресс не сбрасывает.
    fun registerOutgoing(
        transferIdHex: String,
        mediaIdHex: String,
        totalSizeBytes: Long,
        totalChunks: Int,
        peerKeyHex: String? = null
    ): Boolean {
        if (peerKeyHex != null) outgoingPeers[transferIdHex] = peerKeyHex
        if (snapshots[transferIdHex] != null && storage.mediaTransfer(transferIdHex) != null) return true
        // Durable-запись исходящей передачи (§Ф5): конфликт объёма — отказ с причиной,
        // регистрация не молчит о рассогласовании.
        when (val r = outgoingResumeStore?.open(
            transferIdHex,
            peerKeyHex ?: "",
            mediaIdHex,
            totalChunks,
            totalSizeBytes
        )) {
            is DomainResult.Error -> {
                logDebug("outgoing resume refused ${transferIdHex.take(8)}: ${r.error.message}")
                return false
            }
            else -> Unit
        }
        val started = startTransfer(transferIdHex, totalChunks.coerceAtLeast(0)) ?: return false
        storage.saveMediaTransfer(
            MediaTransferRecord(
                transferId = transferIdHex,
                mediaId = mediaIdHex,
                totalSizeBytes = totalSizeBytes,
                totalChunks = totalChunks,
                receivedChunks = 0,
                status = started.phase.toMediaStatus(),
                createdAtMs = nowMs(),
                updatedAtMs = nowMs()
            )
        )
        return true
    }

    // Приостановка исходящих передач пира (§Ф5): обрыв канала посреди отправки —
    // явная пауза с причиной и сохранённым прогрессом, не молчаливый отказ.
    fun pauseOutgoingOfPeer(peerKeyHex: String): List<String> {
        val pausedIds = mutableListOf<String>()
        for ((id, peer) in outgoingPeers) {
            if (peer != peerKeyHex) continue
            val snap = snapshots[id] ?: continue
            if (snap.phase != TransferPhase.IN_FLIGHT && snap.phase != TransferPhase.INITIATED) continue
            advance(snap, TransferSignal.Pause(TransferInterrupt.CHANNEL_LOST))
            interrupts[id] = TransferInterrupt.CHANNEL_LOST
            // Пауза отображается в RECEIVING (§Ф5): durable-запись говорит то же,
            // что и фаза машины,- иначе UI показал бы «в полёте» после обрыва.
            markStatus(id, MediaStatus.RECEIVING)
            pausedIds += id
            logDebug("file paused: $id reason=channel_lost")
        }
        return pausedIds
    }

    // Возобновление исходящих передач пира (§Ф5): докачка по недостающим индексам
    // записи — уже ушедшие чанки не шлём повторно. Байты держим в памяти процесса;
    // если их нет (перезапуск), передачу не воскрешаем молча — это решение UI.
    fun resumeOutgoingOfPeer(peerKeyHex: String): List<String> {
        val resumed = mutableListOf<String>()
        for ((id, peer) in outgoingPeers) {
            if (peer != peerKeyHex) continue
            val data = outgoingData[id] ?: continue
            if (sendFile(peerKeyHex, id, data)) resumed += id
        }
        return resumed
    }

    // Незавершённые durable-записи исходящих передач (§Ф5): по ним UI показывает,
    // с какого чанка передача продолжена, а не что она начата заново.
    fun outgoingResumes(): Map<String, OutgoingResumeEntry> =
        outgoingResumeStore?.incompleteEntries()?.associateBy { it.transferIdHex } ?: emptyMap()

    // Отказы возобновления для UI (§Ф5): повреждение журнала и отказ ядра по C7 —
    // с причиной в таксономии домена, а не молчаливый старт файла с нуля.
    fun outgoingResumeRefusals(): Map<String, String> =
        (outgoingResumeStore?.corruptionReasons() ?: emptyMap()) + resumeRefusals

    // Посев ушедших индексов из durable-журнала (§Ф5): снимок машины продолжается
    // с верного места, повторная отправка ушедших чанков исключена. Индекс вне
    // заявленного объёма отбрасывается — иначе машина получила бы невалидный набор.
    private fun seedSentFromDurable(
        snapshot: TransferSnapshot,
        transferIdHex: String,
        data: ByteArray
    ): TransferSnapshot? {
        val durable = outgoingResumeStore?.sentIndicesOf(transferIdHex) ?: return snapshot
        if (durable.isEmpty()) return snapshot
        val known = durable.filter { it in 0 until snapshot.totalChunks }.toSet()
        if (known.isEmpty() || snapshot.receivedIndices.containsAll(known)) return snapshot
        // Цепь хешей ушедшего префикса пересчитывается от нулей (§Ф5): приёмная
        // сторона сверяет chain_hash каждого ожидаемого чанка, поэтому продолжение
        // после рестарта отправителя без пересчёта было бы отвергнуто как порча.
        rebuildChainPrefix(transferIdHex, data, known.max())
        // Засеянный снимок возвращается в карту: цикл отправки читает фазу и набор
        // индексов из неё, поэтому незасеянная копия слала бы файл заново.
        val seeded = snapshot.copy(receivedIndices = snapshot.receivedIndices + known)
        snapshots[transferIdHex] = seeded
        return seeded
    }

    // Пересчёт цепи хешей префикса ушедших чанков (§Ф5): hash(i) =
    // sha256(hash(i-1) || blob(i)), hash(-1) — нули. Байты файла известны на
    // момент отправки, поэтому цепь восстанавливается детерминированно.
    private fun rebuildChainPrefix(transferIdHex: String, data: ByteArray, upTo: Int) {
        val chunkSize = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt()
        val totalChunksOfData = ((data.size + chunkSize - 1) / chunkSize).coerceAtLeast(1)
        val map = chainHashes.getOrPut(transferIdHex) { mutableMapOf() }
        var prev = ByteArray(32)
        for (index in 0..minOf(upTo, totalChunksOfData - 1)) {
            val from = index * chunkSize
            if (from >= data.size) break
            val to = minOf(data.size, from + chunkSize)
            val hash = sha256(prev + data.copyOfRange(from, to))
            map[index] = hash
            prev = hash
        }
    }

    // Вливание сохранённого прогресса в реестр ядра (§Ф5 durable-resume): байты из
    // журнала вливаются один раз за процесс; отказ ядра по C7 виден UI с причиной,
    // передача продолжается с известного клиенту места — файл не теряется молча.
    private fun restoreProgressIntoCore(peerKeyHex: String, transferIdHex: String) {
        if (transferIdHex in restoredIntoCore) return
        val saved = outgoingResumeStore?.bitmapBytesOf(transferIdHex) ?: return
        when (val r = restoreSentProgress(peerKeyHex, transferIdHex, saved)) {
            is DomainResult.Error -> {
                val reason = r.error.message ?: "ядро отвергло сохранённый прогресс"
                logDebug("outgoing resume refused ${transferIdHex.take(8)}…: $reason")
                resumeRefusals[transferIdHex] = reason
            }
            is DomainResult.Success -> {
                restoredIntoCore += transferIdHex
                // Номер чанка продолжения называет ядро (§Ф5): авторитет прогресса —
                // его реестр, клиент лишь логирует согласие с журналом.
                val fromCore = resumeFromChunkOf(peerKeyHex, transferIdHex)
                logDebug(
                    "outgoing resume restored ${transferIdHex.take(8)}… core=$fromCore " +
                        "journal=${outgoingResumeStore?.resumeFromOf(transferIdHex)}"
                )
            }
        }
    }

    // Сохранение прогресса отправки наружу (§Ф5 durable-resume): битмап ушедших
    // чанков выгружается из реестра ядра и пишется в журнал — свой набор индексов
    // клиент не ведёт. Отказ записи только логируется: отправка не рвётся из-за
    // журнала, но возобновление потеряет этот чанк.
    private fun persistExportedProgress(peerKeyHex: String, transferIdHex: String) {
        sendLogJournal?.persist()
        val bytes = exportSentProgress(peerKeyHex, transferIdHex) ?: return
        when (val r = outgoingResumeStore?.recordExported(transferIdHex, bytes)) {
            is DomainResult.Error ->
                logDebug("outgoing resume record refused ${transferIdHex.take(8)}…: ${r.error.message}")
            else -> Unit
        }
    }

    // Следующий хеш цепи (§Ф5): sha256(prev || blob), prev — хеш предыдущего
    // ушедшего чанка либо нули на старте; после паузы цепь продолжается с него же.
    private fun nextChainHash(transferIdHex: String, index: Int, blob: ByteArray): ByteArray {
        val prev = chainHashes[transferIdHex]?.get(index - 1) ?: ByteArray(32)
        return sha256(prev + blob)
    }

    // Забрать завершённые из ядра: сложить чанки через шов и пометить запись.
    // Возвращает transferId завершённых передач.
    fun pollCompleted(): List<String> {
        val g = gateway ?: return emptyList()
        val done = mutableListOf<String>()
        for (file in g.takeCompleted()) {
            chunkStore.saveChunk(file.transferIdHex, 0, file.data, System.currentTimeMillis())
            completeTransfer(file.transferIdHex)
            done += file.transferIdHex
            logDebug("file completed: ${file.transferIdHex.take(8)} bytes=${file.data.size}")
        }
        return done
    }

    // Переподключение пира (в т.ч. после рестарта отправителя): по всем незавершённым
    // входящим передачам от него — wantChunks по недостающим чанкам. Состояние передач
    // живёт в durable storage, поэтому «рестарт» клиента или отправителя не теряет его.
    fun onPeerReconnected(peerKeyHex: String) {
        resumeRecords(storage.mediaTransfersByStatus(MediaStatus.RECEIVING), peerKeyHex)
    }

    // Докачка записей хранилища после рестарта/обрыва (§Ф5): план строит общий
    // планировщик домена по durable-счётчику записи — префикс «have» больше не
    // считается локально, допущение префикса помечено в плане (assumesPrefix),
    // отказ рассогласования прогресса громкий, а не молчаливый.
    fun resumeRecords(records: List<MediaTransferRecord>, peerKeyHex: String) {
        for (t in records) {
            if (t.status != MediaStatus.RECEIVING || t.totalChunks <= 0) continue
            when (val r = MediaResumePlanner.planFromCounter(t)) {
                is DomainResult.Error ->
                    logDebug("resume refused ${t.transferId.take(8)}: ${r.error.message}")
                is DomainResult.Success -> resumePlan(peerKeyHex, r.value)
            }
        }
    }

    // Докачка по плану общего планировщика (§Ф5): want уходит по всем недостающим
    // индексам плана одной порцией — повторный триггер для следующей порции
    // nextWantBatch на клиенте пока не построен, поэтому шлём недостающее целиком.
    private fun resumePlan(peerKeyHex: String, plan: spider.chat.domain.MediaResumePlan) {
        val g = gateway ?: return
        if (plan.missingIndices.isEmpty()) return
        g.wantChunks(peerKeyHex, plan.transferIdHex, plan.missingIndices.map { it.toLong() })
        logDebug(
            "file resume: ${plan.transferIdHex.take(8)} missing=${plan.missingIndices.size}/" +
                "${plan.totalChunks} assumesPrefix=${plan.assumesPrefix}"
        )
    }

    // Докачка после прерывания по известным индексам: набор недостающих считает
    // общий планировщик чанков домена (§Ф5), want уходит ровно по ним.
    fun resumeMissing(peerKeyHex: String, transferIdHex: String, have: Set<Int>, total: Int) {
        val g = gateway ?: return
        val missing = MediaChunkGapPlanner.missingIndices(total, have)
        if (missing.isEmpty()) return
        g.wantChunks(peerKeyHex, transferIdHex, missing.map { it.toLong() })
        logDebug("file resume: ${transferIdHex.take(8)} missing=${missing.size}/$total")
    }

    // Прогресс из core state: запись в хранилище обновляется событиями ядра.
    fun progressOf(transferIdHex: String): MediaTransferRecord? = storage.mediaTransfer(transferIdHex)

    // --- Машина переходов общей модели (§Ф5) на пути отправки ---

    // Снимки цикла по передачам: отправщик знает индексы чанков, поэтому ведёт
    // машину по сигналам Start/Chunk/Complete/Fail, а не по догадкам.
    private val snapshots = mutableMapOf<String, TransferSnapshot>()

    // Причины остановки отправки (§Ф5): отказ без причины запрещён.
    private val interrupts = mutableMapOf<String, TransferInterrupt>()

    // Фаза цикла передачи (§Ф5): снимок машины на пути отправки либо фаза из
    // статуса записи хранилища — общее отображение домена.
    fun phaseOf(transferIdHex: String): TransferPhase? =
        snapshots[transferIdHex]?.phase
            ?: storage.mediaTransfer(transferIdHex)?.status?.toTransferPhaseOrNull()

    // Причина остановки отправки для UI (§Ф5).
    fun interruptOf(transferIdHex: String): TransferInterrupt? = interrupts[transferIdHex]

    // Инициация передачи: заявленный объём -> фаза INITIATED.
    private fun startTransfer(transferIdHex: String, total: Int): TransferSnapshot? =
        when (val r = MediaTransferLifecycle.apply(null, TransferSignal.Start(total), nowMs())) {
            is DomainResult.Error -> {
                logDebug("transfer start refused: ${r.error.message}")
                null
            }
            is DomainResult.Success ->
                r.value.copy(transferId = transferIdHex).also { snapshots[transferIdHex] = it }
        }

    // Шаг машины: недопустимый переход — явный отказ, снимок не двигается.
    private fun advance(snapshot: TransferSnapshot, signal: TransferSignal): TransferSnapshot? =
        when (val r = MediaTransferLifecycle.apply(snapshot, signal, nowMs())) {
            is DomainResult.Error -> {
                logDebug("transfer lifecycle refused: ${r.error.message}")
                null
            }
            is DomainResult.Success ->
                r.value.also { snapshots[it.transferId] = it }
        }

    // Останов с причиной (§Ф5): снимок уходит в FAILED, причина видна UI.
    private fun failTransfer(snapshot: TransferSnapshot, transferIdHex: String, reason: TransferInterrupt) {
        // Отказ — тоже точка выгрузки журнала (§Ф5): ядро держит блобы для докачки.
        sendLogJournal?.persist(force = true)
        advance(snapshot.copy(transferId = transferIdHex), TransferSignal.Fail(reason))
        interrupts[transferIdHex] = reason
        markStatus(transferIdHex, MediaStatus.FAILED)
    }

    // Завершение из ядра (§Ф5): полный набор чанков сверен машиной.
    private fun completeTransfer(transferIdHex: String) {
        snapshots[transferIdHex]?.let { snap ->
            advance(snap, TransferSignal.Complete(hashVerified = true))
        }
        markStatus(transferIdHex, MediaStatus.RECEIVED)
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun markStatus(transferIdHex: String, status: MediaStatus, received: Int = 0, total: Int = 0) {
        val existing = storage.mediaTransfer(transferIdHex)
        val now = System.currentTimeMillis()
        storage.saveMediaTransfer(
            MediaTransferRecord(
                transferId = transferIdHex,
                mediaId = existing?.mediaId ?: "",
                totalSizeBytes = existing?.totalSizeBytes ?: 0L,
                totalChunks = if (total > 0) total else existing?.totalChunks ?: 0,
                receivedChunks = if (received > 0) received else existing?.receivedChunks ?: 0,
                status = status,
                createdAtMs = existing?.createdAtMs ?: now,
                updatedAtMs = now
            )
        )
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    // Байты битмапа ушедших чанков из доменного шлюза (§Ф5): null — передача ядру
    // неизвестна либо доменный шлюз прогресса не подключён.
    private fun exportSentProgress(peerKeyHex: String, transferIdHex: String): ByteArray? {
        val gw = progressGateway ?: return null
        val peer = progressKey(peerKeyHex) ?: return null
        val tid = progressKey(transferIdHex) ?: return null
        return gw.fileExportSentProgress(peer, tid)
    }

    // Влить сохранённый битмап обратно в ядро (§Ф5); отказ по C7 — с причиной
    // для UI, молчаливого старта с нуля здесь нет намеренно.
    private fun restoreSentProgress(
        peerKeyHex: String,
        transferIdHex: String,
        bitmap: ByteArray
    ): DomainResult<Unit> {
        val gw = progressGateway ?: return DomainResult.Error(
            CoreError.Protocol.BadEnvelope("доменный шлюз ядра не подключён")
        )
        val peer = progressKey(peerKeyHex) ?: return DomainResult.Error(
            CoreError.Protocol.BadEnvelope("некорректный hex-адрес пира")
        )
        val tid = progressKey(transferIdHex) ?: return DomainResult.Error(
            CoreError.Protocol.BadEnvelope("некорректный hex-адрес передачи")
        )
        val r = gw.fileRestoreSentProgress(peer, tid, bitmap)
        // Отказ ядра по C7 (битые байты, конфликт объёма) — с причиной для UI.
        return if (r is DomainResult.Error) DomainResult.Error(reasonOf(r.error)) else r
    }

    // Номер чанка продолжения называет ядро по влитому прогрессу (§Ф5): своей
    // арифметики первого незасланного чанка клиент не держит.
    private fun resumeFromChunkOf(peerKeyHex: String, transferIdHex: String): Long? {
        val gw = progressGateway ?: return null
        val peer = progressKey(peerKeyHex) ?: return null
        val tid = progressKey(transferIdHex) ?: return null
        return gw.fileResumeFromChunk(peer, tid)?.toLong()
    }

    // Hex-адрес для доменного шлюза прогресса (§Ф5): мусор в аргументе — отказ с
    // записью в лог, иначе шлюз ответил бы на заведомо невалидном адресе.
    private fun progressKey(hex: String): ByteArray? =
        try {
            RoomOpsCodec.hexToBytes(hex)
        } catch (e: Exception) {
            logDebug("file progress refused: некорректный hex-адрес")
            null
        }
}

// Причина отказа восстановления прогресса для UI (§Ф5): класс ошибки оставляем
// доменный, а пустой текст варианта CoreException (известная потеря экспорта)
// дополняем по существу — битые байты или конфликт объёма.
private fun reasonOf(error: CoreError): CoreError {
    val text = error.message
    if (!text.isNullOrBlank()) return error
    return when (error) {
        is CoreError.Protocol.BadEnvelope ->
            CoreError.Protocol.BadEnvelope("ядро отвергло сохранённый прогресс: битые байты или конфликт объёма")
        is CoreError.Transport.NoRoute ->
            CoreError.Transport.NoRoute("ядро недоступно для восстановления прогресса")
        is CoreError.Transport.Timeout ->
            CoreError.Transport.Timeout("ядро не ответило на восстановление прогресса")
        else -> CoreError.Protocol.BadEnvelope("ядро отвергло сохранённый прогресс")
    }
}
