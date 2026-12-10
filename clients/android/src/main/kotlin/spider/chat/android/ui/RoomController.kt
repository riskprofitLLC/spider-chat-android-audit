package spider.chat.android.ui

import android.util.Log
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreConfigRecord
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.CoreGateway
import spider.chat.domain.DomainResult
import spider.chat.domain.DrainReport
import spider.chat.domain.Envelope
import spider.chat.android.data.AttachmentHasher
import spider.chat.android.data.CoreCallGateway
import spider.chat.android.data.CorePairingGateway
import spider.chat.android.data.CoreFileGateway
import spider.chat.android.data.DurableSfBlobJournal
import spider.chat.android.data.OutgoingMediaResumeStore
import spider.chat.android.data.OutgoingResumeEntry
import spider.chat.android.data.FileTransferDriver
import spider.chat.android.data.MediaChunkStoreFactory
import spider.chat.android.data.SfClientCoordinator
import spider.chat.android.platform.AudioDeviceProvider
import spider.chat.domain.EnvelopeChain
import spider.chat.domain.EnvelopeAppend
import spider.chat.domain.EnvelopeCodec
import spider.chat.domain.InfraNodeKey
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeTransportRepository
import spider.chat.domain.GroupEpochState
import spider.chat.domain.groupRecordOf
import spider.chat.android.service.CallStandbyGuard
import spider.chat.android.service.RecoveryStep
import spider.chat.android.service.StandbyPolicy
import spider.chat.android.service.SurvivalEvent
import spider.chat.android.service.recoveryPlan
import spider.chat.call.CallAudioEngine
import spider.chat.domain.CallSession
import spider.chat.domain.CallSessionState
import spider.chat.domain.CallSessionStore
import spider.chat.domain.CallSignalOp
import spider.chat.domain.CallSignalKind
import spider.chat.domain.CallSignalBody
import spider.chat.domain.CallUiState
import spider.chat.domain.CallUiStateDeriver
import spider.chat.domain.CallFailureReason
import spider.chat.domain.fromContext
import spider.chat.domain.CoreEvent
import spider.chat.domain.MediaRefOp
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.CallEndContext
import spider.chat.domain.MediaPauseRegistry
import spider.chat.domain.MediaResumePlanner
import spider.chat.domain.MediaTransferLimits
import spider.chat.domain.PausedTransfer
import spider.chat.domain.isTerminalTransfer
import spider.chat.domain.toTransferInterrupt
import spider.chat.domain.MediaTransferStateTracker
import spider.chat.domain.TransferInterrupt
import spider.chat.domain.ModerationAction
import spider.chat.domain.moderationEnvelope
import spider.chat.domain.IdentityRecord
import spider.chat.domain.OutboxDrainer
import spider.chat.domain.OutboxRetryLoop
import spider.chat.domain.SfDelivery
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.OutboxEntry
import spider.chat.domain.OutboxState
import spider.chat.domain.RetentionPolicy
import spider.chat.domain.RealTransportRepository
import spider.chat.domain.RoomEngine
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.RoomState
import spider.chat.domain.SendStatus
import spider.chat.domain.MessageDelivery
import spider.chat.domain.SignatureVerifier
import spider.chat.domain.TransportRepository
import spider.chat.domain.outboxSeqOf
import spider.chat.domain.toMessageDelivery
import spider.chat.domain.UniffiCoreGateway
import spider.chat.domain.ContactRecord
import spider.chat.domain.RoomRecord
import spider.chat.domain.StorageRepository
import spider.chat.domain.StoredEnvelope
import spider.chat.ui.RecordedVoice
import spider.chat.ui.VoiceMessage
import spider.chat.ui.VoiceMessageState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.MessageDigest

private const val TAG = "spider-chat-envelope"

// Статусы отправки/доставки — общая модель домена (линия Ф6): SendStatus Queued/Failed,
// MessageDelivery Sent/Delivered/Failed, маппинг OutboxState.toMessageDelivery (паритет с desktop).

// Вид операции связки устройств (C2): грант привязки кандидата либо запечатанный
// ответ доверенного устройства. Ядро принимает обе на общем пути приёма (F-z53).
enum class DeviceLinkKind { GRANT, REPLY }

// Принятая операция связки для UI: комната конверта, вид и время события ядра.
data class DeviceLinkNotice(
    val roomIdHex: String,
    val kind: DeviceLinkKind,
    val timestampMs: Long
)

// Единая точка входа UI к ядру: хранилище плюс транспорт (C5). Экраны работают
// только через контроллер и не обращаются к StorageRepository напрямую.
// Настоящий авторский ключ и подпись придут из spider-crypto/shared — пока демо-ключ.
class RoomController(
    private val storage: StorageRepository,
    private val transport: TransportRepository = FakeTransportRepository(),
    private val coreGateway: CoreGateway? = null,
    // Логгер для диагностики (по умолчанию Log.d; в JVM-тестах подменяется на no-op,
    // так как android.util.Log не доступен на хостовой JVM).
    private val logDebug: (String, String) -> Unit = { tag, msg -> Log.d(tag, msg) },
    // Задержка перед первым анонсом (мс). Тесты могут передать 0 для мгновенного анонса.
    private val announceDelayMs: Long = ANNOUNCE_DELAY_MS,
    // Эффективный авторский ключ из API ядра (C2): ядро перезаписывает авторский
    // ключ исходящего конверта ключом своей личности (F-07 аудита), поэтому клиент
    // обязан спросить его у ядра до старта. null — тесты и среда без нативной библиотеки.
    private val identityProvider: () -> ByteArray? = { null },
    // Верификатор подписи автора для приёмного пути (C1). Транспорт уже проверил
    // подпись до эмиссии события, поэтому это вторая линия защиты; продакшен
    // передаёт Ed25519Verifier, служебные пути обходятся структурным разбором.
    private val signatureVerifier: SignatureVerifier? = null,
    // Политика хранения доставленных записей (F-z91, гейт Ф6): прюнинг вызывается
    // при ack и приёме конверта, чтобы лог автора не рос неограниченно.
    private val retentionPolicy: RetentionPolicy = RetentionPolicy(),
    // Durable-журнал обработанных SF-блобов (Ф6): после смерти процесса/ребута
    // перезапрошенные блобы фильтруются по нему — применяются только недостающие.
    private val sfBlobJournal: DurableSfBlobJournal? = null,
    // Политика режима ожидания swarm (Ф6, экономия батареи): циклы читают интервалы
    // из её профиля; смена режима перезапускает цикл дренажа с новым тиком.
    private val standbyPolicy: StandbyPolicy = StandbyPolicy(),
    // Провайдер аудио-устройств для звонков (Ф5): null в хост-тестах и среде без
    // android runtime — перечисление/выбор тогда недоступны, но не падают.
    audioDeviceProvider: AudioDeviceProvider? = null,
    // Уведомление о входящем сообщении (Ф3: уведомления при работающем сервисе):
    // (roomIdHex, authorHex, текст). По умолчанию no-op — в SpiderCoreRuntime
    // подставляется Notifications.showIncoming.
    private val incomingNotifier: (roomIdHex: String, authorHex: String, text: String) -> Unit =
        { _, _, _ -> },
    // Общие уведомления о событиях (звонок/модерация/доставка после офлайна):
    // (заголовок, текст). По умолчанию no-op — в SpiderCoreRuntime подставляется
    // Notifications.showIncoming.
    private val uiNotifier: (title: String, text: String) -> Unit = { _, _ -> },
    // Файловый слой ядра (F-z55): null в тестах без нативной библиотеки.
    private val fileGateway: CoreFileGateway? = null,
    // Call-сигналинг ядра (F-z55): кодек кадров через core; null — локальный кодек домена.
    private val callGateway: CoreCallGateway? = null,
    // Срок хранения SF-блоба (линия Ф6): по нему SfDelivery решает, запись ещё
    // «ждёт» офлайн-доставки или уже видимый Failed. Общий дефолт домена — паритет с desktop.
    private val sfTtlMs: Long = StoreForwardPolicy.DEFAULT_SF_TTL_MS,
    // Часы для пути прямой отправки (deliver): тесты подменяют, чтобы срок SF
    // истекал детерминированно.
    private val clock: () -> Long = { System.currentTimeMillis() },
    // Крипто-API сопряжения и резервной копии личности (C2/F14): шлюз зоны поверх
    // аддитивного uniffi-экспорта ядра, как call/file слои (F-z55). null — тесты и
    // среда без нативной библиотеки; экраны тогда честно говорят «недоступно».
    private val pairingGateway: CorePairingGateway? = null,
    // Durable-прогресс исходящих передач (§Ф5): возобновление медиа после смерти
    // процесса продолжается с верного чанка; null — тесты и среда без файлов.
    private val outgoingResumeStore: OutgoingMediaResumeStore? = null,
    // Журнал отправки ядра (§Ф5, C5 v3): байты export_send_log переживают рестарт.
    private val sendLogJournal: spider.chat.domain.SendLogJournal? = null
) {

    private val channels = mutableMapOf<String, ChannelHandle>()

    // Последний seq -> outbox id, чтобы подтверждение доставки ядра пометило
    // правильную запись (DeliveryAck в C5 v2 не несёт outbox id).
    private val seqOutboxId = mutableMapOf<Long, Long>()

    // Версия обновления списка сообщений: инкрементируется при каждом входящем
    // конверте. StateFlow, а не mutableStateOf: запись идёт с фонового потока
    // цикла событий, и только collectAsState гарантированно будит композицию.
    private val _messagesRefresh = MutableStateFlow(0L)
    val messagesRefresh: StateFlow<Long> = _messagesRefresh.asStateFlow()

    // Дренаж outbox: повторная отправка pending конвертов при появлении пиров
    // (например, после ChannelStateChanged / PeerConnected).
    private val outboxDrainer = OutboxDrainer(storage, transport, sfTtlMs = sfTtlMs)

    // Выбор аудио-устройств звонка (Ф5): состояние живёт отдельно от сессий,
    // поэтому смена состояния вызова выбор не сбрасывает.
    val callAudio = CallAudioSelection(audioDeviceProvider)

    // Медиа-путь звонка (Ф5, F-z55): захват/воспроизведение PCM через ядро.
    private val callAudioEngine = CallAudioEngine()
    // Комната активной сессии звонка: движку нужно знать, куда слать кадры.
    private val callRoomBySession = mutableMapOf<String, String>()
    // Счётчик seq аудиокадров (отдельный диапазон, см. CallAudioEngine.AUDIO_SEQ_BASE).
    private val audioFrameSeq = java.util.concurrent.atomic.AtomicLong(0)

    // Драйвер передачи файлов поверх файлового слоя ядра (F-z55): чанки через
    // core fileSendChunk, завершённые — через fileTakeCompleted в шов MediaChunkStore.
    internal val fileDriver = FileTransferDriver(
        storage, fileGateway,
        MediaChunkStoreFactory.inline(storage),
        outgoingResumeStore,
        // Прогресс отправки (§Ф5): тот же доменный шлюз, что у транспорта —
        // второго экземпляра не появляется, файловый шлюз прогресса не ведёт.
        coreGateway,
        sendLogJournal
    ) { msg -> logDebug(TAG, msg) }

    // Активный звонок пинит политику ожидания на ACTIVE (Ф5+Ф6): FGS не снижает
    // частоту опроса посреди разговора; после конца звонка — возврат к условиям.
    private val callStandbyGuard = CallStandbyGuard(standbyPolicy)

    // Идёт ли сейчас звонок (для уведомления FGS и приоритета сервиса).
    val callActive: Boolean
        get() = callStandbyGuard.callActive

    // Клиентский SF-поток (линия Ф6) поверх шлюза ядра: seal/push при STORE_FORWARD,
    // запрос блобов при реконнекте, приём через next_sf_blob. Без шлюза — no-op.
    internal val sfCoordinator = SfClientCoordinator(
        coreGateway,
        sfTtlMs = sfTtlMs,
        logDebug = { msg -> logDebug(TAG, msg) },
        seenJournal = sfBlobJournal
    )

    // Область для сбора событий живого ядра (только при подключённом шлюзе).
    private val coreScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Задачи циклов ядра (анонс, поиск пира, дренаж): повторный coreStart их
    // отменяет, иначе перезапуск конфига плодил бы копии циклов.
    private val loopJobs = mutableListOf<Job>()

    // Подключённые пиры (ключи в hex) из событий живого ядра — наблюдается из UI;
    // единый коллектор в coreScope, иначе события делятся между коллекторами.
    private val _connectedPeers = MutableStateFlow(emptySet<String>())
    val connectedPeers: StateFlow<Set<String>> = _connectedPeers.asStateFlow()

    // Метки состояния каналов по комнатам из событий ядра (connecting/open/closed).
    private val _channelStates = MutableStateFlow(emptyMap<String, String>())
    val channelStates: StateFlow<Map<String, String>> = _channelStates.asStateFlow()

    // Установленные DM-сессии ядра («dm-established»): ключ — room_id события либо
    // «core», транспортные состояния приходят с пустым room_id.
    private val _dmSessions = MutableStateFlow(emptySet<String>())
    val dmSessions: StateFlow<Set<String>> = _dmSessions.asStateFlow()

    // Принятые операции связки устройств (C2/F-z53): ядро отдаёт грант и ответ
    // меткой состояния канала, клиент показывает обмен в диалоге комнаты.
    private val _deviceLinkNotices = MutableStateFlow(emptyList<DeviceLinkNotice>())
    val deviceLinkNotices: StateFlow<List<DeviceLinkNotice>> = _deviceLinkNotices.asStateFlow()

    // Отказы приёма конвертов ядром (C7): причина по коду типа из реестра type_codes
    // видна пользователю, а не остаётся только в логе.
    private val _envelopeRejections = MutableStateFlow(emptyList<EnvelopeRejectionNotice>())
    val envelopeRejections: StateFlow<List<EnvelopeRejectionNotice>> =
        _envelopeRejections.asStateFlow()

    // Голосовые сообщения комнаты: аудио и manifest хранятся в media_chunks
    // общего хранилища (shared jvm-вариант на этой стадии).
    private val voiceStorage = VoiceMessageStorage(storage)

    // Прогресс приёма медиа из событий ядра — записи media_transfers хранилища:
    // UI и докачка читают их, а не держат состояние передачи в памяти клиента.
    private val mediaTracker = MediaTransferStateTracker(storage)

    init {
        // События живого ядра: подтверждения доставки и входящие конверты (сырые
        // CoreEventRecord, чтобы получить байты конверта для записи в лог).
        if (coreGateway != null) {
            val gw = coreGateway
            coreScope.launch {
                val puller = gw.events()
                var idleStreak = 0
                while (true) {
                    val pollStart = System.nanoTime()
                    // Интервалы опроса — из профиля текущего режима ожидания (Ф6).
                    val pollTimeoutMs = standbyPolicy.profile.eventPollTimeoutMs
                    val record = puller.next(pollTimeoutMs.toInt())
                    if (record == null) {
                        val waitedMs = (System.nanoTime() - pollStart) / 1_000_000
                        if (waitedMs >= pollTimeoutMs / 2) {
                            // Настоящее ядро действительно ждало таймаут — холостой
                            // опрос: наращиваем паузу, чтобы не будить корутину в фоне
                            // и не держать слот ядра чаще нужного (F-z66).
                            idleStreak++
                            delay(idleBackoffMs(idleStreak))
                        } else {
                            // Фейковый шлюз отдаёт null сразу не блокируясь: без паузы
                            // коллектор занимает поток диспетчера намертво и корутины
                            // остальных тестов зоны голодают на общем пуле.
                            delay(standbyPolicy.profile.eventPollIdleMs)
                        }
                        continue
                    }
                    idleStreak = 0
                    // Одно битое событие не должно убивать цикл событий: иначе после
                    // первого исключения входящие конверты перестают обрабатываться
                    // вообще, и диалог застывает на старых данных.
                    try {
                    when (record) {
                        is CoreEventRecord.DeliveryAckReceived -> onDeliveryAck(record)
                        is CoreEventRecord.EnvelopeReceived -> onEnvelopeReceived(record)
                        is CoreEventRecord.PeerConnected -> {
                            val keyHex = record.keyBytes32.toHex()
                            // Инфра-узел (bootstrap/relay) на проводе — ядро присылает
                            // PeerConnected на любое соединение; к диалогу клиентов такое
                            // соединение не относится и в счётчик пиров не идёт.
                            if (keyHex in infraPeerKeys) {
                                logDebug(TAG, "peer connected: $keyHex (инфра-узел)")
                                // Инфра-узел на проводе — ядро резервирует на нём
                                // circuit сразу после соединения. Публикуем этот
                                // маршрут в DHT без ожидания планового тика: иначе
                                // пир читает старую запись и долает LAN-адрес
                                // устройства, закрытый снаружи (диагноз A7 B1).
                                coreScope.launch {
                                    delay(INFRA_CONNECTED_ANNOUNCE_DELAY_MS)
                                    reannounceNow(gw, "infra-connected")
                                }
                            } else {
                                logDebug(TAG, "peer connected: $keyHex")
                                _connectedPeers.value = _connectedPeers.value + keyHex
                                // Возврат соединения (F6): план события CONNECTION_RETURN —
                                // терминальные failed явно возвращаются в очередь по факту
                                // подключения (F-z101), иначе дренаж сам failed не разбирает
                                // по сроку и отбившийся пир зациклил бы отправку.
                                val returnPlan = recoveryPlan(SurvivalEvent.CONNECTION_RETURN)
                                if (RecoveryStep.REQUEUE_FAILED_OUTBOX in returnPlan) {
                                    requeueFailedOutbox()
                                }
                                // Реконнект пира (линия Ф6): он становится держателем наших
                                // SF-блобов, у него запрашиваем свои (§2.3).
                                sfCoordinator.onPeerConnected(keyHex)
                                // Тот же пир мог быть отправителем незавершённой передачи
                                // (рестарт отправителя): докачиваем недостающие чанки.
                                fileDriver.onPeerReconnected(keyHex)
                                // Возврат связи (§Ф5): наши исходящие передачи этого пира
                                // продолжаются по плану докачки, а не повтор с нуля.
                                val resumed = fileDriver.resumeOutgoingOfPeer(keyHex)
                                if (resumed.isNotEmpty()) {
                                    _mediaTransfers.value = mediaTransfers()
                                    logDebug(TAG, "file outgoing resumed: ${resumed.size}")
                                }
                                // Пир подключился — пробуем отправить накопившиеся pending-конверты.
                                // Небольшая задержка даёт время на завершение Noise-рукопожатия.
                                coreScope.launch {
                                    delay(PEER_CONNECT_RESEND_DELAY_MS)
                                    if (RecoveryStep.DRAIN_PENDING_OUTBOX in returnPlan) {
                                        resendPendingOutbox(System.currentTimeMillis())
                                    }
                                }
                            }
                        }
                        is CoreEventRecord.PeerDisconnected -> {
                            val keyHex = record.keyBytes32.toHex()
                            _connectedPeers.value = _connectedPeers.value - keyHex
                            sfCoordinator.onPeerDisconnected(keyHex)
                            // Обрыв пира (§Ф5 «молчаливой потери нет»): его
                            // незавершённые передачи явно приостанавливаются с
                            // причиной, звонки получают контекст отказа.
                            pauseTransfersOfPeer(keyHex)
                            // Обрыв посреди отправки (§Ф5): наши исходящие передачи этого
                            // пира встают на паузу с причиной, прогресс сохранён.
                            val pausedOutgoing = fileDriver.pauseOutgoingOfPeer(keyHex)
                            if (pausedOutgoing.isNotEmpty()) {
                                _mediaTransfers.value = mediaTransfers()
                            }
                            noteCallPeerGone(keyHex)
                        }
                        is CoreEventRecord.ChannelStateChanged -> {
                            // Пустой room_id у транспортных состояний — в логе это «core».
                            val roomHex = record.roomIdBytes32.toHex()
                            val roomLabel = roomHex.ifEmpty { "core" }
                            logDebug(TAG, "channel state: room=$roomLabel state=${record.stateString}")
                            if (roomHex.isNotEmpty()) {
                                _channelStates.value =
                                    _channelStates.value + (roomHex to record.stateString)
                            }
                            if (record.stateString == DM_ESTABLISHED_STATE) {
                                logDebug(TAG, "dm-established:$roomLabel сессия с пиром установлена")
                                _dmSessions.value = _dmSessions.value + roomLabel
                                // B1/Ф6: WANT (sf_request_blobs) на PeerConnected мог уйти
                                // ДО поднятия DM-сессии и тихо отказаться — перезапрашиваем
                                // свои блобы у всех известных пиров при установлении сессии.
                                for (peer in _connectedPeers.value) {
                                    sfCoordinator.onPeerConnected(peer)
                                }
                            }
                            // Операции связки устройств (C2/F-z53): грант и запечатанный
                            // ответ проходят общий путь приёма ядра и наружу отдаются
                            // меткой состояния канала — без этого обмен виден только в логе.
                            val linkKind = deviceLinkKindOf(record.stateString)
                            if (linkKind != null) {
                                logDebug(TAG, "device-link:$roomLabel ${linkKind.name.lowercase()}")
                                _deviceLinkNotices.value =
                                    (_deviceLinkNotices.value +
                                        DeviceLinkNotice(roomHex, linkKind, System.currentTimeMillis()))
                                        .takeLast(DEVICE_LINK_NOTICES_CAP)
                            }
                            // Отказ приёма конверта (C7): строка «e2ee-rejected:<код>(причина)»
                            // называет причину по коду типа — она уходит в диагностику клиента.
                            envelopeRejectionOf(record.stateString)?.let { rejection ->
                                logDebug(
                                    TAG,
                                    "envelope rejected: room=$roomLabel code=${rejection.code} " +
                                        "reason=${rejection.reason ?: "—"}"
                                )
                                _envelopeRejections.value =
                                    (_envelopeRejections.value +
                                        EnvelopeRejectionNotice(
                                            roomHex, rejection, System.currentTimeMillis()
                                        ))
                                        .takeLast(ENVELOPE_REJECTION_NOTICES_CAP)
                            }
                        }
                        // События медиа и звонков ядра (F-39 аудита): desktop маппит и
                        // логирует их, Android молча отбрасывал в else — при подключении
                        // слоёв прогресс передачи и состояния сессии были бы невидимы.
                        is CoreEventRecord.MediaTransferProgress -> {
                            logDebug(
                                TAG,
                                "media progress: transfer=" + record.transferIdBytes32.toHex() +
                                    " media=" + record.mediaIdBytes32.toHex() +
                                    " chunks=" + record.receivedChunks + "/" + record.totalChunks +
                                    " status=" + record.statusString
                            )
                            // Отвергнутая политикой передача не возвращается в приём
                            // чужым событием прогресса (F-z62).
                            if (record.transferIdBytes32.toHex() in rejectedTransfers) {
                                logDebug(
                                    TAG,
                                    "media progress skipped: transfer=" +
                                        record.transferIdBytes32.toHex() +
                                        " отвергнута политикой клиента"
                                )
                            } else {
                                // Тот же маппинг, что у desktop (F-39): строка статуса
                                // ядра -> MediaStatus общего домена, запись попадает в
                                // media_transfers.
                                mediaTracker.onEvent(
                                    CoreEvent.MediaTransferProgress(
                                        transferId = record.transferIdBytes32.toHex(),
                                        mediaId = record.mediaIdBytes32.toHex(),
                                        receivedChunks = record.receivedChunks,
                                        totalChunks = record.totalChunks,
                                        status =
                                            MediaStatus.fromName(record.statusString)
                                                ?: MediaStatus.PENDING
                                    ),
                                    System.currentTimeMillis()
                                )
                                clearPauseOnProgress(
                                    record.transferIdBytes32.toHex(),
                                    record.receivedChunks
                                )
                                _mediaTransfers.value = mediaTransfers()
                            }
                        }
                        is CoreEventRecord.FileTransferProgress -> {
                            // Реальный транспорт (Фазы 5): событие несёт transfer_id и
                            // счётчики чанков, но не media_id, а имена состояний — набор
                            // C5 (sending/receiving/completed/failed). Без этой ветви
                            // прогресс уходил в else и передача в UI не была видна —
                            // зелено было только на фейковом шлюзе со старой формой.
                            val transferHex = record.transferIdBytes32.toHex()
                            val status = MediaStatus.fromCoreState(record.stateString)
                            if (status == null) {
                                logDebug(
                                    TAG,
                                    "file progress skipped: состояние вне набора C5: " +
                                        record.stateString
                                )
                            } else if (transferHex in rejectedTransfers) {
                                // Отвергнутая политикой передача не возвращается в приём
                                // чужим событием прогресса (F-z62).
                                logDebug(
                                    TAG,
                                    "file progress skipped: transfer=$transferHex " +
                                        "отвергнута политикой клиента"
                                )
                            } else {
                                logDebug(
                                    TAG,
                                    "file progress: transfer=$transferHex chunks=" +
                                        record.indexU64 + "/" + record.totalU64 +
                                        " state=" + record.stateString
                                )
                                // Тот же маппинг, что в RealTransportRepository домена:
                                // счётчики зажимаются в Int (событие беззнаковое), идентификатор
                                // медиа трекер дотаскивает из своей записи по transfer_id.
                                mediaTracker.onEvent(
                                    CoreEvent.MediaTransferProgress(
                                        transferId = transferHex,
                                        mediaId = "",
                                        receivedChunks =
                                            record.indexU64.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                                        totalChunks =
                                            record.totalU64.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                                        status = status
                                    ),
                                    System.currentTimeMillis()
                                )
                                clearPauseOnProgress(
                                    transferHex,
                                    record.indexU64.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                                )
                                // Завершённая сборка из ядра (§Ф5): файл забирается и
                                // чанки складываются через шов — иначе байты остались бы
                                // внутри ядра и получатель их не увидел.
                                if (status == MediaStatus.RECEIVED) drainCompletedFiles()
                                _mediaTransfers.value = mediaTransfers()
                            }
                        }
                        is CoreEventRecord.CallSessionStateChanged -> {
                            onCallSessionEvent(record)
                            _callSessions.value = callSessionStore.sessions()
                        }
                        // Ветка else намеренно остаётся, хотя when исчерпывающий: shared
                        // может добавить вариант CoreEventRecord (инкременты C5), и
                        // исчерпывающий when молча сломал бы сборку зоны на чужой правке.
                        else -> Unit
                    }
                    } catch (t: Throwable) {
                        logDebug(TAG, "event loop: событие пропущено после ошибки: " + t)
                    }
                }
            }
        }
    }

    // Сохранить локальное голосовое в media_chunks и вернуть нормализованную модель.
    fun saveVoiceMessage(message: VoiceMessage): VoiceMessage? =
        voiceStorage.save(message)

    // Отправка голосового сообщения: локальное сохранение + конверт MEDIA_REF (0x08)
    // в outbox — тот же путь доставки, что и у текста: при офлайн-адресате запись
    // уходит SF-блобом держателям (линия Ф6), после офлайна доходит как вложение.
    fun sendVoiceMessage(roomIdHex: String, recorded: RecordedVoice): SendStatus {
        val file = File(recorded.path)
        if (!file.isFile) return SendStatus.Failed("файл записи недоступен")
        moderationBlock(roomIdHex, System.currentTimeMillis())?.let {
            return SendStatus.Failed(it)
        }
        // Хеш содержимого считаем ДО сохранения и кодирования: нечитаемый файл
        // даёт null, а кодек домена подставил бы 32 нулевых байта вместо хеша —
        // получатель никогда не собрал бы файл (F5 аудита клиентов).
        val contentHash = AttachmentHasher.sha256Hex(file)
            ?: return SendStatus.Failed(MediaRefSendPolicy.unreadableFileRefusal(file.path))
        val timestampMs = System.currentTimeMillis()
        val mediaIdHex = voiceMediaId(roomIdHex, timestampMs, recorded.sizeBytes)
        val saved = voiceStorage.save(
            VoiceMessage(
                id = mediaIdHex,
                roomIdHex = roomIdHex,
                path = file.canonicalPath,
                durationMs = recorded.durationMs,
                sizeBytes = recorded.sizeBytes,
                timestampMs = timestampMs
            )
        ) ?: return SendStatus.Failed("не удалось сохранить голосовое сообщение")
        val payload = RoomOpsCodec.encodeMediaRef(
            MediaRefOp(
                mediaIdHex = mediaIdHex,
                transferId = "voice-" + mediaIdHex.take(16),
                fileName = "voice-" + timestampMs + ".m4a",
                mimeType = "audio/mp4",
                totalSizeBytes = saved.sizeBytes,
                totalChunks = AttachmentHasher.chunkCount(saved.sizeBytes),
                finalHashHex = contentHash
            )
        )
        return submitEnvelope(roomIdHex, EnvelopeType.MEDIA_REF.code, payload)
    }

    // Детерминированный media_id голосового сообщения (как у вложений): от комнаты,
    // времени и размера — тот же путь дедупа, что и attachmentMediaId.
    fun voiceMediaId(roomIdHex: String, timestampMs: Long, sizeBytes: Long): String =
        RoomOpsCodec.bytesToHex(
            MessageDigest.getInstance("SHA-256")
                .digest(
                    ("spider-chat/v1/voice/" + roomIdHex + "/" + timestampMs + "/" + sizeBytes)
                        .toByteArray(Charsets.UTF_8)
                )
        )

    // Передачи медиа из хранилища: прогресс приёма по чанкам для UI и докачки.
    fun mediaTransfers(): List<MediaTransferRecord> =
        MediaStatus.entries
            .flatMap { storage.mediaTransfersByStatus(it) }
            .distinctBy { it.transferId }
            .sortedByDescending { it.updatedAtMs }

    // Те же записи как поток: экран перерисовывается по ходу приёма без опроса.
    private val _mediaTransfers = MutableStateFlow(emptyList<MediaTransferRecord>())
    val mediaTransfersFlow: StateFlow<List<MediaTransferRecord>> = _mediaTransfers.asStateFlow()

    // Запись передачи по media_id вложения: карточка вложения показывает реальный
    // прогресс чанков, когда ядро ведёт передачу, а не имитацию шагов.
    fun mediaTransferOf(mediaIdHex: String): MediaTransferRecord? =
        mediaTransfers().firstOrNull { it.mediaId == mediaIdHex }

    // Причины отказов политики приёма для UI: экран показывает, почему передача
    // сорвана, а не молчаливый FAILED.
    // Возобновления исходящих передач (§Ф5 durable-resume): по ним UI показывает,
    // с какого чанка передача продолжена вместо «начала заново».
    fun transferResumes(): Map<String, OutgoingResumeEntry> = fileDriver.outgoingResumes()

    // Отказы возобновления исходящих передач (§Ф5): причина видна UI вместо
    // молчаливого «начато заново».
    fun transferResumeRefusals(): Map<String, String> = fileDriver.outgoingResumeRefusals()

    fun transferRejections(): Map<String, String> =
        mediaRejections.mapValues { (_, refusal) -> policyRefusalLabel(refusal) }

    // Политика приёма медиа (F-z62 аудита): ядро ресурсы приёмника не ограничивает,
    // поэтому клиент отвергает передачу по заявленному размеру и числу активных
    // ДО приёма — явным статусом FAILED с причиной, а не ростом состояния.
    private fun applyMediaReceivePolicy(payload: ByteArray, senderKeyHex: String) {
        val decoded = RoomOpsCodec.decodeMediaRef(payload)
        if (decoded !is DomainResult.Success) return
        val op = decoded.value
        if (op.transferId in rejectedTransfers) return
        val activeCount = MediaTransferLimits.activeOf(mediaTransfers()).size
        val rejection = MediaTransferLimits.rejection(
            activeCount = activeCount,
            totalSizeBytes = op.totalSizeBytes
        )
        if (rejection == null) {
            // Отправитель передачи (§Ф5): обрыв его канала обязан явно
            // приостановить передачу с причиной, а не оставить молча в приёме.
            transferSenders[op.transferId] = senderKeyHex
            return
        }
        rejectedTransfers += op.transferId
        mediaRejections[op.transferId] = PolicyRefusal(
            rejection = rejection,
            activeCount = activeCount,
            maxActive = MediaTransferLimits.effectiveMaxActive(),
            maxFileBytes = MediaTransferLimits.effectiveMaxFileBytes()
        )
        logDebug(
            TAG,
            "media rejected: transfer=" + op.transferId +
                " reason=" + policyRefusalLabel(mediaRejections.getValue(op.transferId))
        )
        // Запись идёт в хранилище (как у трекера прогресса), иначе поток и
        // mediaTransfers() разошлись бы: один читает память, другой — хранилище.
        storage.saveMediaTransfer(
            MediaTransferRecord(
                transferId = op.transferId,
                mediaId = op.mediaIdHex,
                totalSizeBytes = op.totalSizeBytes,
                totalChunks = op.totalChunks,
                receivedChunks = 0,
                status = MediaStatus.FAILED,
                createdAtMs = System.currentTimeMillis(),
                updatedAtMs = System.currentTimeMillis()
            )
        )
        _mediaTransfers.value = mediaTransfers()
    }

    // Буфер конвертов, пришедших на запертое хранилище (§C6.3): писать некуда, пока
    // пользователь не ввёл PIN, поэтому события ядра копим до разблокировки.
    private val lockedEnvelopeBuffer = ArrayDeque<ByteArray>()

    // Ограниченный буфер: поток событий ядра не должен растить память, пока на виду
    // PIN-экран; переполнение — явная потеря с записью в лог, не молчание.
    private fun bufferLockedEnvelope(envelopeBytes: ByteArray) {
        if (lockedEnvelopeBuffer.size >= LOCKED_ENVELOPE_BUFFER_CAP) {
            logDebug(
                TAG,
                "envelope dropped: буфер запертого хранилища полон " +
                    "($LOCKED_ENVELOPE_BUFFER_CAP)"
            )
            return
        }
        lockedEnvelopeBuffer.addLast(envelopeBytes)
        logDebug(TAG, "envelope buffered: хранилище заперто, буфер=${lockedEnvelopeBuffer.size}")
    }

    // Докачка буфера после unlock(pin): то, что пришло, пока хранилище было заперто.
    fun onStorageUnlocked() {
        if (lockedEnvelopeBuffer.isEmpty()) return
        val pending = lockedEnvelopeBuffer.toList()
        lockedEnvelopeBuffer.clear()
        var applied = 0
        for (raw in pending) {
            if (storage.locked) {
                bufferLockedEnvelope(raw)
                break
            }
            applyReceivedEnvelope(raw)
            applied += 1
        }
        logDebug(TAG, "envelope buffer drained: applied=$applied")
    }

    // Принятые кадры сигналинга звонка (C3 0x09): медиа-стека в клиенте нет
    // (F-z55 аудита), но проводка сигналинга работает и видна UI.
    private val _callSignals = MutableStateFlow(emptyList<CallSignalOp>())
    val callSignals: StateFlow<List<CallSignalOp>> = _callSignals.asStateFlow()

    // Сессии звонка из событий ядра: общий store домена держит участников и времена,
    // поток отдаёт список для экрана «Звонки».
    private val callSessionStore = CallSessionStore()
    private val _callSessions = MutableStateFlow(emptyList<CallSession>())
    val callSessions: StateFlow<List<CallSession>> = _callSessions.asStateFlow()

    // Паузы передач (§Ф5): оверлей общей модели домена поверх durable-записей —
    // причина и прогресс на момент паузы живут в нём, а не в копии клиента.
    // Неперсистентен намеренно: поля причины в записи передачи нет (эскалация A3).
    private val pauseRegistry = MediaPauseRegistry()

    // Отправитель передачи по media_ref (§Ф5): нужен, чтобы обрыв пира
    // приостановил именно его передачи.
    private val transferSenders = mutableMapOf<String, String>()

    // Контекст окончания звонков (§Ф5): событие ядра причину не несёт
    // (эскалация A3 §3.1), клиент запоминает свой контекст для UI.
    private val callEndContexts = mutableMapOf<String, CallEndContext>()

    // Причины остановки передач для UI в таксономии домена (§Ф5): отказ
    // политики, пауза после обрыва и отказ отправки — одной картой.
    fun transferInterrupts(): Map<String, TransferInterrupt> {
        val out = mutableMapOf<String, TransferInterrupt>()
        // Отказ политики приёма — вариант перечисления домена в таксономию передачи.
        mediaRejections.forEach { (id, refusal) -> out[id] = refusal.rejection.toTransferInterrupt() }
        pauseRegistry.all().forEach { (id, pause) -> out[id] = pause.reason }
        for (t in mediaTransfers()) {
            fileDriver.interruptOf(t.transferId)?.let { out[t.transferId] = it }
        }
        return out
    }

    // Паузы передач для UI (§Ф5): оверлей домена даёт фазе PAUSED вместо «в полёте».
    fun transferPauses(): Map<String, PausedTransfer> = pauseRegistry.all()

    // Контексты окончания звонков для UI (§Ф5).
    fun callEndContexts(): Map<String, CallEndContext> = callEndContexts.toMap()

    // Аномалии переходов звонков (§Ф5): store ведёт их явно, UI не молчит.
    fun callAnomalies(): List<String> = callSessionStore.lastAnomalies()

    // Обрыв пира: его незавершённые передачи паузуются с причиной (§Ф5).
    private fun pauseTransfersOfPeer(peerKeyHex: String) {
        // Правило обрыва пира и оверлей пауз — общая модель домена (§Ф5).
        val ids = pauseRegistry.pauseTransfersOfPeer(
            records = mediaTransfers(),
            senderByTransfer = transferSenders.toMap(),
            peerKeyHex = peerKeyHex,
            receivedAtPauseOf = { id -> storage.mediaTransfer(id)?.receivedChunks ?: 0 }
        )
        for (id in ids) logDebug(TAG, "media paused: transfer=$id reason=peer_gone")
        if (ids.isNotEmpty()) _mediaTransfers.value = mediaTransfers()
    }

    // Снятие паузы по потоку прогресса (§Ф5): терминальная фаза либо реальный
    // рост принятых чанков сверх сохранённого на паузе.
    private fun clearPauseOnProgress(transferIdHex: String,receivedChunks:Int){
       val record = storage.mediaTransfer(transferIdHex)
       val terminalNow = record != null && record.status.isTerminalTransfer()
       // Снятие паузы по потоку прогресса — правило общей модели домена (§Ф5).
       if (pauseRegistry.clearOnProgress(transferIdHex,receivedChunks,terminalNow)) {
           logDebug(TAG,"media resumed:transfer=$transferIdHex")
           _mediaTransfers.value = mediaTransfers()
      }
   }

   // Обрыв пира посреди звонка (§Ф5):контекст отказа запоминается,чтобы UI
   // показал причину,когда придёт терминальное событие сессии.
   private fun noteCallPeerGone(peerKeyHex:String){
       for (s in callSessionStore.sessions()){
           if (s.state == CallSessionState.ENDED || s.state == CallSessionState.FAILED) continue
           if (peerKeyHex !in s.participants) continue
           callEndContexts[RoomOpsCodec.bytesToHex(s.sessionId)] = CallEndContext.PEER_GONE
       }
   }

    // Передачи, отвергнутые политикой клиента (F-z62): их прогресс не трекаем —
    // иначе сорванная передача снова стала бы «принимающей» от чужого события.
    private val rejectedTransfers = mutableSetOf<String>()

    // Отказы политики приёма (§Ф5): вариант перечисления домена с пределами на
    // момент решения; запись передачи причины не хранит (модель общего домена).
    private val mediaRejections = mutableMapOf<String, PolicyRefusal>()

    // Отправка кадра сигналинга звонка: payload собирает общий RoomOpsCodec
    // (call-signaling-spec v1), конверт уходит типом 0x09.
    fun sendCallSignal(roomIdHex: String, op: CallSignalOp): SendStatus =
        submitEnvelope(
            roomIdHex,
            EnvelopeType.CALL_SIGNAL.code,
            // Payload кодирует ядро (callSignalEncode), если шлюз подключён —
            // единый кодек провода вместо локальной копии (F-z55).
            callGateway?.encodeSignal(op) ?: RoomOpsCodec.encodeCallSignal(op)
        )

    // --- Звонок: состояние для UI (паритет с desktop) ---

    // Сессии, завершённые локально: кадра «bye» в call_signal v1 нет, поэтому
    // локальное завершение живёт в памяти контроллера и фильтрует и входящий
    // offer, и активную сессию.
    private val locallyEndedCalls = mutableSetOf<String>()

    // Кадры сигналинга комнаты из лога с автором: свои отправки и приём одним
    // разбором кодекка — UI и тесты смотрят на одну и ту же картину.
    fun callSignalRecords(roomIdHex: String): List<CallSignalRecord> =
        storage.envelopesOfRoom(roomIdHex)
            .filter { it.typeCode == EnvelopeType.CALL_SIGNAL.code }
            .mapNotNull { stored ->
                val op = try {
                    callGateway?.decodeSignal(stored.payloadBytes)
                        ?: when (val r = RoomOpsCodec.decodeCallSignal(stored.payloadBytes)) {
                            is DomainResult.Success -> r.value
                            is DomainResult.Error -> null
                        }
                } catch (_: Exception) {
                    null
                }
                op?.let { CallSignalRecord(stored.authorKeyHex, it) }
            }

    // Сессии, завершённые кадром bye/decline (любая сторона, C3 v2.2): такие
    // сессии не всплывают ни как входящий offer, ни как активный звонок.
    private fun remoteEndedCalls(roomIdHex: String): Set<String> =
        callSignalRecords(roomIdHex)
            .filter { it.op.kind == CallSignalKind.BYE || it.op.kind == CallSignalKind.DECLINE }
            .map { it.op.sessionIdHex }
            .toSet()

    // Входящий offer без нашего ответа либо null — основа кнопки «Принять».
    fun pendingIncomingOffer(roomIdHex: String): CallSignalRecord? {
        val records = callSignalRecords(roomIdHex)
        val ended = remoteEndedCalls(roomIdHex)
        val offer = records.lastOrNull {
            it.op.kind == CallSignalKind.OFFER && it.authorKeyHex != authorKeyHex
        } ?: return null
        if (offer.op.sessionIdHex in locallyEndedCalls || offer.op.sessionIdHex in ended) return null
        val answered = records.any {
            it.op.kind == CallSignalKind.ANSWER &&
                it.authorKeyHex == authorKeyHex &&
                it.op.sessionIdHex == offer.op.sessionIdHex &&
                it.op.seq > offer.op.seq
        }
        return offer.takeIf { !answered }
    }

    // Исходящий звонок: своя сессия и offer. Поле SDP несёт честное описание
    // медиа-потока (PCM 16 кГц моно, 20 мс), а не заглушку: транспортом служит
    // сам канал комнаты, RTP/WebRTC в архитектуре нет (call-audio-spec v1).
    fun startCall(roomIdHex: String): SendStatus {
        val sessionId = newCallSessionIdHex()
        callRoomBySession[sessionId] = roomIdHex
        return sendCallSignal(
            roomIdHex,
            CallSignalOp(
                version = RoomOpsCodec.CALL_SIGNAL_VERSION,
                kind = CallSignalKind.OFFER,
                sessionIdHex = sessionId,
                seq = nextCallSeq(roomIdHex, sessionId),
                body = CallSignalBody.Offer(CALL_MEDIA_DESCRIPTION)
            )
        )
    }

    // Ответ на offer той же сессии: answer с тем же заполнителем SDP.
    fun answerCall(roomIdHex: String, sessionIdHex: String): SendStatus {
        val sessionKey = try {
            RoomOpsCodec.hexToBytes(sessionIdHex)
        } catch (_: IllegalArgumentException) {
            return SendStatus.Failed("сессия звонка должна быть hex")
        }
        if (sessionKey.size != Envelope.KEY_SIZE) {
            return SendStatus.Failed("сессия звонка должна быть 32 байтами")
        }
        callRoomBySession[sessionIdHex] = roomIdHex
        return sendCallSignal(
            roomIdHex,
            CallSignalOp(
                version = RoomOpsCodec.CALL_SIGNAL_VERSION,
                kind = CallSignalKind.ANSWER,
                sessionIdHex = sessionIdHex,
                seq = nextCallSeq(roomIdHex, sessionIdHex),
                body = CallSignalBody.Answer(CALL_MEDIA_DESCRIPTION)
            )
        )
    }

    // Поднять медиа-путь сессии: захват микрофона + воспроизведение.
    // Комната берётся из карты, заполненной в startCall/answerCall.
    private fun startCallAudio(sessionHex: String) {
        val roomIdHex = callRoomBySession[sessionHex] ?: run {
            logDebug(TAG, "call audio: комната сессии неизвестна, медиа не стартует")
            return
        }
        val ok = callAudioEngine.start(sessionHex) { payload -> sendAudioFrame(roomIdHex, payload) }
        logDebug(TAG, "call audio: start session=" + sessionHex.take(12) + " ok=" + ok)
    }

    private fun stopCallAudio(sessionHex: String) {
        callAudioEngine.stop()
        callRoomBySession.remove(sessionHex)
        logDebug(TAG, "call audio: stop session=" + sessionHex.take(12))
    }

    // Аудиокадр звонка: конверт 0x09/0x04 мимо лога и outbox — живой поток,
    // ретрансляция бессмысленна. seq из отдельного диапазона (AUDIO_SEQ_BASE),
    // prev_hash нулевой (проверяется только для seq == 0). Подпись ставит ядро.
    private fun sendAudioFrame(roomIdHex: String, payload: ByteArray) {
        val roomId = try {
            roomIdHex.fromHex()
        } catch (_: Exception) {
            return
        }
        val envelope = Envelope(
            version = Envelope.VERSION,
            type = EnvelopeType.CALL_SIGNAL.code,
            roomId = roomId,
            authorKey = authorKeyHex.fromHex(),
            seq = CallAudioEngine.AUDIO_SEQ_BASE + audioFrameSeq.getAndIncrement(),
            prevHash = ByteArray(Envelope.KEY_SIZE),
            timestampMs = System.currentTimeMillis(),
            payload = payload,
            signature = ByteArray(Envelope.SIGNATURE_SIZE)
        )
        val raw = Envelope.encode(envelope)
        when (val opened = openChannel(roomIdHex)) {
            is DomainResult.Success -> transport.sendEnvelope(opened.value, raw)
            is DomainResult.Error -> Unit // кадр потерян — для живого аудио это норма
        }
    }

    // Отклонение входящего вызова: кадр decline (C3 v2.2) уходит пиру,
    // offer перестаёт быть pending и у нас, и у него.
    fun declineCall(sessionIdHex: String, roomIdHex: String? = null) {
        sendCallEndFrame(sessionIdHex, CallSignalKind.DECLINE, roomIdHex)
        finishCallLocally(sessionIdHex)
    }

    // Локальное завершение звонка (§Ф5): кадр bye (C3 v2.2) уходит пиру,
    // причина — LOCAL_CANCEL.
    fun endCallLocally(sessionIdHex: String, roomIdHex: String? = null) {
        sendCallEndFrame(sessionIdHex, CallSignalKind.BYE, roomIdHex)
        finishCallLocally(sessionIdHex)
    }

    // Кадр завершения/отклонения звонка (C3 v2.2): комната берётся из аргумента
    // либо из карты сессий; без комнаты кадр не отправить — только локальное
    // завершение (как до v2.2).
    private fun sendCallEndFrame(sessionIdHex: String, kind: CallSignalKind, roomIdHex: String?) {
        val room = roomIdHex ?: callRoomBySession[sessionIdHex] ?: run {
            logDebug(TAG, "call end frame: комната сессии неизвестна, кадр не отправлен")
            return
        }
        sendCallSignal(
            room,
            CallSignalOp(
                version = RoomOpsCodec.CALL_SIGNAL_VERSION,
                kind = kind,
                sessionIdHex = sessionIdHex,
                seq = nextCallSeq(room, sessionIdHex),
                body = CallSignalBody.Empty
            )
        )
    }

    private fun finishCallLocally(sessionIdHex: String) {
        stopCallAudio(sessionIdHex)
        locallyEndedCalls += sessionIdHex
        callEndContexts[sessionIdHex] = CallEndContext.LOCAL_CANCEL
        // Дергаем токен обновления: иначе remember(...) в UI не пересчитывается
        // и панель звонка не исчезает после «Завершить».
        _messagesRefresh.value = _messagesRefresh.value + 1
    }

    fun callFailureReasonOf(sessionIdHex: String): CallFailureReason =
        CallFailureReason.UNKNOWN.fromContext(
            callEndContexts[sessionIdHex] ?: CallEndContext.UNKNOWN_EVENT
        )

    // Состояние UI звонка из домена: сессии + входящий offer + локальные и
    // удалённые (bye/decline) завершения.
    fun activeCallState(roomIdHex: String): CallUiState =
        CallUiStateDeriver.derive(
            sessions = callSessions.value,
            pendingOffer = pendingIncomingOffer(roomIdHex)?.op,
            nowMs = System.currentTimeMillis(),
            locallyEnded = locallyEndedCalls,
            remoteEnded = remoteEndedCalls(roomIdHex)
        )

    // Состояние звонка комнаты текстом для UI; пусто — сигналинга не было.
    fun callStateText(roomIdHex: String): String {
        val last = callSignalRecords(roomIdHex).lastOrNull() ?: return ""
        val who = if (last.authorKeyHex == authorKeyHex) "вы" else last.authorKeyHex.take(8)
        val kind = when (last.op.kind) {
            CallSignalKind.OFFER -> "offer"
            CallSignalKind.ANSWER -> "ответ"
            CallSignalKind.ICE_CANDIDATE -> "кандидат"
            CallSignalKind.BYE -> "завершение"
            CallSignalKind.DECLINE -> "отклонение"
        }
        return "звонок: $kind от $who (сессия ${last.op.sessionIdHex.take(8)})"
    }

    // Идентификатор сессии звонка: 32 случайных байта hex-строкой.
    private fun newCallSessionIdHex(): String =
        ByteArray(Envelope.KEY_SIZE)
            .also { bytes -> java.security.SecureRandom().nextBytes(bytes) }
            .joinToString("") { "%02x".format(it) }

    // Следующий seq кадра внутри сессии: считаем по конвертам 0x09 комнаты.
    private fun nextCallSeq(roomIdHex: String, sessionId: String): Long =
        callSignalRecords(roomIdHex)
            .filter { it.op.sessionIdHex == sessionId }
            .maxOfOrNull { it.op.seq }?.plus(1) ?: 0L

    // Индекс комнаты хранится рядом с голосовыми в media_chunks.
    fun voiceMessages(roomIdHex: String): List<VoiceMessage> =
        voiceStorage.messages(roomIdHex)

    // Статусы доставки исходящих сообщений по seq; экраны пересобираются при изменении.
    private val deliveryStatuses = mutableStateOf(mapOf<Long, MessageDelivery>())

    // Seq сообщений, ждущих офлайн-доставки через SF-блоб (STORE_FORWARD, срок не
    // истёк): пузырь рисует «ждёт офлайн-доставки» вместо «отправлено» (паритет с desktop).
    private val sfWaitingSeqs = mutableSetOf<Long>()

    fun rooms(readState: RoomReadState): List<RoomListItem> =
        storage.rooms().map { room ->
            val envelopes = storage.envelopesOfRoom(room.roomIdHex)
            val last = envelopes.maxByOrNull { it.timestampMs }
            RoomListItem(
                roomIdHex = room.roomIdHex,
                name = roomName(room.metaJson) ?: "Комната " + room.roomIdHex.take(8),
                lastMessageText = last?.let { stored -> envelopeText(stored) },
                lastMessageAtMs = last?.timestampMs,
                // Непрочитанные: RoomEngine материализует состояние из записей комнаты.
                unreadCount = unreadCountOf(storage, RoomEngine(room.roomIdHex).compute(envelopes), readState)
            )
        }

    fun messages(roomIdHex: String): List<DialogMessage> =
        storage.envelopesOfRoom(roomIdHex).map { stored ->
            DialogMessage(
                seq = stored.seq,
                timestampMs = stored.timestampMs,
                text = envelopeText(stored),
                outgoing = stored.authorKeyHex == authorKeyHex,
                authorKeyHex = stored.authorKeyHex,
                // Статус доставки принадлежит ОТПРАВИТЕЛЮ: у входящей записи
                // другого автора с тем же seq (дедуп лога по паре author_key,
                // seq) своего статуса нет — иначе чужое сообщение показывало бы
                // наш пузырь «отправлено/доставлено/ошибка».
                delivery =
                    if (stored.authorKeyHex == authorKeyHex) {
                        deliveryStatuses.value[stored.seq]
                    } else {
                        null
                    },
                // Ждёт офлайн-доставки через SF-блоб (STORE_FORWARD): подпись пузыря
                // «ждёт офлайн-доставки», как на desktop (delivery-status.md §5).
                sfWaiting = stored.authorKeyHex == authorKeyHex && stored.seq in sfWaitingSeqs
            )
        }

    // Версия обновления списка сообщений: инкрементируется при входящем конверте.
    // Экраны подписываются через messagesRefresh (StateFlow + collectAsState) —
    // иначе открытый диалог показывал снимок первого входа и чужие сообщения не появлялись.
    fun messagesRefreshToken(): Long = _messagesRefresh.value

    // Модерация комнаты перед отправкой (C3 v2.1, остаток Ф4): забаненный не пишет,
    // молчащий — тоже, пока мут не истёк. Состояние берём из RoomEngine по записям
    // комнаты: движок применяет mute/kick/ban детерминированно (A3).
    private fun moderationBlock(roomIdHex: String, nowMs: Long): String? =
        moderationBlockReason(
            RoomEngine(roomIdHex).compute(storage.envelopesOfRoom(roomIdHex)),
            authorKeyHex,
            nowMs
        )

    // Отправка текстового сообщения: конверт в лог и outbox хранилища, затем канал транспорта.
    // Возвращает статус доставки для отображения в диалоге.
    fun send(roomIdHex: String, text: String): SendStatus {
        if (text.isBlank()) return SendStatus.Failed("пустое сообщение")
        moderationBlock(roomIdHex, System.currentTimeMillis())?.let {
            return SendStatus.Failed(it)
        }
        return submitEnvelope(roomIdHex, EnvelopeType.MESSAGE.code, text.toByteArray(Charsets.UTF_8))
    }

    // Отправка вложения-файла (MEDIA_REF, 0x08) с payload по кодеку домена (F-31):
    // media_id|transfer_id|имя|mime|размер|чанки|финальный хеш. Сырые байты имени
    // файла не разбирал ни один декодер — конверт был непроходим для гейта Ф5.
    // Число чанков считается от размера общим MediaChunkGapPlanner — границы те же,
    // по которым получатель просит докачку WANT; финальный хеш — настоящий SHA-256
    // содержимого, когда вызывающий прочитал файл (иначе null).
    fun sendAttachment(
        roomIdHex: String,
        fileName: String,
        sizeBytes: Long,
        contentSha256Hex: String? = null
    ): SendStatus {
        if (fileName.isBlank()) return SendStatus.Failed("без имени файла")
        moderationBlock(roomIdHex, System.currentTimeMillis())?.let {
            return SendStatus.Failed(it)
        }
        MediaRefSendPolicy.hashRefusal(contentSha256Hex, sizeBytes)?.let {
            return SendStatus.Failed(it)
        }
        val mediaIdHex = attachmentMediaId(roomIdHex, fileName, sizeBytes)
        val payload = RoomOpsCodec.encodeMediaRef(
            MediaRefOp(
                mediaIdHex = mediaIdHex,
                transferId = "att-" + mediaIdHex.take(16),
                fileName = fileName,
                mimeType = mimeOf(fileName),
                totalSizeBytes = sizeBytes,
                totalChunks = AttachmentHasher.chunkCount(sizeBytes),
                finalHashHex = contentSha256Hex
            )
        )
        return submitEnvelope(roomIdHex, EnvelopeType.MEDIA_REF.code, payload)
    }

    // Реальная отправка вложения (§Ф5): конверт media_ref в outbox И байты файла
    // чанками через файловый слой ядра. Исход честно разделяет судьбу конверта и
    // байтов: «только конверт» с причиной из таксономии домена либо отказ политики
    // приёма с текстом причины — немого «отправлено» здесь нет.
    fun sendAttachmentBytes(
        roomIdHex: String,
        fileName: String,
        sizeBytes: Long,
        contentSha256Hex: String?,
        data: ByteArray,
        peerKeyHex: String? = null
    ): AttachmentOutcome {
        if (fileName.isBlank()) return AttachmentOutcome.Refused("без имени файла")
        moderationBlock(roomIdHex, System.currentTimeMillis())?.let {
            return AttachmentOutcome.Refused(it)
        }
        // Хеш считаем от байтов, которые реально уходят чанками: пикер мог не
        // прочитать поток, и кодек домена подставил бы нули вместо хеша (F5).
        val actualHashHex = MediaRefSendPolicy.sha256Hex(data)
        MediaRefSendPolicy.mismatchRefusal(contentSha256Hex, actualHashHex)?.let {
            return AttachmentOutcome.Refused(it)
        }
        // Политика приёма и пределы (§Ф5): отказ до отправки, причина — вариант
        // перечисления домена (файл больше предела / слишком много активных).
        attachmentRefusalReason(
            fileName = fileName,
            sizeBytes = sizeBytes,
            activeCount = MediaTransferLimits.activeOf(mediaTransfers()).size
        )?.let { return AttachmentOutcome.Refused(it) }

        val mediaIdHex = attachmentMediaId(roomIdHex, fileName, sizeBytes)
        val transferId = "att-" + mediaIdHex.take(16)
        val payload = RoomOpsCodec.encodeMediaRef(
            MediaRefOp(
                mediaIdHex = mediaIdHex,
                transferId = transferId,
                fileName = fileName,
                mimeType = mimeOf(fileName),
                totalSizeBytes = sizeBytes,
                totalChunks = AttachmentHasher.chunkCount(sizeBytes),
                finalHashHex = actualHashHex
            )
        )
        val status = submitEnvelope(roomIdHex, EnvelopeType.MEDIA_REF.code, payload)
        if (status is SendStatus.Failed) return AttachmentOutcome.Refused(status.message)
        val outboxId = (status as SendStatus.Queued).outboxId

        // Отправитель передачи (§Ф5): обрыв его канала приостанавливает именно её.
        transferSenders[transferId] = peerKeyHex ?: connectedPeers.value.firstOrNull() ?: ""
        fileDriver.registerOutgoing(
            transferIdHex = transferId,
            mediaIdHex = mediaIdHex,
            totalSizeBytes = sizeBytes,
            totalChunks = AttachmentHasher.chunkCount(sizeBytes),
            peerKeyHex = peerKeyHex ?: connectedPeers.value.firstOrNull()
        )

        // Байты: файловый слой ядра требует пира на проводе. Без него чанки не уходят
        // и UI говорит об этом прямо, а не показывает доставленный файл.
        val peer = peerKeyHex ?: connectedPeers.value.firstOrNull()
            ?: return AttachmentOutcome.EnvelopeOnly(outboxId, TransferInterrupt.PEER_GONE)
        // Файловый слой ядра не подключён (тесты/сборка без нативной библиотеки):
        // байты не уходят, и UI называет это протокольным отказом, а не успехом.
        if (fileGateway == null) {
            return AttachmentOutcome.EnvelopeOnly(outboxId, TransferInterrupt.PROTOCOL)
        }
        _mediaTransfers.value = mediaTransfers()
        val sent = fileDriver.sendFile(peer, transferId, data)
        _mediaTransfers.value = mediaTransfers()
        return if (sent) {
            AttachmentOutcome.Sent(outboxId, transferId)
        } else {
            // Причина остановки отправки — из машины переходов домена (§Ф5).
            val reason = fileDriver.interruptOf(transferId) ?: TransferInterrupt.CHANNEL_LOST
            AttachmentOutcome.EnvelopeOnly(outboxId, reason)
        }
    }

    // Дренаж завершённых сборок из файлового слоя ядра (§Ф5): байты попадают в шов
    // MediaChunkStore, запись передачи становится терминальной. Возвращает transferId.
    fun drainCompletedFiles(): List<String> =
        fileDriver.pollCompleted().also { done ->
            if (done.isNotEmpty()) {
                logDebug(TAG, "file completed drained: ${done.size}")
                _mediaTransfers.value = mediaTransfers()
            }
        }

    // Детерминированный media_id вложения (32 байта) от комнаты, имени и размера.
    // Публичный: экран ищет по нему запись передачи, чтобы показать реальный прогресс.
    fun attachmentMediaId(roomIdHex: String, fileName: String, sizeBytes: Long): String =
        RoomOpsCodec.bytesToHex(
            MessageDigest.getInstance("SHA-256")
                .digest(
                    ("spider-chat/v1/media/" + roomIdHex + "/" + fileName + "/" + sizeBytes)
                        .toByteArray(Charsets.UTF_8)
                )
        )

    // MIME по расширению: достаточно для карточки вложения до подключения медиа-слоя.
    private fun mimeOf(fileName: String): String? =
        when (fileName.substringAfterLast('.', "").lowercase()) {
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "txt" -> "text/plain"
            else -> null
        }

    // Подпись записи в диалоге и списке комнат. Текст — только у MESSAGE; у
    // вложения — декод кодекка (F-31); прочие типы конвертов помечаются меткой
    // вида desktop («[конверт 0xNN]», формат без дополнения нуля — как у него):
    // сырые байты payload модерации, роли или сигнала — мусор в чате и
    // расхождение клиентов (F-32/F-36).
    private fun envelopeText(stored: StoredEnvelope): String =
        when (stored.typeCode) {
            EnvelopeType.MESSAGE.code -> String(stored.payloadBytes, Charsets.UTF_8)
            EnvelopeType.MEDIA_REF.code -> mediaRefLabel(stored.payloadBytes) ?: "вложение"
            else -> "[конверт 0x" + stored.typeCode.toString(16) + "]"
        }

    // Подпись вложения в диалоге и списке комнат: payload 0x08 — структура кодек,
    // поэтому текст берём из декодированного MediaRefOp, а не из сырых байт.
    private fun mediaRefLabel(payload: ByteArray): String? {
        val decoded = RoomOpsCodec.decodeMediaRef(payload)
        if (decoded !is DomainResult.Success) return null
        // Декодер уже возвращает MediaRefOp — приведение типа было избыточным.
        val op = decoded.value
        val name = op.fileName?.takeIf { it.isNotBlank() } ?: "вложение"
        val chunks = if (op.totalChunks > 0) ", чанков: " + op.totalChunks else ""
        return name + " (" + op.totalSizeBytes + " байт" + chunks + ")"
    }

    // Модерация как реальный конверт указанного типа с готовой полезной нагрузкой
    // (кодируется через RoomOpsCodec вызывающей стороной).
    fun sendModerationEnvelope(room: String, type: Int, payload: ByteArray): SendStatus =
        submitEnvelope(room, type, payload)

    // Вход в комнату сценария Ф4 (tests/e2e/room-moderation): канал ядра + маркер
    // точного формата гейта «room joined <hex>». Повторный вход маркер не дублирует.
    fun joinRoom(roomIdHex: String): Boolean {
        if (channels[roomIdHex] != null) return true
        return when (val opened = openChannel(roomIdHex)) {
            is DomainResult.Success -> {
                lastJoinFailureReason = null
                logDebug(TAG, "room joined $roomIdHex")
                true
            }
            is DomainResult.Error -> {
                // Причину держим для маркера исхода повторов сценария Ф4: раньше
                // отказ после всех попыток выходил без неё, и «маркер есть» не
                // отличался от «маркера без причины».
                lastJoinFailureReason = opened.error.message
                logDebug(TAG, "room join failed: $roomIdHex ${opened.error.message}")
                false
            }
        }
    }

    // Причина последнего отказа открытия канала комнаты (сценарий Ф4).
    var lastJoinFailureReason: String? = null
        internal set

    // Состав комнаты по общему движку: цели операций берём из него, без
    // предварительного обмена ключами (контракт сценария Ф4).
    fun roomMembers(roomIdHex: String): List<String> =
        RoomEngine(roomIdHex).compute(storage.envelopesOfRoom(roomIdHex)).members.keys.toList()

    // Групповое состояние эпох для UI (F-z54): строится ТОЛЬКО из shared-модели —
    // GroupEpochState.fromRecords по записям лога + groupRecordOf (кодек домена).
    // Клиент не вычисляет эпохи сам: view — чистая функция shared-состояния.
    fun groupEpochView(roomIdHex: String): GroupEpochView {
        val records = storage.envelopesOfRoom(roomIdHex).mapNotNull { groupRecordOf(it) }
        return groupEpochView(GroupEpochState.fromRecords(records), authorKeyHex)
    }

    // Модерация действием домена: общий moderationEnvelope даёт пару «код + payload»,
    // чтобы клиенты не дублировали связку операция -> код (F-32).
    fun moderate(roomIdHex: String, action: ModerationAction, targetKeyHex: String): SendStatus {
        // Self-target guard: для pin цель — автор закрепляемого сообщения,
        // а не участник из аргумента.
        val guardTarget = when (action) {
            is ModerationAction.Pin -> action.authorKeyHex
            else -> targetKeyHex
        }
        if (guardTarget.lowercase() == authorKeyHex.lowercase()) {
            return SendStatus.Failed("нельзя применить операцию к себе")
        }
        val targetKey = try {
            targetKeyHex.fromHex()
        } catch (_: NumberFormatException) {
            return SendStatus.Failed("ключ участника должен быть hex")
        }
        if (targetKey.size != Envelope.KEY_SIZE) {
            return SendStatus.Failed("ключ участника должен быть 32 байтами")
        }
        val (type, payload) = moderationEnvelope(action, targetKeyHex)
        return when (val status = submitEnvelope(roomIdHex, type, payload)) {
            is SendStatus.Queued -> {
                // Маркер гейта Ф4: операция ушла в лог комнаты.
                logDebug(TAG, "moderation sent type=0x${type.toString(16)} target=$targetKeyHex")
                status
            }
            else -> status
        }
    }

    // Маркер применённой операции модерации для гейта Ф4: цель декодируем кодеком
    // домена — печатаем после того, как RoomEngine применил операцию к состоянию.
    private fun moderationAppliedMarker(typeCode: Int, payload: ByteArray) {
        val target = when (typeCode) {
            EnvelopeType.MUTE.code ->
                (RoomOpsCodec.decodeMute(payload) as? DomainResult.Success)?.value?.targetAuthorKeyHex
            EnvelopeType.KICK.code ->
                (RoomOpsCodec.decodeKick(payload) as? DomainResult.Success)?.value?.targetAuthorKeyHex
            EnvelopeType.BAN.code ->
                (RoomOpsCodec.decodeBan(payload) as? DomainResult.Success)?.value?.targetAuthorKeyHex
            EnvelopeType.PIN.code ->
                (RoomOpsCodec.decodePin(payload) as? DomainResult.Success)?.value?.authorKeyHex
            else -> null
        } ?: return
        logDebug(TAG, "moderation applied type=0x${typeCode.toString(16)} target=$target")
    }

    // Запуск ядра с конфигом из сетевых настроек (C5 v2).
    // После core_start ядро анонсирует свой ключ в DHT (swarm_announce) и
    // начинает дозвон до bootstrap-пиров — без этого пиры не обнаруживаются.
    fun coreStart(config: CoreConfigRecord): DomainResult<Unit> =
        coreGateway?.let { gw ->
            resolveAuthorKeyOnce()
            refreshInfraPeerKeys(config)
            when (val started = gw.coreStart(config)) {
                is DomainResult.Error -> started
                is DomainResult.Success -> {
                    // B1: своя пара (author key -> X25519) в реестре SF-адресов —
                    // из экспортов core_author_key()/core_x25519_public() ядра.
                    registerOwnSfAddress()
                    // Прерванная на середине отправка (процесс убит между шагами гейта) —
                    // возвращаем в очередь, иначе запись навсегда остаётся в SENDING.
                    val recovered = outboxDrainer.recoverInterrupted(System.currentTimeMillis())
                    if (recovered > 0) {
                        logDebug(TAG, "outbox recovered: $recovered")
                    }
                    // Нетерминальные передачи медиа после смерти процесса — возобновляемы
                    // (чанки в durable storage); терминальные не трогаем (политика Ф5).
                    for (t in mediaTransfers()) {
                        if (!t.status.isTerminalTransfer()) {
                            val outcome = decideTransferOutcome(
                                TransferInterruption.PROCESS_DEATH,
                                t.receivedChunks, t.totalChunks,
                                remainingBytes = 0L, storageFreeBytes = Long.MAX_VALUE
                            )
                            logDebug(TAG, "media transfer ${t.transferId.take(8)}: $outcome")
                        }
                    }
                    // Докачка файлов через ядро после смерти процесса (§Ф5): план
                    // докачки строит общий планировщик домена по durable-счётчику —
                    // клиент не считает «have» префиксом локально; допущение префикса
                    // помечено в плане (assumesPrefix), отказ рассогласования громкий.
                    fileDriver.resumeRecords(
                        mediaTransfers().filter {
                            it.status == spider.chat.domain.MediaStatus.RECEIVING && it.totalChunks > 0
                        },
                        desktopPeerKeyHex ?: ""
                    )
                    // Возобновление SF после смерти процесса/перезагрузки (Ф6): у пиров
                    // на связи запрашиваем свои блобы — прерванный приём придёт повторно.
                    sfCoordinator.resumeAfterProcessDeath(_connectedPeers.value)
                    // Цикл приёма SF-блобов (next_sf_blob): принятый конверт уходит в
                    // обычный приёмный путь через handleSfBlob.
                    startSfBlobPump(coreScope)?.let { loopJobs += it }
                    // Аудио-устройства для звонков (Ф5): перечисляем при старте ядра.
                    callAudio.refresh()
                    // Диагностика Ф6: сколько SF-блобов этот узел держит для офлайн-адресатов.
                    logDebug(TAG, "sf held blobs: " + sfCoordinator.heldLen())
                    // Проверенные адреса манифеста считаем отдельно (F-z93): в логе
                    // видно, что ядро получило их отдельным полем, а не как строки
                    // пользователя.
                    val verifiedNote =
                        if (config.verifiedBootstrapAddrs.isEmpty()) ""
                        else " verified=" + config.verifiedBootstrapAddrs.size
                    logDebug(TAG, "core started: bootstrap=" + config.bootstrapAddrs.joinToString() + " relay=" + config.relayAddrs.joinToString() + " listen=" + config.listenAddrs.joinToString() + verifiedNote)
                    loopJobs += coreScope.launch { announceLoop(gw) }
                    loopJobs += coreScope.launch { peerLookupLoop(gw) }
                    // Цикл дренажа поднимаем через один тик: общий цикл делает первый
                    // проход сразу, и параллельный дренаж успевал пометить записи
                    // SENDING раньше собственного восстановления выше.
                    loopJobs += coreScope.launch {
                        delay(standbyPolicy.profile.outboxRetryMs)
                        startDrainLoopWithCurrentMode()
                    }
                    // Монитор смены режима ожидания (Ф6): при переходе ACTIVE ->
                    // REDUCED_POLL -> IDLE цикл дренажа перезапускается с новым тиком.
                    loopJobs += coreScope.launch {
                        var lastMode = standbyPolicy.mode
                        while (true) {
                            delay(STANDBY_MODE_CHECK_MS)
                            val current = standbyPolicy.mode
                            if (current != lastMode) {
                                lastMode = current
                                logDebug(TAG, "standby mode: $current")
                                startDrainLoopWithCurrentMode()
                            }
                        }
                    }
                    DomainResult.Success(Unit)
                }
            }
        } ?: DomainResult.Error(
            CoreError.Transport.NoRoute("ядро не подключено: UniffiCoreGateway отсутствует")
        )

    // Эффективный авторский ключ из API ядра — один раз, до старта транспорта:
    // keypair ядра берётся из созданной личности, поэтому после core_start ключ
    // уже не сменить. Без идентичности (тесты, среда без .so) остаётся демо-ключ.
    private fun resolveAuthorKeyOnce() {
        if (authorKeyResolved) return
        authorKeyResolved = true
        val key = try {
            identityProvider()
        } catch (e: LinkageError) {
            logDebug(TAG, "identity: нативная библиотека недоступна (${e::class.simpleName})")
            null
        } catch (e: Exception) {
            logDebug(TAG, "identity: ошибка создания личности (${e::class.simpleName}: ${e.message})")
            null
        }
        if (key != null && key.size == Envelope.KEY_SIZE) {
            authorKeyHex = key.toHex()
            logDebug(TAG, "identity: авторский ключ ядра $authorKeyHex")
        } else {
            logDebug(TAG, "identity: личность не создана — автор остаётся демо-ключом $authorKeyHex")
        }
    }

    // Маркер наблюдаемости SF-адресации (B1, закрытие A4-B1-06 по отчёту A7):
    // единый формат одной строки, который e2e-сценарий grep'ит в logcat:
    //   SF_X25519_MARKER event=<register|seal> author=<64 hex> x25519=<64 hex>
    // author — публичный ed25519-ключ (C2), x25519 — публичный X25519-адрес (32 байта).
    // Только публичные ключи: приватных ключей, seed и PIN здесь не бывает никогда.
    private fun sfX25519Marker(event: String, authorHex: String, x25519Hex: String): String =
        "SF_X25519_MARKER event=$event author=$authorHex x25519=$x25519Hex"

    // B1: регистрация своей пары «авторский ключ -> X25519-адрес» в SfAddressBook
    // через SfClientCoordinator. Свой X25519 — из core_x25519_public(), авторский
    // ключ — из core_author_key() (оба — аддитивные экспорты ядра). Без регистрации
    // seal для нашего адреса отклонялся бы громко (CryptoIdentityMismatch).
    private fun registerOwnSfAddress() {
        val gw = coreGateway ?: return
        val author = when (val r = gw.coreAuthorKey()) {
            is DomainResult.Success -> r.value
            is DomainResult.Error -> null
        }
        val x25519 = when (val r = gw.coreX25519Public()) {
            is DomainResult.Success -> r.value
            is DomainResult.Error -> null
        }
        if (author != null && author.size == Envelope.KEY_SIZE &&
            x25519 != null && x25519.size == Envelope.KEY_SIZE
        ) {
            sfCoordinator.registerRecipient(author.toHex(), x25519.toHex())
            // Полный X25519-адрес в маркере — e2e нужен весь адрес для seal (A4-B1-06).
            logDebug(TAG, sfX25519Marker("register", author.toHex(), x25519.toHex()))
        } else {
            logDebug(TAG, "sf: пара не зарегистрирована — нет ключа из ядра (core_author_key/core_x25519_public)")
        }
    }

    // B1: X25519-адрес участника комнаты стал известен (обмен ключами пира) —
    // регистрируем в SfAddressBook; до этого seal для него отклоняется громко,
    // а статус доставки честно показывает «нельзя доставить».
    fun registerRoomMemberAddress(authorKeyHex: String, x25519AddressHex: String) {
        sfCoordinator.registerRecipient(authorKeyHex, x25519AddressHex)
        logDebug(TAG, sfX25519Marker("register", authorKeyHex, x25519AddressHex))
    }

    // Ключи инфра-узлов сети из конфигурации: PeerConnected с таким ключом —
    // соединение с bootstrap/relay, а не диалог двух клиентов.
    private fun refreshInfraPeerKeys(config: CoreConfigRecord) {
        infraPeerKeys.clear()
        (config.bootstrapAddrs + config.relayAddrs).forEach { addr ->
            infraPeerKeyHex(addr)?.let { infraPeerKeys.add(it) }
        }
        if (infraPeerKeys.isNotEmpty()) {
            logDebug(TAG, "infra peers: " + infraPeerKeys.joinToString(", "))
        }
    }

    // Остановка ядра.
    fun coreStop() {
        // Циклы гасим вместе с ядром: перезапуск конфига (F-z89-класс гонки)
        // поднимает их заново, а без отмены скопились бы вторые экземпляры.
        loopJobs.forEach { it.cancel() }
        loopJobs.clear()
        drainLoopJob?.cancel()
        drainLoopJob = null
        // Локальный выход из звонка (§Ф5): причина отказа явная.
        for (s in callSessionStore.sessions()) {
            if (s.state != CallSessionState.ENDED && s.state != CallSessionState.FAILED) {
                callEndContexts[RoomOpsCodec.bytesToHex(s.sessionId)] = CallEndContext.LOCAL_CANCEL
            }
        }
        coreGateway?.coreStop()
    }

    // Периодический анонс ключа в DHT с повторами при ошибке.
    // Если первый анонс не удался (например, bootstrap ещё не соединён),
    // пробуем снова с растущей паузой, а затем — с фиксированным интервалом.
    private fun announceLoop(gw: CoreGateway) {
        coreScope.launch {
            var delayMs = announceDelayMs
            while (true) {
                delay(delayMs)
                when (val announced = gw.swarmAnnounce()) {
                    is DomainResult.Error -> {
                        val reason = announced.error.message.takeIf { it.isNotBlank() }
                            ?: gw.coreLastErrorReason() ?: ""
                        logDebug(TAG, "announce failed: $reason")
                        delayMs =
                            nextAnnounceDelayMs(delayMs, _connectedPeers.value.isNotEmpty())
                    }
                    is DomainResult.Success -> {
                        logDebug(TAG, "announce ok: key advertised to DHT")
                        // Интервал повторного анонса — из профиля режима ожидания,
                        // но не длиннее потолка свежести записи в DHT.
                        delayMs = announceReintervalMs(standbyPolicy.profile.announceReintervalMs)
                    }
                }
            }
        }
    }

    // Транспортный peer_id desktop-клиента для поиска в DHT.
    // По умолчанию детерминированный ключ стенда (DESKTOP_PEER_KEY_HEX);
    // перекрывается из NetworkSettingsStore (EXTRA_DESKTOP_PEER_KEY из intent).
    var desktopPeerKeyHex: String? = DESKTOP_PEER_KEY_HEX

    // Ключ desktop-пира, пришедший ПОСЛЕ старта ядра (инъекция стенда или файл
    // настроек): идемпотентный startWith такой ключ уже не применяет, поэтому
    // контроллер принимает его напрямую, а живой цикл поиска подхватывает сразу.
    fun applyDesktopPeerKey(keyHex: String) {
        if (keyHex.isBlank()) return
        desktopPeerKeyHex = keyHex
        logDebug(TAG, "desktop peer key applied: $keyHex")
    }

    // Авторский ключ клиента. Демо-ключ стенда до подключения идентичности ядра;
    // resolveAuthorKeyOnce заменяет его эффективным ключом личности — с ним ядро
    // подписывает исходящий конверт (F-07 аудита), он же задаёт дедуп и показ
    // «своих» сообщений.
    var authorKeyHex: String = DEMO_AUTHOR_KEY_HEX
    private var authorKeyResolved = false

    // Ключи инфра-узлов (bootstrap/relay) из конфигурации сети.
    private val infraPeerKeys = mutableSetOf<String>()

    // Периодический дренаж outbox: повторно отправляет pending-конверты,
    // пока не появится маршрут к пиру (маршрут может установиться без нового
    // события PeerConnected после первого неудачного channel_send).
    // Задача цикла дренажа outbox: при смене режима ожидания (Ф6) цикл
    // перезапускается с новым тиком профиля — startDrainLoopWithCurrentMode.
    private var drainLoopJob: Job? = null

    private fun outboxRetryLoop(tickMs: Long = standbyPolicy.profile.outboxRetryMs): Job {
        // Общий цикл commonMain (F-36): восстановление прерванных на старте и тики
        // с тем же backoff по attempts, что у desktop — своя копия цикла не нужна.
        // Исключения проходов гасим внутри: общий цикл их не ловит (Fz77), и одно
        // падение навсегда остановило бы доставку pending-конвертов.
        return OutboxRetryLoop(
            recoverInterrupted = { now ->
                try {
                    outboxDrainer.recoverInterrupted(now).let { }
                } catch (e: Exception) {
                    logDebug(TAG, "outbox recover error: " + e.message)
                }
            },
            drainOnce = { now -> guardedDrainOnce(now) },
            tickMs = tickMs
        ).start(coreScope)
    }

    // Перезапуск цикла дренажа с тиком текущего режима ожидания (смена режима
    // удлиняет/укорачивает паузы между проходами без рестарта ядра).
    private fun startDrainLoopWithCurrentMode() {
        drainLoopJob?.cancel()
        drainLoopJob = outboxRetryLoop(standbyPolicy.profile.outboxRetryMs)
    }

    // Проход дренажа с защитой от исключения (Fz77): упавшее отправное исключение не
    // убивает цикл retry, запись остаётся в очереди до следующего тика.
    internal fun guardedDrainOnce(nowMs: Long): DrainReport =
        try {
            resendPendingOutbox(nowMs)
        } catch (e: Exception) {
            logDebug(TAG, "outbox drain error: " + e.message)
            DrainReport()
        }

    // Пере-анонс своего адреса вне цикла announceLoop: вызывается, когда появился
    // новый маршрут (соединение с инфра-узлом => резервация circuit на relay).
    // Запись в DHT обязана включить этот маршрут как адрес первого класса, а не
    // оставлять пиров долать немаршрутизируемый LAN-адрес (гейт Фазы 1: запрет
    // прямого пути => работает relay).
    private suspend fun reannounceNow(gw: CoreGateway, reason: String) {
        when (val announced = gw.swarmAnnounce()) {
            is DomainResult.Error -> {
                val text = announced.error.message.takeIf { it.isNotBlank() }
                    ?: gw.coreLastErrorReason() ?: ""
                logDebug(TAG, "announce failed ($reason): $text")
            }
            is DomainResult.Success ->
                logDebug(TAG, "announce ok ($reason): key advertised to DHT")
        }
    }

    // Пиры комнат кроме себя: состав читаем на каждой итерации поиска —
    // участники появляются после обмена конвертами, а не только на старте.
    private fun peerKeysOfRoomExceptSelf(): List<String> =
        runCatching {
            storage.rooms().flatMap { roomMembers(it.roomIdHex) }
                .filter { !it.equals(authorKeyHex, ignoreCase = true) }
                .distinct()
        }.getOrDefault(emptyList())

    // Периодический поиск пиров в DHT по их ключам: desktop-ключ из инъекции
    // плюс участники комнат. kad находит адреса (включая circuit-адреса через
    // bootstrap-релей) и libp2p сам дозванивается. Поиск НЕ останавливается
    // после первого успеха: пир может перезапуститься и сменить адрес, поэтому
    // цикл работает постоянно (паритет с desktop после фикса D4, 1f195f75).
    private fun peerLookupLoop(gw: CoreGateway) {
        coreScope.launch {
            var missingKeyLogs = 0
            var lastFoundLog = ""
            while (true) {
                // Ключи собираем на каждой итерации: desktop-ключ может прийти
                // позже старта, состав комнат — пополниться после обмена конвертами.
                val keys = (listOfNotNull(desktopPeerKeyHex) + peerKeysOfRoomExceptSelf()).distinct()
                if (keys.isEmpty()) {
                    // Ключей нет — ждём инъекции молча, печатаем редко: иначе лог
                    // заливается повторами быстрого цикла опроса.
                    missingKeyLogs++
                    if (missingKeyLogs % PEER_LOOKUP_MISSING_LOG_EVERY == 1) {
                        logDebug(TAG, "peer lookup: ключи не заданы, ждём инъекции из intent или состава комнат")
                    }
                    delay(PEER_LOOKUP_INTERVAL_MS)
                    continue
                }
                missingKeyLogs = 0
                for (keyHex in keys) {
                    // Маркер «peer lookup desktop: » сохраняем для desktop-ключа —
                    // на него завязаны e2e-скрипты и тест peerLookupFailureLogsCoreErrorReason.
                    val label = if (keyHex.equals(desktopPeerKeyHex, ignoreCase = true)) "desktop" else "room ${keyHex.take(8)}"
                    val key = try {
                        keyHex.fromHex()
                    } catch (_: Exception) {
                        logDebug(TAG, "peer lookup $label: ключ не hex, пропуск")
                        continue
                    }
                    when (val result = gw.peerLookup(key)) {
                        is DomainResult.Success -> {
                            if (result.value.isNotEmpty()) {
                                // Логируем только смену набора найденных адресов,
                                // иначе лог заливается каждые peerLookupMs.
                                val found = label + " -> " + result.value.joinToString(", ")
                                if (found != lastFoundLog) {
                                    logDebug(TAG, "peer lookup $label: нашли адреса: " + result.value.joinToString(", "))
                                    lastFoundLog = found
                                }
                            }
                        }
                        is DomainResult.Error -> {
                            val reason = result.error.message.takeIf { it.isNotBlank() }
                                ?: gw.coreLastErrorReason() ?: ""
                            logDebug(TAG, "peer lookup $label: $reason")
                        }
                    }
                }
                delay(standbyPolicy.profile.peerLookupMs)
            }
        }
    }

    // Анонс узла в роутинг (swarm_announce).
    fun swarmAnnounce(): DomainResult<Unit> =
        coreGateway?.let { gw -> gw.swarmAnnounce() }
            ?: DomainResult.Error(
                CoreError.Transport.NoRoute("ядро не подключено: UniffiCoreGateway отсутствует")
            )

    // Построить конверт по правилу лога автора (C1), append в лог, поставить в outbox
    // и отправить через канал транспорта. Статус доставки по seq обновляется для
    // пузыря диалога: отправлено → доставлено / ошибка.
    private fun submitEnvelope(roomIdHex: String, type: Int, payload: ByteArray): SendStatus {
        val authorKey = authorKeyHex.fromHex()
        val roomId = roomIdHex.fromHex()
        val seq = (storage.lastSeqOf(authorKeyHex) ?: -1L) + 1L

        // prev_hash первой записи автора — нули (C1), далее хеш канонических байт
        // предыдущей записи БЕЗ signature (envelope-wire-spec §4, F-S43 аудита).
        // Общая точка домена lastCanonicalHashOf вместо поиска записи в хранилище:
        // ретеншн (§2) вытесняет доставленные записи, и отправка падала бы о
        // отсутствующую предыдущую — хеш переживает прюнинг.
        val prevHash = if (seq == 0L) {
            EnvelopeChain.firstPrevHash()
        } else {
            storage.lastCanonicalHashOf(authorKeyHex)
                ?: return SendStatus.Failed("prev_hash: предыдущая запись автора не найдена")
        }

        val timestampMs = System.currentTimeMillis()
        val envelope = Envelope(
            version = Envelope.VERSION,
            type = type,
            roomId = roomId,
            authorKey = authorKey,
            seq = seq,
            prevHash = prevHash,
            timestampMs = timestampMs,
            payload = payload,
            signature = ByteArray(Envelope.SIGNATURE_SIZE)
        )

        val rawBytes = Envelope.encode(envelope)

        // Round-trip проверка кодеком: битые байты не должны попасть ни в лог, ни в транспорт.
        // Структурный разбор без подписи: свой исходящий конверт ещё не подписан ядром
        // (подпись ставится на стороне ядра, F-01), проверять здесь нечего.
        when (val parsed = EnvelopeCodec.parseStructural(rawBytes)) {
            is EnvelopeCodec.ParseResult.Invalid -> return SendStatus.Failed(parsed.error.message)
            is EnvelopeCodec.ParseResult.Valid -> Unit
        }

        deliveryStatuses.value = deliveryStatuses.value + (seq to MessageDelivery.Sent)

        val outboxId = when (
            val appended = storage.appendEnvelope(
                StoredEnvelope(
                    authorKeyHex = authorKeyHex,
                    seq = seq,
                    version = envelope.version,
                    typeCode = envelope.type,
                    roomIdHex = roomIdHex,
                    prevHashHex = prevHash.toHex(),
                    timestampMs = timestampMs,
                    payloadBytes = envelope.payload,
                    signatureHex = envelope.signature.toHex(),
                    rawBytes = rawBytes
                )
            )
        ) {
            is EnvelopeAppend.Appended, is EnvelopeAppend.Duplicate ->
                storage.enqueueOutbox(roomIdHex, rawBytes, timestampMs)
            is EnvelopeAppend.Rejected -> return SendStatus.Failed(appended.error.message)
        }
        seqOutboxId[seq] = outboxId

        return deliver(roomIdHex, seq, outboxId, rawBytes)
    }

    // Причина последней ошибки ядра без изменения интерфейса CoreGateway (desktop-зона
    // имеет свои тестовые фальшивые шлюзы, которые править не входит в зону A4).
    private fun deliver(
        roomIdHex: String,
        seq: Long,
        outboxId: Long,
        rawBytes: ByteArray
    ): SendStatus {
        logDebug(TAG, "deliver: room=$roomIdHex seq=$seq outbox=$outboxId bytes=${rawBytes.size}")
        // Отправка идёт напрямую, минуя дренаж, поэтому состояние outbox ведём сами
        // (паритет с desktop): SENDING до вызова ядра — иначе запись остаётся в
        // очереди и дренаж отправляет тот же конверт повторно. ack переведёт её
        // в SENT; отказ возвращает в PENDING.
        storage.updateOutboxState(outboxId, OutboxState.SENDING, clock())
        // Открытие канала и отправка — одна ветка отказа (как на desktop): оба случая
        // означают «маршрута сейчас нет» и решаются общей точкой SfDelivery.
        val result = when (val channelResult = openChannel(roomIdHex)) {
            is DomainResult.Error -> channelResult
            is DomainResult.Success -> transport.sendEnvelope(channelResult.value, rawBytes)
        }
        return when (result) {
            is DomainResult.Error -> handleSendRefusal(roomIdHex, seq, outboxId, result.error)
            is DomainResult.Success -> {
                // Байты ушли в ядро — это «отправлено» (паритет с desktop):
                // «доставлено» выставит только явный ack пира (C5), иначе UI
                // врал бы при недоставленном конверте.
                logDebug(TAG, "deliver: room=$roomIdHex seq=$seq sent ok outbox=$outboxId")
                sfWaitingSeqs -= seq // ушло напрямую, не через SF
                deliveryStatuses.value = deliveryStatuses.value + (seq to MessageDelivery.Sent)
                SendStatus.Queued(outboxId, seq)
            }
        }
    }

    // Отказ прямой отправки (канал не открылся либо транспорт отклонил): конверт уже
    // в outbox, поэтому отказ — не потеря. Линия Ф6 (delivery-status.md §2/§3, паритет
    // с desktop): решение общей точкой SfDelivery — маршрута нет и срок хранения не
    // истёк -> запись остаётся «ждёт» (STORE_FORWARD, конверт уходит SF-блобом
    // онлайн-держателям); срок истёк -> видимый Failed с причиной, никогда молча.
    private fun handleSendRefusal(
        roomIdHex: String,
        seq: Long,
        outboxId: Long,
        error: CoreError
    ): SendStatus {
        requeueOutbox(outboxId)
        val reason = error.message.takeIf { it.isNotBlank() }
            ?: coreGateway?.coreLastErrorReason() ?: ""
            .takeIf { it.isNotBlank() }
            ?: "0x%04x".format(error.code)
        val message = "транспорт: $reason"
        // В логе различаем явно, иначе первая отправка до подключения пира
        // выглядит как дефект доставки.
        val queued =
            if (error.code == CoreError.Transport.NoRoute("").code) {
                " — конверт в outbox, повтор при появлении маршрута"
            } else {
                ""
            }
        logDebug(TAG, "deliver: room=$roomIdHex seq=$seq send error: $message$queued")
        val nowMs = clock()
        val entry = storage.outboxEntry(outboxId)
        val decision = SfDelivery.decide(
            entry ?: return SendStatus.Queued(outboxId, seq),
            routeAvailable = false,
            nowMs = nowMs,
            sfTtlMs = sfTtlMs
        )
        val failureReason = decision.failureReason
        if (failureReason != null) {
            // Срок офлайн-доставки истёк — терминальный видимый отказ (F-z101).
            storage.updateOutboxState(outboxId, OutboxState.FAILED, nowMs)
            if (deliveryStatuses.value[seq] !is MessageDelivery.Delivered) {
                sfWaitingSeqs -= seq
                deliveryStatuses.value = deliveryStatuses.value + (seq to MessageDelivery.Failed(failureReason))
                _messagesRefresh.value = _messagesRefresh.value + 1
            }
            return SendStatus.Failed(failureReason)
        }
        // STORE_FORWARD в пределах срока: конверт дополнительно уходит SF-блобом
        // онлайн-держателям (за каждого адресата — seal/push, как в дренаже).
        val recipients = roomMembers(roomIdHex) - authorKeyHex
        val seal = sfCoordinator.sealEntry(entry, recipients, nowMs)
        if (seal.pushed > 0) {
            sfAwaitingDelivery += outboxId
        }
        if (deliveryStatuses.value[seq] !is MessageDelivery.Delivered) {
            // B1: seal отклонён громко для ВСЕХ адресатов — честно «нельзя
            // доставить», никогда не «ждёт/доставлено». Прямой маршрут позже
            // (ack) переведёт в Delivered — это будет честная доставка.
            val status =
                if (recipients.isNotEmpty() && seal.pushed == 0 &&
                    seal.refusedRecipients.size == recipients.size
                ) {
                    sfWaitingSeqs -= seq
                    MessageDelivery.Failed(
                        "нельзя доставить: " +
                            (seal.refusal?.message ?: "нет X25519-адреса адресата")
                    )
                } else {
                    sfWaitingSeqs += seq // STORE_FORWARD: ждём офлайн-доставки через держателя
                    MessageDelivery.Sent
                }
            deliveryStatuses.value = deliveryStatuses.value + (seq to status)
            _messagesRefresh.value = _messagesRefresh.value + 1
        }
        return SendStatus.Queued(outboxId, seq)
    }

    // Отказ отправки возвращает запись в очередь — если только ack пира не
    // успел перевести её в SENT раньше (гонка ack/ошибки, как на desktop).
    private fun requeueOutbox(outboxId: Long) {
        if (storage.outboxEntry(outboxId)?.state != OutboxState.SENT) {
            storage.updateOutboxState(outboxId, OutboxState.PENDING, System.currentTimeMillis())
        }
    }

    private fun openChannel(roomIdHex: String): DomainResult<ChannelHandle> =
        channels[roomIdHex]?.let { DomainResult.Success(it) }
            ?: when (val opened = transport.openChannel(roomIdHex.fromHex())) {
                is DomainResult.Error -> {
                    logDebug(TAG, "openChannel: room=$roomIdHex error: ${opened.error.message}")
                    opened
                }
                is DomainResult.Success -> {
                    logDebug(TAG, "openChannel: room=$roomIdHex opened")
                    channels[roomIdHex] = opened.value
                    opened
                }
            }

    // Событие состояния сессии звонка: store + standby-пин + уведомление о входящем
    // звонке (RINGING). Вынесено из event-цикла в internal — тесты NotificationPathsTest
    // гоняют триггер напрямую.
    internal fun onCallSessionEvent(record: CoreEventRecord.CallSessionStateChanged) {
        val sessionHex = RoomOpsCodec.bytesToHex(record.sessionIdBytes32)
        // Маппинг события ядра в доменное — чистая функция (тесты паритета с общей
        // моделью покрывают все коды состояний).
        val event = mapCallSessionEvent(record)
        // Модель сессии собирает общий CallSessionStore (F-z55): он помнит участников
        // и времена, а не одно состояние.
        callSessionStore.onEvent(event)
        // Медиа-путь: ACTIVE — поднимаем захват/воспроизведение, терминальные — гасим.
        when (event.state) {
            CallSessionState.ACTIVE -> startCallAudio(sessionHex)
            CallSessionState.ENDED, CallSessionState.FAILED -> stopCallAudio(sessionHex)
            else -> Unit
        }
        // Смена состояния сессии пинит/снимает пин standby-политики.
        callStandbyGuard.onSessionState(sessionHex, event.state)
        _callSessions.value = callSessionStore.sessions()
        // Уведомление только на входящий звонок, не на каждое состояние.
        callNotificationTitle(event.state)?.let { title ->
            uiNotifier(title, "сессия " + sessionHex.take(12))
        }
        logDebug(
            TAG,
            "call state: session=$sessionHex" +
                " state=0x%02x".format(record.stateCode) +
                " participants=" + record.participants.size
        )
    }

    // Outbox-записи, ушедшие в SF-блоб (storeForward): по их ack шлём уведомление
    // «доставлено после офлайн-периода».
    private val sfAwaitingDelivery = mutableSetOf<Long>()

    // Подтверждение доставки из живого ядра: помечает исходящее сообщение доставленным.

    // Явный повтор записей, отбывших в failed по потолку попыток (F-z101):
    // сообщение не теряется молча — после reconnect пира запись снова в очереди.
    internal fun requeueFailedOutbox(nowMs: Long = System.currentTimeMillis()): Int =
        try {
            val requeued = outboxDrainer.requeueFailed(nowMs)
            if (requeued.isNotEmpty()) {
                logDebug(TAG, "outbox failed requeued: " + requeued.size)
            }
            requeued.size
        } catch (e: Exception) {
            logDebug(TAG, "outbox requeue error: " + e.message)
            0
        }

    // Повторно отправляет все pending записи outbox, чьё время попытки наступило.
    // Вызывать после ChannelStateChanged / PeerConnected, когда появились пиры.
    // Записи, ушедшие в транспорт (SENDING), помечаются в UI как доставленные
    // (ожидаем DeliveryAck от ядра).
    fun resendPendingOutbox(nowMs: Long): DrainReport {
        val report = outboxDrainer.drainOnce(nowMs)
        // NoRoute в пределах срока (линия Ф6): запись остаётся «ждёт», а конверт
        // дополнительно уходит SF-блобом онлайн-держателям (за каждого адресата —
        // seal/push; дедуп по outbox id внутри SfClientFlow, повторный дренаж не спамит).
        for (outboxId in report.storeForward) {
            val entry = storage.outboxEntry(outboxId) ?: continue
            val seq = outboxSeqOf(entry.envelopeRaw) ?: continue
            val recipients = roomMembers(entry.roomIdHex) - authorKeyHex
            // B1: seal идёт через SfAddressBook (X25519-адрес адресата); отказ громкий.
            val seal = sfCoordinator.sealEntry(entry, recipients, nowMs)
            // Запись ушла SF-блобом: её ack — повод уведомить о доставке после офлайна.
            if (seal.pushed > 0) {
                sfAwaitingDelivery += outboxId
            }
            if (deliveryStatuses.value[seq] !is MessageDelivery.Delivered) {
                // B1: seal отклонён громко для ВСЕХ адресатов — честно «нельзя
                // доставить», никогда не «ждёт/доставлено». Прямой маршрут позже
                // (ack) переведёт в Delivered — это будет честная доставка.
                val status =
                    if (recipients.isNotEmpty() && seal.pushed == 0 &&
                        seal.refusedRecipients.size == recipients.size
                    ) {
                        sfWaitingSeqs -= seq
                        MessageDelivery.Failed(
                            "нельзя доставить: " + (seal.refusal?.message ?: "нет X25519-адреса адресата")
                        )
                    } else {
                        sfWaitingSeqs += seq // STORE_FORWARD: ждём офлайн-доставки через держателя
                        MessageDelivery.Sent
                    }
                deliveryStatuses.value = deliveryStatuses.value + (seq to status)
                _messagesRefresh.value = _messagesRefresh.value + 1
            }
        }
        for (outboxId in report.awaitingAck) {
            val entry = storage.outboxEntry(outboxId) ?: continue
            val seq = outboxSeqOf(entry.envelopeRaw) ?: continue
            val existing = deliveryStatuses.value[seq]
            if (existing !is MessageDelivery.Delivered) {
                logDebug(TAG, "deliver: room=${entry.roomIdHex} seq=$seq sent ok outbox=$outboxId")
                // Повтор также заканчивается отправкой в ядро: «доставлено» приходит
                // только ack'ом (паритет с desktop).
                deliveryStatuses.value = deliveryStatuses.value + (seq to MessageDelivery.Sent)
                // Статус пузыря сменился — будим список сообщений, иначе открытый
                // диалог показывает «отправлено» до следующего входящего конверта.
                _messagesRefresh.value = _messagesRefresh.value + 1
            }
        }
        // Терминальный failed по потолку попыток — видимый отказ в UI (общий маппинг домена).
        for (outboxId in report.gaveUp) {
            val entry = storage.outboxEntry(outboxId) ?: continue
            val seq = outboxSeqOf(entry.envelopeRaw) ?: continue
            if (deliveryStatuses.value[seq] !is MessageDelivery.Delivered) {
                sfWaitingSeqs -= seq // терминальный отказ — больше не «ждёт»
                logDebug(TAG, "deliver: room=${entry.roomIdHex} seq=$seq failed outbox=$outboxId (повторы исчерпаны)")
                deliveryStatuses.value =
                    deliveryStatuses.value + (seq to entry.state.toMessageDelivery(outboxId, "повторы исчерпаны"))
                _messagesRefresh.value = _messagesRefresh.value + 1
            }
        }
        return report
    }

    internal fun onDeliveryAck(event: CoreEventRecord.DeliveryAckReceived) {
        // Запись outbox уходит из SENDING в SENT (паритет с desktop): без этого
        // доставленная запись навсегда оставалась в SENDING, а следующий старт
        // ядра возвращал её в очередь и отправлял заново.
        val roomIdHex = event.roomIdBytes32.toHex()
        val sentOutboxId =
            outboxDrainer.onDeliveryAck(roomIdHex, event.seqU64, System.currentTimeMillis())
        val outboxId = sentOutboxId ?: seqOutboxId[event.seqU64] ?: return
        // Ack по записи, ушедшей SF-блобом: уведомляем о доставке после офлайн-периода.
        if (sfAwaitingDelivery.remove(outboxId)) {
            uiNotifier(SF_DELIVERED_TITLE, SF_DELIVERED_TEXT)
        }
        // Ack — трафик: сдвигает окно ACTIVE режима ожидания (Ф6).
        standbyPolicy.noteTraffic(System.currentTimeMillis())
        // Ack (в т.ч. после реконнекта через SF) — «доставлено», больше не «ждёт».
        sfWaitingSeqs -= event.seqU64
        deliveryStatuses.value = deliveryStatuses.value + (
            event.seqU64 to MessageDelivery.Delivered(outboxId)
        )
        // Подтверждение ядра — смена статуса пузыря: токен обновления будит
        // подписанный диалог (класс дефектов ffdbcd5/c23e719/c567c5d).
        _messagesRefresh.value = _messagesRefresh.value + 1
        pruneDeliveredLog()
    }

    // Прюнинг доставленных записей лога в клиентском хранилище (F-z91): вызываем на
    // ack и приёме — водяной знак растёт, вытесненные знаки сохраняют дедуп по C1.
    private fun pruneDeliveredLog() {
        try {
            val report = storage.pruneDelivered(retentionPolicy, System.currentTimeMillis())
            if (report.removed > 0) {
                logDebug(TAG, "retention pruned: removed=${report.removed} byAge=${report.removedByAge} byCount=${report.removedByCount}")
            }
        } catch (e: Exception) {
            logDebug(TAG, "retention prune error: " + e.message)
        }
    }

    // Входящий конверт из живого ядра: пишет в лог комнаты и будит перерисовку диалога.
    private fun onEnvelopeReceived(event: CoreEventRecord.EnvelopeReceived) {
        applyReceivedEnvelope(event.envelopeBytes)
    }

    // Принятый SF-блоб (линия Ф6): дедуп/cheap-проверка/открытие — общим потоком
    // SfClientFlow, конверт уходит в обычный приёмный путь. Возвращает true, если
    // блоб открылся и конверт применён.
    internal fun handleSfBlob(senderKeyHex: String, blob: ByteArray, nowMs: Long): Boolean {
        val raw = sfCoordinator.onBlobReceived(senderKeyHex, blob, nowMs) ?: return false
        applyReceivedEnvelope(raw)
        return true
    }

    // Цикл приёма SF-блобов (Ф6): крутится, пока шлюз ядра активен; каждый принятый
    // блоб — через handleSfBlob в приёмный путь. Без шлюза возвращает null.
    internal fun startSfBlobPump(scope: CoroutineScope, pollTimeoutMs: Int = SF_BLOB_POLL_TIMEOUT_MS): Job? {
        if (!sfCoordinator.active) return null
        return scope.launch(Dispatchers.Default) {
            while (true) {
                val item = sfCoordinator.nextBlob(pollTimeoutMs)
                if (item == null) {
                    // Очередь пуста: у настоящего ядра next_sf_blob блокируется по
                    // таймауту, неблокирующий фейк не должен крутить цикл вхолостую.
                    delay(SF_BLOB_POLL_IDLE_MS)
                    continue
                }
                handleSfBlob(item.first, item.second, System.currentTimeMillis())
            }
        }
    }

    // Общий приёмный путь по сырым байтам конверта: разбор (со своим верификатором —
    // полная проверка подписи автора C1, без него — структурный, транспорт уже
    // проверил подпись до эмиссии), запись в лог комнаты, будим перерисовку диалога.
    private fun applyReceivedEnvelope(envelopeBytes: ByteArray) {
        // Токен обновления диалога поднимаем в finally: даже если обработка
        // конверта упадёт, открытый диалог обязан перечитать хранилище.
        try {
        // Входящий конверт — трафик: сдвигает окно ACTIVE режима ожидания (Ф6).
        standbyPolicy.noteTraffic(System.currentTimeMillis())
        // Запечатанное хранилище заперто до unlock(pin) (C6.3): запись в него бросает
        // IllegalStateException и убивала процесс на живом событии ядра. Конверт не
        // теряем и не валим приложение — буферизуем до разблокировки.
        if (storage.locked) {
            bufferLockedEnvelope(envelopeBytes)
            return
        }
        val parsed = if (signatureVerifier != null) {
            EnvelopeCodec.parse(envelopeBytes, signatureVerifier)
        } else {
            EnvelopeCodec.parseStructural(envelopeBytes)
        }
        when (parsed) {
            is EnvelopeCodec.ParseResult.Invalid -> return
            is EnvelopeCodec.ParseResult.Valid -> {
                val env = parsed.envelope
                val roomIdHex = env.roomId.toHex()
                val incomingAuthorHex = env.authorKey.toHex()
                // Аудиокадр звонка (0x09/0x04): в лог не пишем, в UI не пускаем —
                // сразу в джиттер-буфер движка. Своё эхо отбрасываем.
                if (env.type == EnvelopeType.CALL_SIGNAL.code &&
                    uniffi.spider_core.callAudioIsAudio(env.payload)
                ) {
                    if (incomingAuthorHex != authorKeyHex) {
                        callAudioEngine.onIncomingPayload(env.payload)
                    }
                    return
                }
                // Эхо своего конверта: ядро подписывает его ключом личности, и байты
                // отличаются от локальной записи тем же автором и seq — дописывать
                // повторно нельзя, иначе своё сообщение видно дважды (F-07 аудита).
                val ownEcho = incomingAuthorHex == authorKeyHex &&
                    storage.envelope(incomingAuthorHex, env.seq)
                        ?.payloadBytes?.contentEquals(env.payload) == true
                if (ownEcho) {
                    logDebug(TAG, "envelope received: своё эхо room=$roomIdHex seq=${env.seq} — дубль не пишем")
                } else {
                    storage.appendEnvelope(
                        StoredEnvelope(
                            authorKeyHex = incomingAuthorHex,
                            seq = env.seq,
                            version = env.version,
                            typeCode = env.type,
                            roomIdHex = roomIdHex,
                            prevHashHex = env.prevHash.toHex(),
                            timestampMs = env.timestampMs,
                            payloadBytes = env.payload,
                            signatureHex = env.signature.toHex(),
                            rawBytes = envelopeBytes
                        )
                    )
                    // Маркер гейта Ф4: операция модерации применена к состоянию
                    // комнаты (muted/banned считает RoomEngine из этих же записей).
                    if (env.type == EnvelopeType.MUTE.code ||
                        env.type == EnvelopeType.KICK.code ||
                        env.type == EnvelopeType.BAN.code
                    ) {
                        moderationAppliedMarker(env.type, env.payload)
                        // Модерация, применённая к самому нам, — уведомление (аудит
                        // путей уведомлений: не должно молчать).
                        moderationSelfText(env.type, env.payload, authorKeyHex)?.let { text ->
                            uiNotifier("Модерация", text)
                        }
                    }
                }
                // Уведомление о входящем текстовом сообщении от другого автора
                // (Ф3): своё эхо не уведомляет. Вызывается и для конвертов из
                // SF-блобов — тот же приёмный путь.
                if (env.type == EnvelopeType.MESSAGE.code && !ownEcho &&
                    incomingAuthorHex != authorKeyHex
                ) {
                    incomingNotifier(
                        roomIdHex,
                        incomingAuthorHex,
                        String(env.payload, Charsets.UTF_8).take(INCOMING_NOTIFY_TEXT_MAX)
                    )
                }
                // Сигналинг звонка (C3 0x09): кадр декодируем общим кодеком и
                // публикуем для UI — состояние сессии придёт событием ядра.
                // Политика приёма медиа (F-z62): заявленный файл и число активных
                // передач проверяются до приёма; отказ помечается явным статусом.
                if (env.type == EnvelopeType.MEDIA_REF.code) {
                    applyMediaReceivePolicy(env.payload, incomingAuthorHex)
                }
                // Приём конверта поднял водяной знак — прюним доставленный хвост лога.
                pruneDeliveredLog()
                if (env.type == EnvelopeType.CALL_SIGNAL.code) {
                    // Декод через ядро (callSignalDecode); мусор — отказ ядра, кадр
                    // не попадает в UI и не порождает событие сессии.
                    val decoded = try {
                        callGateway?.let { g ->
                            DomainResult.Success(g.decodeSignal(env.payload))
                        } ?: RoomOpsCodec.decodeCallSignal(env.payload)
                    } catch (_: Exception) {
                        null
                    }
                    if (decoded is DomainResult.Success) {
                        val op = decoded.value
                        _callSignals.value = _callSignals.value + op
                        logDebug(
                            TAG,
                            "call signal: kind=0x" + op.kind.code.toString(16) +
                                " session=" + op.sessionIdHex.take(16) + " seq=" + op.seq
                        )
                    }
                }
            }
        }
        } finally {
            _messagesRefresh.value = _messagesRefresh.value + 1
        }
    }

    // Онбординг личности (C2): запись в хранилище; генерация ключей — заглушка
    // до uniffi bindings spider-crypto.
    fun identities(): List<IdentityRecord> = storage.identities()

    // Контакты (C2): доверенные устройства после сопряжения.
    // Шлюз крипто-API сопряжения (C2): экраны blind-pairing и резервной копии личности
    // работают только через него. null означает «ядра нет» — не молчаливый фейк.
    fun pairing(): CorePairingGateway? = pairingGateway

    fun contacts(): List<ContactRecord> = storage.contacts()

    fun saveContact(record: ContactRecord) {
        storage.saveContact(record)
    }

    fun saveIdentity(record: IdentityRecord) {
        storage.saveIdentity(record)
    }

    companion object {
        // Демо-комната и демо-автор по 32 байта; заменятся на реальные id из домена.
        val DEMO_ROOM_ID_HEX = "11".repeat(32)
        // Демо-автор ТОЛЬКО для среды без нативной библиотеки (хостовые тесты):
        // на проводе автор — ключ личности ядра (F-07), см. resolveAuthorKeyOnce.
        val DEMO_AUTHOR_KEY_HEX = "22".repeat(32)
        // Интервал перед первым анонсом ключа в DHT: нужно время на установку
        // соединения с bootstrap и kad bootstrap (см. discoverability-тест: 750 мс).
        const val ANNOUNCE_DELAY_MS: Long = 2000
        // Максимальная задержка между повторами анонса при ошибке.
        const val ANNOUNCE_MAX_DELAY_MS: Long = 30000
        // Тот же потолок, пока соединённых пиров нет: сеть ещё поднимается, и
        // попытки должны ловить окно появления связи, а не расходиться с ним.
        const val ANNOUNCE_NO_PEER_MAX_MS: Long = 5000
        // Интервал повторного анонса после успешного первого анонса.
        const val ANNOUNCE_REINTERVAL_MS: Long = 15000
        // Потолок планового пере-анонса независимо от режима ожидания: запись DHT
        // обязана обновляться быстро, иначе пир зафиксировал адрес, снятый до
        // появления circuit-резервации на relay (диагноз A7 B1 — inbound к
        // офлайн-вернувшемуся адресату не доходит).
        const val ANNOUNCE_MAX_REINTERVAL_MS: Long = 30000
        // Пауза после соединения с инфра-узлом до пере-анонса: резервация circuit
        // появляется сразу за ConnectionEstablished, эта паута её дожидается.
        const val INFRA_CONNECTED_ANNOUNCE_DELAY_MS: Long = 3000
        // Как часто писать в лог «ключ desktop не задан» при ожидании инъекции:
        // цикл опроса идёт часто, повторы заливают лог (диагноз A7 B1).
        const val PEER_LOOKUP_MISSING_LOG_EVERY: Int = 20
        // Задержка перед повторной отправкой pending-конвертов после подключения пира.
        const val PEER_CONNECT_RESEND_DELAY_MS: Long = 3000
        // Интервал периодического дренажа outbox: pending-конверты повторяются,
        // пока не появится маршрут к пиру.
        const val OUTBOX_RETRY_INTERVAL_MS: Long = 3000
        // Транспортный peer_id desktop-клиента (детерминированная личность стенда A5,
        // стабильна между запусками: «identity key: cc51f22a...» в stdout desktop).
        // Перекрывается настройкой desktop_peer_key из NetworkSettings / intent-extra
        // EXTRA_DESKTOP_PEER_KEY (MainActivity.applyDesktopPeerKeyExtra).
        const val DESKTOP_PEER_KEY_HEX = "cc51f22a5a4d47eb07be45cbaa5310dedae3e87a6e3732fde4f508170a518d91"
        // Интервал между повторами поиска desktop-пира в DHT.
        const val PEER_LOOKUP_INTERVAL_MS: Long = 3000
        // Состояние канала ядра «DM-сессия установлена» (рукопожатие Noise завершено).
        const val DM_ESTABLISHED_STATE = "dm-established"
        // Метки состояний канала операций связки устройств (C2/F-z53): ядро принимает
        // грант привязки и запечатанный ответ на общем пути приёма.
        const val DEVICE_LINK_GRANT_STATE = "device-link-grant"
        const val DEVICE_LINK_REPLY_STATE = "device-link-reply"
        // Потолок списка операций связки в памяти клиента: события редкие, рост
        // бесконечным не нужен — хватает последних.
        const val DEVICE_LINK_NOTICES_CAP = 50
        // Потолок списка отказов приёма в памяти клиента (C7).
        const val ENVELOPE_REJECTION_NOTICES_CAP = 50
        // Пауза опроса событий при пустой выдаче: настоящее ядро ждёт в next(),
        // фейк отвечает мгновенно — пауза отдаёт поток диспетчера другим корутинам.
        const val EVENT_POLL_IDLE_MS: Long = 50
        // Таймаут ожидания события в next(): слот ядра заблокирован на всё ожидание
        // (api.rs events()), поэтому рост таймаута удлинял бы stalls остальных
        // вызовов ядра — холостой backoff делаем паузой между опросами (F-z66).
        const val EVENT_POLL_TIMEOUT_MS: Long = 100
        // Таймаут опроса очереди SF-блобов ядра (next_sf_blob, линия Ф6): pump крутится
        // в фоновой корутине, а не на UI-потоке.
        const val SF_BLOB_POLL_TIMEOUT_MS: Int = 1_000
        // Пауза при пустой выдаче: настоящий next_sf_blob ждёт сам, фейк отвечает
        // мгновенно — без паузы pump занял бы поток диспетчера намертво.
        const val SF_BLOB_POLL_IDLE_MS: Long = 50
        // Потолок буфера конвертов, пришедших на запертое хранилище (§C6.3):
        // переполнение — явная потеря в лог, а не молчаливый рост памяти.
        const val LOCKED_ENVELOPE_BUFFER_CAP: Int = 256
        // Потолок холостой паузы между опросами настоящего ядра.
        const val EVENT_POLL_BACKOFF_MAX_MS: Long = 800
        // Пауза между проверками смены режима ожидания (монитор в coreStart).
        const val STANDBY_MODE_CHECK_MS: Long = 1_000
        // Потолок текста уведомления о входящем сообщении.
        const val INCOMING_NOTIFY_TEXT_MAX = 200
    }
}

// Маппинг события состояния сессии ядра (C5-форма) в доменное CoreEvent — чистая
// функция: паритет Android с общей моделью CallSessionStore проверяется тестами.
// Неизвестный код состояния -> FAILED (единый фолбэк клиента, не выдумка состояния).
internal fun mapCallSessionEvent(
    record: CoreEventRecord.CallSessionStateChanged
): CoreEvent.CallSessionStateChanged = CoreEvent.CallSessionStateChanged(
    sessionId = RoomOpsCodec.bytesToHex(record.sessionIdBytes32),
    state = callSessionStateOrFailed(record.stateCode),
    participants = record.participants,
    updatedAtMs = record.updatedAtMs
)

// Метка состояния канала ядра -> вид операции связки устройств (C2/F-z53).
internal fun deviceLinkKindOf(stateString: String): DeviceLinkKind? = when (stateString) {
    RoomController.DEVICE_LINK_GRANT_STATE -> DeviceLinkKind.GRANT
    RoomController.DEVICE_LINK_REPLY_STATE -> DeviceLinkKind.REPLY
    else -> null
}

// Пауза после холостого опроса НАСТОЯЩЕГО ядра (F-z66 аудита): удваивается на
// каждом подряд холостом таймауте до потолка, сбрасывается любым событием.
// Фейковый шлюз отвечает мгновенно и этой ветки не касается.
internal fun idleBackoffMs(idleStreak: Int): Long {
    var value = RoomController.EVENT_POLL_IDLE_MS
    repeat(minOf(idleStreak, 5)) { value *= 2 }
    return minOf(value, RoomController.EVENT_POLL_BACKOFF_MAX_MS)
}

// Интервал планового пере-анонса с потолком свежести записи DHT: режим
// ожидания может растянуть паузу до минуты, но адрес в DHT не должен стареть
// дольше потолка — иначе пир читает мёртвый или немаршрутизируемый адрес.
internal fun announceReintervalMs(profileMs: Long): Long =
    minOf(profileMs, RoomController.ANNOUNCE_MAX_REINTERVAL_MS)

// Пауза до следующей попытки анонса. Пока соединённых пиров нет, сеть ещё
// поднимается: потолок backoff ниже базового, иначе редкие попытки проскакивают
// мимо окна появления связи (замер A8 11:28 — циклический отказ DHT-кворума при
// живом эмуляторе и живом bootstrap). С пирами на связи потолок прежний.
internal fun nextAnnounceDelayMs(
    currentDelayMs: Long,
    peersConnected: Boolean,
    baseMs: Long = RoomController.ANNOUNCE_DELAY_MS,
    maxMs: Long = RoomController.ANNOUNCE_MAX_DELAY_MS,
    noPeerMaxMs: Long = RoomController.ANNOUNCE_NO_PEER_MAX_MS
): Long {
    val cap = if (peersConnected) maxMs else noPeerMaxMs
    return (currentDelayMs.coerceAtLeast(baseMs) * 2).coerceAtMost(cap)
}

// Имя комнаты из metaJson.
private fun roomName(metaJson: String?): String? {
    if (metaJson.isNullOrBlank()) return null
    return runCatching {
        JSONObject(metaJson).optString("name").takeIf { it.isNotBlank() }
    }.getOrNull()
}

// hex байт — общая точка кодекка, а не своя копия формата (F-32/F-36 класс).
private fun ByteArray.toHex(): String = RoomOpsCodec.bytesToHex(this)

// Ключ инфра-узла из multiaddr /ip4/host/tcp/port/p2p/<PeerId>: общая точка
// домена (InfraNodeKey.peerKeyHexFromAddr) вместо третьей копии base58 и
// multihash-префикса в зоне (F-36/F-z100).
private fun infraPeerKeyHex(addr: String): String? =
    InfraNodeKey.peerKeyHexFromAddr(addr)

private fun String.fromHex(): ByteArray =
    chunked(2).map { it.toInt(16).toByte() }.toByteArray()

// Причина отказа отправки из-за модерации комнаты (C3 v2.1) либо null — писать можно.
// Бан до истечения срока (untilMs = null — бессрочно) и неистёкший мут блокируют
// автора; истёкшие ограничения отправку не трогают.
fun moderationBlockReason(state: RoomState, authorKeyHex: String, nowMs: Long): String? {
    val ban = state.banned[authorKeyHex]
    if (ban != null) {
        val until = ban.untilMs
        if (until == null || until > nowMs) {
            val reason = ban.reason?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
            return "вы забанены в этой комнате$reason"
        }
    }
    val mute = state.muted[authorKeyHex]
    if (mute != null) {
        val untilMs = mute.mutedAtMs + mute.durationMs
        if (untilMs > nowMs) {
            val leftSec = (untilMs - nowMs + 999) / 1000
            return "вы молчите ещё $leftSec с"
        }
    }
    return null
}

// Кадр сигналинга с автором (для UI звонка): своя отправка и приём одним разбором.
data class CallSignalRecord(val authorKeyHex: String, val op: CallSignalOp)

private const val CALL_MEDIA_DESCRIPTION = "spider-chat/pcm-s16le/16000/1 ptime=20"
