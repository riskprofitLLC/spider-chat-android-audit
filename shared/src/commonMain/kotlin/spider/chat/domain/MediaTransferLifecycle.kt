package spider.chat.domain

// Явная модель передачи файла в домене (Ф5). Надстройка над MediaStatus
// хранилища: ядро присылает только четыре строки статуса (sending/receiving/
// completed/failed), пауза и причина обрыва в них не выражаются - домен держит
// их явно, чтобы потеря передачи не была молчаливой.
// Контракты (C1/C3/C5) не меняются: модель живёт целиком в shared.
enum class TransferPhase {
    INITIATED,  // передача заявлена (media_ref принят), чанков ещё нет
    IN_FLIGHT,  // чанки принимаются или отправляются
    PAUSED,     // приостановлена (обрыв канала, давление ОС); прогресс сохранён
    COMPLETED,  // все чанки на месте и сверены
    FAILED      // передачу остановили с причиной
}

// Причина остановки передачи. Пауза и отказ без причины запрещены:
// молчаливой потери передачи не бывает. UNKNOWN - причина не сохранена
// (восстановление записи FAILED из хранилища без локального контекста).
enum class TransferInterrupt(val text: String) {
    CHANNEL_LOST("обрыв канала"),
    PEER_GONE("отправитель недоступен"),
    MEMORY_PRESSURE("давление ОС на память"),
    LIMIT_EXCEEDED("предел политики приёма"),
    SIZE_MISMATCH("размер не сошёлся с заявленным"),
    HASH_MISMATCH("не сошёлся хеш файла"),
    PROTOCOL("ошибка протокола передачи"),
    STORAGE_FAILURE("сбой хранилища"),
    PERMISSION_REVOKED("доступ к файлам отозван"),
    CANCELLED("отменено пользователем"),
    UNKNOWN("причина неизвестна")
}

// Снимок состояния передачи. receivedIndices - множество принятых индексов:
// дедуп по паре (media_id, chunk_index) держится множеством, дубль индекса
// прогресс не увеличивает (аналог дедупа C1 по паре (author_key, seq)).
data class TransferSnapshot(
    val transferId: String,
    val mediaId: String,
    val phase: TransferPhase,
    val totalChunks: Int,
    val receivedIndices: Set<Int>,
    val reason: TransferInterrupt? = null,
    val updatedAtMs: Long = 0L
) {
    // Недостающие индексы по возрастанию - план докачки после обрыва.
    val missingIndices: List<Int>
        get() = MediaChunkGapPlanner.missingIndices(totalChunks, receivedIndices)

    // Передача принята целиком: все индексы 0 until total на месте.
    val isComplete: Boolean
        get() = missingIndices.isEmpty()
}

// Сигналы машины переходов - полный набор внешних воздействий на передачу.
sealed interface TransferSignal {
    // Заявленный объём из media_ref / первого события ядра.
    data class Start(val totalChunks: Int) : TransferSignal

    // Чанк с индексом index принят или отправлен.
    data class Chunk(val index: Int) : TransferSignal

    // Приостановка с обязательной причиной.
    data class Pause(val reason: TransferInterrupt) : TransferSignal

    // Возобновление после паузы.
    data object Resume : TransferSignal

    // Явный повтор пользователя после отказа (§Ф5): не молчаливый автоповтор —
    // терминальная запись не воскресает сама (autoResumable = false), только
    // осознанное действие пользователя переводит FAILED обратно в цикл.
    data object Retry : TransferSignal

    // Завершение; hashVerified=false - хеш не сошёлся, это отказ с причиной.
    data class Complete(val hashVerified: Boolean = true) : TransferSignal

    // Останов с причиной из любой незавершённой фазы.
    data class Fail(val reason: TransferInterrupt) : TransferSignal
}

// Вердикт на чанк в контексте уже принятых. DUPLICATE - тихий дубль пары
// (media_id, chunk_index): повторное прибытие того же индекса безопасно.
enum class ChunkVerdict { ACCEPT, DUPLICATE }

object MediaTransferLifecycle {

    // Дедуп чанка по паре (media_id, chunk_index): индекс вне заявленного
    // диапазона - явный отказ (C7 BadEnvelope), уже принятый индекс - дубль,
    // новый - принять. Сравнение содержимого чанка остаётся за ядром и PK
    // хранилища; домен решает судьбу индекса до записи.
    fun chunkVerdict(
        totalChunks: Int,
        receivedIndices: Set<Int>,
        index: Int
    ): DomainResult<ChunkVerdict> {
        if (index < 0 || index >= totalChunks) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope(
                    "индекс чанка $index вне диапазона 0 until $totalChunks"
                )
            )
        }
        return DomainResult.Success(
            if (index in receivedIndices) ChunkVerdict.DUPLICATE else ChunkVerdict.ACCEPT
        )
    }

    // Один шаг машины. Недопустимый переход либо неготовое завершение -
    // явный отказ DomainResult.Error; повтор того же сигнала идемпотентен и
    // возвращает снимок без изменений прогресса.
    fun apply(
        snapshot: TransferSnapshot?,
        signal: TransferSignal,
        nowMs: Long
    ): DomainResult<TransferSnapshot> {
        if (snapshot == null) {
            if (signal is TransferSignal.Start && signal.totalChunks >= 0) {
                return DomainResult.Success(
                    TransferSnapshot(
                        transferId = "",
                        mediaId = "",
                        phase = TransferPhase.INITIATED,
                        totalChunks = signal.totalChunks,
                        receivedIndices = emptySet(),
                        updatedAtMs = nowMs
                    )
                )
            }
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("передача не инициирована")
            )
        }

        return when (snapshot.phase) {
            TransferPhase.INITIATED -> when (signal) {
                is TransferSignal.Chunk -> acceptChunk(snapshot, signal.index, nowMs)
                is TransferSignal.Pause -> DomainResult.Success(
                    snapshot.copy(
                        phase = TransferPhase.PAUSED,
                        reason = signal.reason,
                        updatedAtMs = nowMs
                    )
                )
                is TransferSignal.Fail -> DomainResult.Success(
                    snapshot.copy(
                        phase = TransferPhase.FAILED,
                        reason = signal.reason,
                        updatedAtMs = nowMs
                    )
                )
                is TransferSignal.Complete ->
                    completeOrRefuse(snapshot, signal.hashVerified, nowMs)
                else -> illegal(snapshot, signal)
            }

            TransferPhase.IN_FLIGHT -> when (signal) {
                is TransferSignal.Chunk -> acceptChunk(snapshot, signal.index, nowMs)
                is TransferSignal.Pause -> DomainResult.Success(
                    snapshot.copy(
                        phase = TransferPhase.PAUSED,
                        reason = signal.reason,
                        updatedAtMs = nowMs
                    )
                )
                is TransferSignal.Fail -> DomainResult.Success(
                    snapshot.copy(
                        phase = TransferPhase.FAILED,
                        reason = signal.reason,
                        updatedAtMs = nowMs
                    )
                )
                is TransferSignal.Complete ->
                    completeOrRefuse(snapshot, signal.hashVerified, nowMs)
                else -> illegal(snapshot, signal)
            }

            TransferPhase.PAUSED -> when (signal) {
                // Возобновление: причина паузы снимается, прогресс цел.
                is TransferSignal.Resume -> DomainResult.Success(
                    snapshot.copy(
                        phase = TransferPhase.IN_FLIGHT,
                        reason = null,
                        updatedAtMs = nowMs
                    )
                )
                // Новый чанк в паузе - аномалия: прогресс ушёл вперёд паузного
                // снимка. Дубли разрешены (повторная доставка), новый индекс -
                // явный отказ до возобновления.
                is TransferSignal.Chunk -> chunkDuringPause(snapshot, signal.index, nowMs)
                is TransferSignal.Fail -> DomainResult.Success(
                    snapshot.copy(
                        phase = TransferPhase.FAILED,
                        reason = signal.reason,
                        updatedAtMs = nowMs
                    )
                )
                // Повторная пауза - дубль события: причина и фаза те же.
                is TransferSignal.Pause -> DomainResult.Success(
                    snapshot.copy(reason = signal.reason, updatedAtMs = nowMs)
                )
                else -> illegal(snapshot, signal)
            }

            // Завершённая передача: повтор чанка - идемпотентный дубль, новый
            // чанк либо любое иное воздействие - явный отказ.
            TransferPhase.COMPLETED -> when (signal) {
                is TransferSignal.Chunk -> when (
                    val verdict = chunkVerdict(
                        snapshot.totalChunks, snapshot.receivedIndices, signal.index
                    )
                ) {
                    is DomainResult.Error -> verdict
                    is DomainResult.Success ->
                        if (verdict.value == ChunkVerdict.DUPLICATE) {
                            DomainResult.Success(snapshot.copy(updatedAtMs = nowMs))
                        } else {
                            DomainResult.Error(
                                CoreError.Protocol.BadEnvelope(
                                    "новый чанк ${signal.index} после завершения передачи"
                                )
                            )
                        }
                }
                else -> illegal(signal = signal, snapshot = snapshot)
            }

            // Отказ по FAILED: явный повтор пользователя допустим и только он —
            // фаза выбирается по сохранённому прогрессу, причина снимается.
            TransferPhase.FAILED -> when (signal) {
                is TransferSignal.Retry -> DomainResult.Success(
                    snapshot.copy(
                        phase = if (snapshot.receivedIndices.isEmpty()) {
                            TransferPhase.INITIATED
                        } else {
                            TransferPhase.IN_FLIGHT
                        },
                        reason = null,
                        updatedAtMs = nowMs
                    )
                )
                is TransferSignal.Chunk -> when (
                    val verdict = chunkVerdict(
                        snapshot.totalChunks, snapshot.receivedIndices, signal.index
                    )
                ) {
                    is DomainResult.Error -> verdict
                    is DomainResult.Success ->
                        if (verdict.value == ChunkVerdict.DUPLICATE) {
                            DomainResult.Success(snapshot.copy(updatedAtMs = nowMs))
                        } else {
                            DomainResult.Error(
                                CoreError.Protocol.BadEnvelope(
                                    "новый чанк ${signal.index} после отказа: нужно явный повтор"
                                )
                            )
                        }
                }
                else -> illegal(signal = signal, snapshot = snapshot)
            }
        }
    }

    // Принятие чанка в активной фазе: новый индекс растит прогрессом,
    // дубль - идемпотентное успешное принятие без роста.
    private fun acceptChunk(
        snapshot: TransferSnapshot,
        index: Int,
        nowMs: Long
    ): DomainResult<TransferSnapshot> =
        when (val verdict = chunkVerdict(snapshot.totalChunks, snapshot.receivedIndices, index)) {
            is DomainResult.Error -> verdict
            is DomainResult.Success -> DomainResult.Success(
                snapshot.copy(
                    phase = TransferPhase.IN_FLIGHT,
                    receivedIndices = snapshot.receivedIndices + index,
                    updatedAtMs = nowMs
                )
            )
        }

    // Чанк в паузе: дубль допустим, новый индекс - отказ до возобновления.
    private fun chunkDuringPause(
        snapshot: TransferSnapshot,
        index: Int,
        nowMs: Long
    ): DomainResult<TransferSnapshot> =
        when (val verdict = chunkVerdict(snapshot.totalChunks, snapshot.receivedIndices, index)) {
            is DomainResult.Error -> verdict
            is DomainResult.Success ->
                if (verdict.value == ChunkVerdict.DUPLICATE) {
                    DomainResult.Success(snapshot.copy(updatedAtMs = nowMs))
                } else {
                    DomainResult.Error(
                        CoreError.Protocol.BadEnvelope(
                            "новый чанк $index в приостановленной передаче: нужно возобновление"
                        )
                    )
                }
        }

    // Завершение возможно только при полном наборе чанков; несошедшийся хеш -
    // отказ с причиной, а не успех.
    private fun completeOrRefuse(
        snapshot: TransferSnapshot,
        hashVerified: Boolean,
        nowMs: Long
    ): DomainResult<TransferSnapshot> {
        if (!snapshot.isComplete) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope(
                    "приняты не все чанки: ${snapshot.receivedIndices.size} " +
                        "из ${snapshot.totalChunks}"
                )
            )
        }
        if (!hashVerified) {
            return DomainResult.Success(
                snapshot.copy(
                    phase = TransferPhase.FAILED,
                    reason = TransferInterrupt.HASH_MISMATCH,
                    updatedAtMs = nowMs
                )
            )
        }
        return DomainResult.Success(
            snapshot.copy(
                phase = TransferPhase.COMPLETED,
                reason = null,
                updatedAtMs = nowMs
            )
        )
    }

    // Текст причины отказа по классу рассогласования: перечисление решает судьбу
    // вызова, строка остаётся человеку в логе и UI.
    private fun ProgressMismatch.message(
        record: MediaTransferRecord?,
        chunkCount: Int
    ): String = when (this) {
        ProgressMismatch.NO_RECORD -> "нечего возобновлять"
        ProgressMismatch.CHUNKS_WITHOUT_RECORD ->
            "чанки без записи передачи: $chunkCount шт."
        ProgressMismatch.DELETED -> "передача удалена политикой хранения"
        ProgressMismatch.INDEX_OUT_OF_RANGE -> "чанк вне заявленного диапазона передачи"
        ProgressMismatch.COUNTER_MISMATCH ->
            "прогресс рассогласован: счётчик ${record?.receivedChunks ?: 0}, " +
                "чанков в хранилище $chunkCount"
        ProgressMismatch.STATUS_OUTSIDE_LIFECYCLE -> "статус записи вне жизненного цикла"
    }

    private fun illegal(
        snapshot: TransferSnapshot,
        signal: TransferSignal
    ): DomainResult<TransferSnapshot> = DomainResult.Error(
        CoreError.Protocol.BadEnvelope(
            "недопустимый переход ${snapshot.phase} + ${signalName(signal)}"
        )
    )

    private fun signalName(signal: TransferSignal): String = when (signal) {
        is TransferSignal.Start -> "start"
        is TransferSignal.Chunk -> "chunk"
        is TransferSignal.Pause -> "pause"
        is TransferSignal.Resume -> "resume"
        is TransferSignal.Retry -> "retry"
        is TransferSignal.Complete -> "complete"
        is TransferSignal.Fail -> "fail"
    }

    // Возобновление передачи после обрыва: прогресс - множество принятых
    // индексов чанков из хранилища (PK (media_id, chunk_index), дублей нет),
    // а durable-счётчик received_chunks обязан с ним согласоваться.
    // Рассогласование, удалённая запись и чанк вне заявленного диапазона -
    // явные отказы: молчаливое доверие одной из сторон недопустимо.
    fun resume(
        record: MediaTransferRecord?,
        chunkIndices: Set<Int>,
        nowMs: Long
    ): DomainResult<TransferSnapshot> {
        // Причина отказа — вариант перечисления, текст остаётся для лога и UI.
        progressMismatchOf(record, chunkIndices)?.let { mismatch ->
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope(mismatch.message(record, chunkIndices.size))
            )
        }
        val live = record ?: return DomainResult.Error(
            CoreError.Protocol.BadEnvelope("нечего возобновлять")
        )
        val phase = live.status.toTransferPhaseOrNull()
            ?: return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("статус записи вне жизненного цикла")
            )
        return DomainResult.Success(
            TransferSnapshot(
                transferId = live.transferId,
                mediaId = live.mediaId,
                phase = phase,
                totalChunks = live.totalChunks,
                receivedIndices = chunkIndices,
                reason = if (phase == TransferPhase.FAILED) TransferInterrupt.UNKNOWN else null,
                updatedAtMs = nowMs
            )
        )
    }

}

// Явный повтор пользователя после отказа (§Ф5): молчаливого перезапуска
// терминальной записи нет (autoResumable = false), но осознанное действие
// пользователя — не автоповтор. FAILED -> живой статус цикла с сохранением
// durable-прогресса; удалённая запись не воскресает, завершённая не повторяется.
fun retriedTransferRecord(
    record: MediaTransferRecord?,
    nowMs: Long
): DomainResult<MediaTransferRecord> = when {
    record == null -> DomainResult.Error(
        CoreError.Protocol.BadEnvelope("нечего возобновлять")
    )
    record.status == MediaStatus.DELETED -> DomainResult.Error(
        CoreError.Protocol.BadEnvelope("передача удалена политикой хранения")
    )
    record.status != MediaStatus.FAILED -> DomainResult.Error(
        CoreError.Protocol.BadEnvelope("явный повтор возможен только после отказа")
    )
    else -> DomainResult.Success(
        record.copy(
            status = if (record.receivedChunks > 0) {
                MediaStatus.RECEIVING
            } else {
                MediaStatus.PENDING
            },
            updatedAtMs = nowMs
        )
    )
}

// Терминальный статус записи: передача не принимает и не отправляет чанки.
fun MediaStatus.isTerminalTransfer(): Boolean =
    this == MediaStatus.RECEIVED || this == MediaStatus.FAILED ||
        this == MediaStatus.DELETED

// Статус хранилища -> фаза цикла; DELETED вне цикла (удаление политикой).
fun MediaStatus.toTransferPhaseOrNull(): TransferPhase? = when (this) {
    MediaStatus.PENDING -> TransferPhase.INITIATED
    MediaStatus.RECEIVING -> TransferPhase.IN_FLIGHT
    MediaStatus.RECEIVED -> TransferPhase.COMPLETED
    MediaStatus.FAILED -> TransferPhase.FAILED
    MediaStatus.DELETED -> null
}

// Фаза цикла -> статус хранилища для записи прогресса.
fun TransferPhase.toMediaStatus(): MediaStatus = when (this) {
    TransferPhase.INITIATED -> MediaStatus.PENDING
    TransferPhase.IN_FLIGHT, TransferPhase.PAUSED -> MediaStatus.RECEIVING
    TransferPhase.COMPLETED -> MediaStatus.RECEIVED
    TransferPhase.FAILED -> MediaStatus.FAILED
}
