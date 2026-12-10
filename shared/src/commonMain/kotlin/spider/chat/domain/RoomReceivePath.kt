package spider.chat.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

// Статус доставки исходящего сообщения (общая модель для Android и Ubuntu).
// Delivered ставится только по подтверждению доставки ядра (DeliveryAckReceived).
sealed interface MessageDelivery {
    object Sent : MessageDelivery
    data class Delivered(val outboxId: Long) : MessageDelivery
    data class Failed(val message: String) : MessageDelivery
}

// Ключ статуса доставки: дедуп лога по паре (author_key, seq), у каждого автора
// свой счётчик — статус исходящего не протекает на чужое сообщение с тем же seq.
data class DeliveryKey(val authorKeyHex: String, val seq: Long)

// Путь приёма: события ядра -> состояние комнаты -> статусы доставки.
// Принимает поток CoreEvent (через RealTransportRepository.events()),
// материализует состояние комнаты RoomEngine из записей хранилища и отслеживает
// доставку исходящих сообщений по подтверждениям DeliveryAck.
//
// Создаётся на одну комнату: все события применяются к roomIdHex.
// Домен не парсит payload конверта для состояния комнаты — RoomEngine применяет
// уже лежащие в хранилище записи (детерминированно по набору, см. RoomEngineTest).
class RoomReceivePath(
    private val storage: StorageRepository,
    private val roomIdHex: String,
    private val drainer: OutboxDrainer? = null,
    // Политика хранения лога (§2 спеки retention): после каждой принятой записи
    // доставленные записи прюнятся — лог автора не растёт неограниченно (F-z91).
    // Дефолт — 256 доставленных на автора без лимита возраста; записи буфера
    // выше водяного знака не трогаются.
    private val retention: RetentionPolicy = RetentionPolicy(),
    // Верификатор подписи автора (C1): конверт проверяется до записи в лог.
    // Ядро проверяет подпись до эмиссии события, но при репликации лога из
    // третьих источников домен обязан проверить самостоятельно (F-01/F-25).
    // Параметр обязателен: молчаливого «без верификации» нет.
    private val verifier: SignatureVerifier
) {

    private val engine = RoomEngine(roomIdHex)

    // Материализованное состояние комнаты; пересчитывается после каждого
    // применённого входящего конверта по всему набору записей комнаты.
    private var _state = RoomState.empty(roomIdHex)
    val state: RoomState get() = _state

    // Групповое состояние эпох (A3-O02, F-z54): пересчитывается детерминированно из
    // тех же записей комнаты, что и RoomState — порядок подачи и дубли на него не влияют.
    private var _groupState = GroupEpochState()
    val groupState: GroupEpochState get() = _groupState

    // Запросы редистрибуции ключей отставшим авторам (§9 спеки) на момент nowMs.
    fun groupRedistributionRequests(nowMs: Long): List<GroupRedistributionRequest> =
        GroupEpochState.redistributionRequests(groupRecords(), nowMs)

    // Групповые записи комнаты из лога (join/leave/epoch_keys; код типа — параметром).
    private fun groupRecords(): List<GroupRecord> =
        storage.envelopesOfRoom(roomIdHex).mapNotNull { groupRecordOf(it) }

    private fun recomputeGroupState() {
        _groupState = GroupEpochState.fromRecords(groupRecords())
    }

    // Статусы доставки исходящих сообщений по паре (автор, seq): дедуп лога по
    // паре, у каждого автора свой счётчик — статус не должен протекать на чужое
    // сообщение с тем же seq (тот же класс, что правка клиентов A4).
    private val _deliveryStatuses = mutableMapOf<DeliveryKey, MessageDelivery>()
    val deliveryStatuses: Map<DeliveryKey, MessageDelivery> get() = _deliveryStatuses.toMap()

    // Отчёт последнего прюнинга (наблюдаемость F-z91): что удалено и почему.
    var lastPruneReport: PruneReport? = null
        private set

    // Отказы приёма за последнее применённое событие (C7): причина, по которой
    // конверт не дошёл до лога, вместо молчаливого исчезновения.
    var lastRejections: List<String> = emptyList()
        private set

    // Записи outbox, возвращённые из терминального failed последним событием о
    // маршруте (наблюдаемость F-z101): по ним клиент видит эффект повтора.
    var lastRouteRequeueIds: List<Long> = emptyList()
        private set

    // Отчёт дренажа, запущенного последним событием о маршруте (Ф6): ждущие
    // записи (STORE_FORWARD) и возвращённые из failed уходят сразу, не дожидаясь тика.
    var lastRouteDrainReport: DrainReport? = null
        private set

    // Применить событие ядра к состоянию комнаты и статусам доставки.
    // rawBytes — сырые байты конверта для EnvelopeReceived; если вызывающий их
    // не передал, берём байты самого события (маппинг C5 v2 их заполняет) —
    // иначе конверт молча потерялся бы на пути start(scope, events).
    fun apply(
        event: CoreEvent,
        rawBytes: ByteArray? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        when (event) {
            is CoreEvent.EnvelopeReceived -> {
                val bytes = rawBytes ?: event.rawBytes.takeIf { it.isNotEmpty() }
                if (bytes == null) {
                    lastRejections = listOf("конверт без сырых байт")
                    return
                }
                onEnvelopeReceived(event, bytes, nowMs)
            }
            is CoreEvent.DeliveryAckReceived -> onDeliveryAck(event, nowMs)
            is CoreEvent.PeerConnected -> onRouteAvailable(nowMs)
            is CoreEvent.MediaTransferProgress,
            is CoreEvent.CallSessionStateChanged,
            is CoreEvent.PeerDisconnected,
            is CoreEvent.ChannelStateChanged -> Unit
        }
    }

    // Возобновление по событию о маршруте (F-z101, вариант A аудита —
    // предпочтительный для гейта Ф6): пир снова доступен, поэтому отбывшие
    // в failed записи возвращаются в очередь явным повтором, а вся очередь
    // (в т.ч. «ждущие» STORE_FORWARD-записи) сразу уходит в дренаж — не ждём
    // следующего тика цикла. Дренаж сам failed не разбирает по сроку — иначе
    // отбившийся пир зациклил бы отправку; разбор привязан к факту подключения.
    private fun onRouteAvailable(nowMs: Long) {
        val drainer = drainer ?: return
        lastRouteRequeueIds = drainer.requeueFailed(nowMs)
        lastRouteDrainReport = drainer.drainOnce(nowMs)
    }

    // Подписка на поток событий ядра: каждое событие применяется к комнате.
    fun start(scope: CoroutineScope, events: Flow<CoreEvent>): Job =
        scope.launch { events.collect { apply(it) } }

    // Входящий конверт: разобрать, проверить комнату, записать в лог,
    // пересчитать состояние комнаты по всему набору записей.
    private fun onEnvelopeReceived(
        event: CoreEvent.EnvelopeReceived,
        rawBytes: ByteArray,
        nowMs: Long
    ) {
        // dm_frame (kind 0x02): валидируем структуру кадра ДО любого
        // применения payload. Плохой кадр — BadEnvelope, отказ без записи
        // в лог и без пересчёта состояния комнаты.
        if (rawBytes.size >= DmFrameCodec.FRAME_HEADER_LEN &&
            (rawBytes[0].toInt() and 0xFF) == DmFrameCodec.FRAME_KIND_DATA
        ) {
            val dmResult = DmFrameCodec.parseFrame(rawBytes)
            if (dmResult is DmFrameCodec.Result.Invalid) {
                lastRejections = listOf("dm_frame: неразбираемый кадр")
                return // плохой кадр — отказ до применения payload
            }
            // Кадр структурно валиден, но тело AEAD-запечатано.
            // Расшифровка blob выполняется ядром (Rust open_dm_frame);
            // домен применяет уже распакованный конверт. Без расшифровки
            // тела применить payload нельзя — ничего не записываем.
            lastRejections = listOf("dm_frame: тело запечатано, расшифровка на стороне ядра")
            return
        }

        // C1: подпись проверяется до любого применения payload — при отказе
        // (включая BadSignature) запись в лог не попадает и состояние не меняется.
        val parsed = EnvelopeCodec.parse(rawBytes, verifier)
        if (parsed !is EnvelopeCodec.ParseResult.Valid) {
            lastRejections = listOf(
                (parsed as EnvelopeCodec.ParseResult.Invalid).error.message
            )
            return
        }

        val env = parsed.envelope
        if (RoomOpsCodec.bytesToHex(env.roomId) != roomIdHex) {
            lastRejections = listOf("чужая комната")
            return
        }

        // C1/F-09 зеркало ядра (check_first_seq_invariant, D-f6-retention-head-link):
        // нулевой prev_hash обязателен только при seq=0 — при seq>0 предшественник
        // мог быть вытеснен ретеншном (окно LOG_RETAIN / вытеснение всего лога,
        // F-z91), ссылку проверить нечем; отказ — до записи в лог и применения.
        val authorKeyHex = RoomOpsCodec.bytesToHex(env.authorKey)
        val prevHashError = EnvelopeValidator.firstPrevHashErrorForSeq(env.prevHash, env.seq)
        if (prevHashError != null) {
            lastRejections = listOf(prevHashError.message)
            return
        }

        storage.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = RoomOpsCodec.bytesToHex(env.authorKey),
                seq = env.seq,
                version = env.version,
                typeCode = env.type,
                roomIdHex = roomIdHex,
                prevHashHex = RoomOpsCodec.bytesToHex(env.prevHash),
                timestampMs = env.timestampMs,
                payloadBytes = env.payload,
                signatureHex = RoomOpsCodec.bytesToHex(env.signature),
                rawBytes = rawBytes
            )
        )

        // Запись принята: отказов приёма за это событие нет.
        lastRejections = emptyList()

        // Пересчитать состояние комнаты по набору записей (детерминизм — порядок подачи не важен).
        _state = engine.compute(storage.envelopesOfRoom(roomIdHex))
        recomputeGroupState()

        // Отказы применения (C7) по только что принятой записи видны вызывающему:
        // запись учтена в appliedRecords, но эффект не наложен — причина не молчит.
        val appliedRef = LogRef(authorKeyHex, env.seq)
        lastRejections = _state.rejected
            .filter { it.ref == appliedRef }
            .map {
                "применение 0x${it.typeCode.toString(16)} ${it.ref.authorKeyHex}#${it.ref.seq}: ${it.reason}"
            }

        // Политика хранения (§2 спеки retention): доставленные записи сверх лимита
        // удаляются сразу — и в памяти ядра, и в хранилище клиентов лог не растёт
        // неограниченно (F-z91). Буфер выше водяного знака не трогается.
        lastPruneReport = storage.pruneDelivered(retention, nowMs)
        if (lastPruneReport!!.removed > 0) {
            _state = engine.compute(storage.envelopesOfRoom(roomIdHex))
            recomputeGroupState()
        }
    }

    // Подтверждение доставки: пометить исходящее сообщение доставленным.
    private fun onDeliveryAck(event: CoreEvent.DeliveryAckReceived, nowMs: Long) {
        if (event.roomId != roomIdHex) return
        val outboxId = drainer?.onDeliveryAck(event.roomId, event.seq, nowMs) ?: return
        // Автор статуса — автор конверта записи outbox: своя запись узнаётся по
        // паре (автор, seq), а не по одному seq.
        val authorKeyHex = storage.outboxEntry(outboxId)?.let { entry ->
            when (val parsed = EnvelopeCodec.parseStructural(entry.envelopeRaw)) {
                is EnvelopeCodec.ParseResult.Valid -> RoomOpsCodec.bytesToHex(parsed.envelope.authorKey)
                is EnvelopeCodec.ParseResult.Invalid -> null
            }
        } ?: return
        _deliveryStatuses[DeliveryKey(authorKeyHex, event.seq)] = MessageDelivery.Delivered(outboxId)
    }

    // Статус доставки конкретного сообщения по паре (автор, seq).
    fun delivery(authorKeyHex: String, seq: Long): MessageDelivery? =
        _deliveryStatuses[DeliveryKey(authorKeyHex, seq)]

    // Сообщения комнаты для UI (видимые, без удалённых, в порядке спеки §4).
    fun messages(): List<RoomMessage> = _state.visibleMessages()
}
