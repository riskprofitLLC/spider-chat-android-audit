package spider.chat.domain

// Дренаж WAL отправки (storage-schema §6): pending -> sending -> sent только по
// подтверждению доставки; неудача — attempts+1 и backoff, потолок попыток -> failed.
// Терминальное failed снимается только явным повтором (requeueFailed) — сообщение
// не теряется молча (F-z101).

data class DrainReport(
    val awaitingAck: List<Long> = emptyList(),
    val retried: List<Long> = emptyList(),
    val gaveUp: List<Long> = emptyList(),
    // Маршрута нет и срок хранения не истёк (SfDelivery -> STORE_FORWARD):
    // запись остаётся «ждёт», попытки не тратятся.
    val storeForward: List<Long> = emptyList()
)

class OutboxDrainer(
    private val storage: StorageRepository,
    private val transport: TransportRepository,
    private val maxAttempts: Int = OutboxBackoff.MAX_ATTEMPTS,
    private val sfTtlMs: Long = StoreForwardPolicy.DEFAULT_SF_TTL_MS,
    // Хук SF-ухода (линия Ф6): вызывается на каждой записи, ушедшей в STORE_FORWARD
    // — клиент запечатывает конверт в SF-блоб и пушит его держателям через шлюз
    // ядра. null — проводка выключена, поведение прежнее (запись просто «ждёт»).
    private val onStoreForward: ((OutboxEntry) -> Unit)? = null
) {

    // Явный повтор всех записей, отбывших в failed по потолку попыток (F-z101):
    // attempts сбрасываются, записи снова в очереди. Возвращает идентификаторы
    // вернувшихся записей — по ним клиент показывает пользователю результат повтора.
    fun requeueFailed(nowMs: Long): List<Long> {
        val requeued = mutableListOf<Long>()
        for (entry in storage.outboxByState(OutboxState.FAILED)) {
            if (storage.requeueFailed(entry.id, nowMs)) requeued += entry.id
        }
        return requeued
    }

    // Старт ядра: прерванная на половине отправка возвращается в очередь.
    // Возвращает число вернувшихся в очередь записей; полный разбор решения по
    // каждой записи — resumeAfterRestart (§6 + outbox-resume).
    fun recoverInterrupted(nowMs: Long): Int = resumeAfterRestart(nowMs).resent.size

    // Возобновление после смерти процесса среди дренажа (outbox-resume §3):
    // sending с разбираемыми байтами -> pending с сохранением срока повтора и
    // попыток; sending без стабильной личности -> видимый failed (молчаливого
    // залипания в sending нет); sent/failed возобновление не касается.
    fun resumeAfterRestart(nowMs: Long): ResumeReport {
        val resent = mutableListOf<Long>()
        val held = mutableListOf<Long>()
        for (entry in storage.outboxByState(OutboxState.SENDING)) {
            when (OutboxResume.actionFor(entry)) {
                ResumeAction.RESEND -> if (storage.restoreInterrupted(entry.id)) resent += entry.id
                ResumeAction.HOLD -> {
                    storage.updateOutboxState(entry.id, OutboxState.FAILED, nowMs)
                    held += entry.id
                }
                null -> {}
            }
        }
        return ResumeReport(resent, held)
    }

    // Записи, у которых вышел срок попытки: первая сразу, дальше — backoff по attempts.
    fun dueEntries(nowMs: Long): List<OutboxEntry> =
        storage.outboxByState(OutboxState.PENDING).filter { entry ->
            if (entry.attempts <= 0) true
            else entry.updatedAtMs + OutboxBackoff.delayMs(entry.attempts) <= nowMs
        }

    // Один проход по очереди: отправляет всё, что подошло по сроку.
    fun drainOnce(nowMs: Long): DrainReport {
        val awaitingAck = mutableListOf<Long>()
        val retried = mutableListOf<Long>()
        val gaveUp = mutableListOf<Long>()
        val storeForward = mutableListOf<Long>()

        for (entry in dueEntries(nowMs)) {
            when (val result = send(entry)) {
                is DomainResult.Error -> when (result.error) {
                    // Нет маршрута — единая точка решения SfDelivery: в пределах срока
                    // запись «ждёт» (попытки не тратятся), по истечении — видимый failed.
                    is CoreError.Transport.NoRoute -> {
                        val decision = SfDelivery.decide(entry, routeAvailable = false, nowMs, sfTtlMs)
                        if (decision.failureReason != null) {
                            storage.updateOutboxState(entry.id, OutboxState.FAILED, nowMs)
                            gaveUp += entry.id
                        } else {
                            storeForward += entry.id
                            onStoreForward?.invoke(entry)
                        }
                    }
                    else -> {
                        storage.bumpOutboxAttempts(entry.id, nowMs)
                        val attempts = storage.outboxEntry(entry.id)?.attempts ?: entry.attempts + 1
                        if (attempts >= maxAttempts) {
                            storage.updateOutboxState(entry.id, OutboxState.FAILED, nowMs)
                            gaveUp += entry.id
                        } else {
                            retried += entry.id
                        }
                    }
                }
                is DomainResult.Success -> {
                    // Байты ушли в ядро; sent выставит только подтверждение доставки.
                    storage.updateOutboxState(entry.id, OutboxState.SENDING, nowMs)
                    awaitingAck += entry.id
                }
            }
        }
        return DrainReport(awaitingAck, retried, gaveUp, storeForward)
    }

    private fun send(entry: OutboxEntry): DomainResult<Unit> {
        val roomId = RoomOpsCodec.hexToBytes(entry.roomIdHex)
        return when (val opened = transport.openChannel(roomId)) {
            is DomainResult.Error -> opened
            is DomainResult.Success -> transport.sendEnvelope(opened.value, entry.envelopeRaw)
        }
    }

    // Подтверждение доставки из events(): запись outbox уходит в sent.
    // author_key в маппинге C5 v2 пустой (запрос A1 п.4) — ищем по комнате и seq.
    fun onDeliveryAck(roomIdHex: String, seq: Long, nowMs: Long): Long? {
        for (entry in storage.outboxByState(OutboxState.SENDING)) {
            if (entry.roomIdHex != roomIdHex) continue
            if (envelopeSeq(entry.envelopeRaw) != seq) continue
            storage.updateOutboxState(entry.id, OutboxState.SENT, nowMs)
            return entry.id
        }
        return null
    }

    private fun envelopeSeq(raw: ByteArray): Long? =
        when (val parsed = EnvelopeCodec.parseStructural(raw)) {
            is EnvelopeCodec.ParseResult.Valid -> parsed.envelope.seq
            is EnvelopeCodec.ParseResult.Invalid -> null
        }
}