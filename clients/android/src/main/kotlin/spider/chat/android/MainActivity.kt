package spider.chat.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import spider.chat.android.data.CoreIdentity
import spider.chat.android.data.IdentityBootstrap
import spider.chat.android.data.PinController
import spider.chat.android.data.SeedVault
import spider.chat.android.data.SpiderCoreRuntime
import spider.chat.android.data.StorageFactory
import spider.chat.android.notify.Notifications
import spider.chat.android.service.SwarmKeepAliveService
import spider.chat.android.ui.CallScreen
import spider.chat.android.ui.CoreStatusView
import spider.chat.android.ui.coreStatusFailed
import spider.chat.android.ui.coreStatusIdle
import spider.chat.android.ui.coreStatusRunning
import spider.chat.android.ui.MediaTransfersPanel
import spider.chat.android.ui.MembersScreen
import spider.chat.android.ui.ModerationScreen
import spider.chat.android.ui.NativeFilePicker
import spider.chat.android.ui.PickedFile as NativePickedFile
import spider.chat.android.ui.attachmentOutcomeLabel
import spider.chat.android.ui.NetworkSettingsStore
import spider.chat.android.ui.OnboardingScreen
import spider.chat.android.ui.PairingScreen
import spider.chat.android.ui.PinMode
import spider.chat.android.ui.PinScreen
import spider.chat.android.ui.RoomController
import spider.chat.android.ui.RoomDialogScreen
import spider.chat.android.ui.UiSpec
import spider.chat.android.ui.RoomListScreen
import spider.chat.android.ui.RealFileTransferScreen
import spider.chat.android.ui.RoomReadState
import spider.chat.android.ui.rememberConnectionSnapshot
import spider.chat.android.ui.SettingsScreen
import spider.chat.android.ui.IdentityBackupScreen
import spider.chat.android.ui.StatusText
import spider.chat.domain.SendStatus
import spider.chat.android.ui.systemEventsOf
import spider.chat.ui.FileTransfer
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.SpiderTheme
import spider.chat.ui.components.SpiderButton
import spider.chat.ui.components.SpiderButtonVariant
import spider.chat.ui.components.SpiderStatusChip
import spider.chat.ui.components.StatusTone
import spider.chat.ui.PickedFile
import spider.chat.ui.TransferState
import spider.chat.domain.Envelope
import spider.chat.domain.DomainResult
import spider.chat.domain.RoomEngine
import spider.chat.domain.RoomState
import spider.chat.domain.CoreConfigRecord
import spider.chat.domain.isTerminalTransfer
import spider.chat.domain.MediaTransferLimits
import spider.chat.domain.ModerationAction
import spider.chat.domain.EnvelopeType
import spider.chat.domain.JoinOp
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.RealTransportRepository
import spider.chat.domain.UniffiCoreGateway
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull


// Текст, полученный из другого приложения через ACTION_SEND.
data class SharedPayload(val subject: String?, val text: String)

// Intent-extra, через который harness задаёт bootstrap-адрес извне (аналог поля настроек сети).
const val EXTRA_BOOTSTRAP_ADDR = "spider.chat.android.extra.BOOTSTRAP_ADDR"
// Intent-extra, через который harness задаёт комнату для автооткрытия диалога.
const val EXTRA_OPEN_ROOM_ID = "spider.chat.android.extra.OPEN_ROOM_ID"
// Intent-extra, через который harness задаёт текст для автоотправки после открытия диалога.
const val EXTRA_AUTO_SEND_TEXT = "spider.chat.android.extra.AUTO_SEND_TEXT"
// Intent-extra, через который harness задаёт транспортный peer_id desktop-клиента для поиска в DHT.
const val EXTRA_DESKTOP_PEER_KEY = "spider.chat.android.extra.DESKTOP_PEER_KEY"
// Intent-extra со списком relay-адресов стенда (контракт stand.env: RELAY1_ADDR,
// RELAY2_ADDR). Без relay клиент не резервирует circuit и публикует в DHT только
// LAN-адрес устройства, недоступный снаружи (диагноз A7 B1: inbound к
// офлайн-вернувшемуся адресату не доходит).
const val EXTRA_RELAY_ADDRS = "spider.chat.android.extra.RELAY_ADDRS"

// Разбор списка relay-адресов из intent-extra: am start не переносит переводы
// строк, поэтому разделителем годятся запятая, точка с запятой и пробелы.
// Чистая функция — проверяется хостовым тестом без устройства.
internal fun relayAddrsFromExtra(raw: String?): List<String> =
    raw?.split(',', ';', ' ', '\n', '\t')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()
// Intent-extra сценария Ф4 (tests/e2e/room-moderation): комната для входа.
const val EXTRA_ROOM_ID_HEX = "spider.chat.android.extra.ROOM_ID_HEX"
// Intent-extra сценария Ф4: операция модерации mute|kick|ban.
const val EXTRA_MODERATION_ACTION = "spider.chat.android.extra.MODERATION_ACTION"

// Решение о применении стендового intent-extra (F-15): в release чужой intent не
// должен уводить swarm на свой bootstrap, подменять ключ пира или слать текст от
// имени пользователя. Чистая функция — проверяется хостовым тестом.
internal fun standExtraAllowed(debugBuild: Boolean, extraPresent: Boolean): Boolean =
    debugBuild && extraPresent

// Сценарий Ф4 включается только в debug и при наличии ОБЕИХ extras (F-15): комната
// и действие приходят вместе из стенда tests/e2e/room-moderation.
internal fun standModerationScenarioActive(
    debugBuild: Boolean,
    roomExtraPresent: Boolean,
    actionExtraPresent: Boolean
): Boolean = debugBuild && roomExtraPresent && actionExtraPresent

// Операция модерации из имени действия сценария Ф4: mute|kick|ban.
internal fun moderationActionOf(action: String): ModerationAction = when (action.lowercase()) {
    "kick" -> ModerationAction.Kick(null)
    "ban" -> ModerationAction.Ban(null, null)
    else -> ModerationAction.Mute(E2E_MUTE_DURATION_MS)
}

// Длительность мута в сценарии Ф4 (мс): как на desktop, чтобы поведение клиентов совпадало.
internal const val E2E_MUTE_DURATION_MS = 600_000L

// Ожидание DM-сессии в сценарии Ф4 (мс): сессия поднимается ~20-25 c от старта.
internal const val E2E_DM_WAIT_MS = 60_000L

// Ожидание состава комнаты в сценарии Ф4: участники появляются по JOIN-конвертам.
internal const val E2E_MEMBER_WAIT_STEPS = 120
internal const val E2E_MEMBER_POLL_MS = 500L

// Повторы открытия канала в сценарии Ф4: ядро стартует асинхронно, и первый
// channel_open может прийти до его готовности — одноразовый отказ съедал весь
// сценарий (замер A7: маркеров join нет вообще при живом приложении).
// Окно повтора ~15 c укладывается в таймаут сценария (180 c) вместе с ожиданиями.
internal const val E2E_JOIN_ATTEMPTS = 30
internal const val E2E_JOIN_RETRY_MS = 500L

// Комната сценария Ф4 обязана быть 32 байта (C1, Envelope.ROOM_ID_SIZE): харнесс
// может прислать строку не той длины, и вход невозможен в принципе — отказываем
// сразу с явной причиной вместо повторов одного и того же отказа (замер сценария:
// дефолт run.sh — 16 байт, клиент честно бракует «room_id must be 32 bytes»).
internal fun e2eRoomHexValid(roomIdHex: String): Boolean =
    roomIdHex.length == Envelope.ROOM_ID_SIZE * 2 &&
        roomIdHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

// Нужен ли перезапуск стека под новый конфиг: адреса стенда пришли позже старта
// ядра (boot-receiver/FGS поднимают его на настройках по умолчания). Чистая
// функция — проверяется хостовым тестом без устройства.
internal fun infraConfigChanged(startedAddrs: List<String>, currentAddrs: List<String>): Boolean =
    startedAddrs != currentAddrs

// Сценарий Ф4 «открыть комнату» с повторами. Suspend-функция файла — её гоняет
// хостовый тест через runBlocking без устройства; отказ после всех попыток
// вызывает onGiveUp (маркер в лог) и возвращает false.
internal suspend fun joinRoomWithRetry(
    roomIdHex: String,
    attempts: Int = E2E_JOIN_ATTEMPTS,
    retryDelayMs: Long = E2E_JOIN_RETRY_MS,
    join: (String) -> Boolean,
    onGiveUp: () -> Unit = {}
): Boolean {
    var attempt = 0
    while (true) {
        if (join(roomIdHex)) return true
        attempt += 1
        if (attempt >= attempts) {
            onGiveUp()
            return false
        }
        delay(retryDelayMs)
    }
}

// Считать ли уровень trim сообщением о нехватке памяти (гейт Ф6): от RUNNING_LOW и
// тяжелее — да, но НЕ сам факт ухода UI в фон (TRIM_MEMORY_UI_HIDDEN): это переход
// приложения в фон, а не нехватка памяти; фоновые уровни давлением являются.
// Константы объявлены устаревшими в новых SDK, но остаются документированными
// сигналами нехватки для фонового процесса.
@Suppress("DEPRECATION")
internal fun trimLevelIndicatesPressure(level: Int): Boolean =
    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
        level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN

// Секция главного меню: заголовок ролью title и кнопки одной ширины.
// Секции разбивают меню по смыслу — плоский список из десяти кнопок не читался.
@Composable
private fun MenuSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = UiSpec.SectionSpacing),
        verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
    ) {
        Text(
            text = title,
            style = LocalSpiderTypography.current.title,
            color = LocalSpiderColors.current.onSurfaceVariant
        )
        content()
    }
}

// Экран-заглушка скелета: сборка/запуск приложения, управление фоновым сервисом
// и приём share-интентов (подготовка к отправке в комнату).
class MainActivity : ComponentActivity() {

    private val sharedPayload = mutableStateOf<SharedPayload?>(null)
    private val pairingOpen = mutableStateOf(false)
    private val roomsOpen = mutableStateOf(false)
    // Демо-комната для гейта Phase 3: детерминированный room_id, с которым открывается диалог.
    private val dialogRoom = mutableStateOf<String?>(RoomController.DEMO_ROOM_ID_HEX)
    // Текст для автоотправки после открытия диалога (используется гейтом Phase 3 вместо adb input).
    private val autoSendText = mutableStateOf<String?>(null)
    // Сценарий Ф4 «комната + операция модерации» (tests/e2e/room-moderation):
    // комната и действие из intent-extra; цели берём из состава комнаты.
    private val e2eModerationRoom = mutableStateOf<String?>(null)
    private val e2eModerationAction = mutableStateOf("mute")
    private val membersRoom = mutableStateOf<String?>(null)
    private val moderationTarget = mutableStateOf<String?>(null)
    private val onboardingOpen = mutableStateOf(false)
    private val settingsOpen = mutableStateOf(false)
    private val fileTransferOpen = mutableStateOf(false)
    // Экран настоящих передач медиа (записи media_transfers из событий ядра).
    private val mediaTransfersOpen = mutableStateOf(false)
    // Экран звонков: сигналинг C3 0x09 и состояния сессий из событий ядра.
    private val callOpen = mutableStateOf(false)
    // Экран резервной копии личности (C2/F14): seed-фраза и отпечаток из ядра.
    private val identityBackupOpen = mutableStateOf(false)

    // Давление на память (гейт Ф6 «выживание под давлением ОС»): система сообщает о
    // нехватке — клиент ужесточает пределы приёма медиа вместо роста буфера.
    // TRIM_MEMORY_RUNNING_LOW объявлена устаревшей в новых SDK, но остаётся
    // документированным сигналом нехватки для фонового процесса.
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val pressure = trimLevelIndicatesPressure(level)
        if (MediaTransferLimits.memoryPressure != pressure) {
            // Флаг общего контракта домена (Fz73/Fz74): волатилен, поэтому виден
            // корутинам приёмного пути на других диспетчерах.
            MediaTransferLimits.memoryPressure = pressure
            android.util.Log.d("spider-chat", "memory pressure=$pressure level=$level")
        }
    }

    private val networkSettingsStore by lazy { NetworkSettingsStore(this) }

    // Живое ядро через uniffi-биндинги (загрузка libspider_core.so в конструкторе шлюза).
    private val coreGateway by lazy { SpiderCoreRuntime.stackFor(this).gateway }

    // Реальный транспорт поверх ядра (C5 v2).
    private val transport by lazy { SpiderCoreRuntime.stackFor(this).transport }


    // Оптимистичное состояние комнаты для UI: RoomEngine материализует состояние
    // из записей хранилища (commonMain); локально обновляется после успешной
    // отправки конверта модерации.
    private val roomStates = mutableStateOf<Map<String, RoomState>>(emptyMap())

    // Токен, на котором посчитан кэш состояний комнат. Входящий конверт инкрементит
    // messagesRefreshToken, поэтому кэш пересчитывается из записей хранилища — иначе
    // состав участников, роли и системные события застывали до повторного входа.
    // Оптимистичная правка модерации пишется в кэш на том же токене и сохраняется.
    private var roomStatesToken = 0L

    private fun stateFor(id: String, refreshToken: Long): RoomState {
        val cached = roomStates.value[id]
        if (cached != null && roomStatesToken == refreshToken) return cached
        val state = RoomEngine(id).compute(storageRepository.envelopesOfRoom(id))
        val updated = roomStates.value.toMutableMap()
        updated[id] = state
        roomStates.value = updated
        roomStatesToken = refreshToken
        return state
    }

    // Локальное хранилище из shared/domain (commonMain): живёт в стеке ядра процесса
    // (F-17) — один экземпляр на Activity и foreground-сервис, иначе фоновый старт
    // завёл бы второе хранилище и вторую личность.
    private val storageRepository by lazy { SpiderCoreRuntime.stackFor(this).storage }

    // PIN-гейт запечатанного хранилища (C6.3 option C): хранилище стартует запертым,
    // весь основной UI — только после unlock(pin); создание PIN — на первом запуске.
    private val pinController by lazy {
        PinController(
            SpiderCoreRuntime.stackFor(this).storage,
            coreGateway,
            StorageFactory.sealedPath(this)
        )
    }
    // Экран смены PIN из основного меню.
    private val pinChangeOpen = mutableStateOf(false)

    // Контроллер UI: хранилище плюс транспорт (C5); экраны работают только через него.
    // identityProvider спрашивает у ядра эффективный авторский ключ (F-07 аудита):
    // ядро перезаписывает авторский ключ исходящего конверта ключом личности.
    private val roomController by lazy { SpiderCoreRuntime.stackFor(this).controller }

    // Адреса, с которыми конфиг ядра применён на старте активности: сравнение с
    // текущими настройками решает, нужен ли догон после разблокировки PIN.
    private var startupBootstrapAddrs: List<String> = emptyList()

    // Статус ядра (отображается на домашнем экране): типизированное состояние,
    // отказ рисуется ошибко-тоном, а не обычной строкой (F10 аудита клиентов).
    private val coreStatus = mutableStateOf<CoreStatusView>(coreStatusIdle())

    private val roomReadState by lazy { RoomReadState(this) }

    // Нативный пикер вложения: результат — имя, размер и кэш-копия содержимого;
    // карточка живёт в диалоге, реальная отправка байтов — на экране передачи.
    private val filePicker by lazy { NativeFilePicker(this) { picked ->
        pickedFile = picked
        attachment = PickedFile(picked.name, picked.sizeBytes)
        // Хеш содержимого идёт в media_ref final_hash: получатель сверяет им файл.
        attachmentHash = picked.sha256Hex
        // media_id вложения — по нему ищем запись передачи для реального прогресса.
        attachmentMediaId = roomController.attachmentMediaId(
            dialogRoom.value ?: RoomController.DEMO_ROOM_ID_HEX,
            picked.name,
            picked.sizeBytes
        )
        transfer = FileTransfer(0, picked.name, picked.sizeBytes, 0L, TransferState.IN_PROGRESS)
    } }

    // Состояние вложения в открытом диалоге (сессия экрана).
    private var attachment by mutableStateOf<PickedFile?>(null)
    private var attachmentHash by mutableStateOf<String?>(null)
    private var attachmentMediaId by mutableStateOf<String?>(null)
    private var transfer by mutableStateOf<FileTransfer?>(null)
    private var attachmentStatus by mutableStateOf("")

    // Выбранный файл с кэш-копией содержимого (§Ф5): из неё читаются байты для
    // реальной отправки чанками, а не только имя и размер.
    private var pickedFile by mutableStateOf<NativePickedFile?>(null)

    // Исход последней отправки файла текстом с причиной (§Ф5).
    private var fileTransferStatus by mutableStateOf("")

    // Область отправки файла: чтение байтов из кэша идёт вне главного потока.
    private val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val notificationsPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val recordAudioPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val batteryOptimizationLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshSurvivalStatuses()
        }

    // Статусы выживания: исключение из оптимизации батареи и режимы ожидания.
    private val batteryStatus = mutableStateOf("")
    private val standbyStatus = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        // Окно во всю ширину под системными панелями: сами панели прозрачные,
        // контент их не перекрывает — отступы даёт safeDrawingPadding в setContent.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Путь к нативному ядру, упакованному в APK через jniLibs: система извлекает
        // libspider_core.so в нативную директорию приложения. Фиксируем путь в
        // системном свойстве, которое читают uniffi-биндинги (UniffiCoreGateway.init:
        // SPIDER_CORE_ENV > spider.core.lib > дефолтный target/debug — на устройстве
        // недоступен, иначе UnsatisfiedLinkError при старте).
        // uniffi-биндинги ищут libspider_core.so через JNA по имени из системного свойства spider.core.lib (default — "spider_core"). jniLibs/x86_64 кладёт .so в APK, система извлекает его в нативную директорию приложения, и JNA найдёт его там по bare-имени. Полный путь с разделителем сломает JNA ("Directory separator should not appear in library name"). Каноническая точка — SpiderChatApplication; здесь дубль на случай запуска компонента без неё.
        NativeCoreLib.ensureLibraryName()

        requestNotificationsPermissionIfNeeded()
        refreshSurvivalStatuses()
        handleShare(intent)
        applyBootstrapExtra(intent)
        applyRelayAddrsExtra(intent)
        applyDesktopPeerKeyExtra(intent)
        openDialogRoom(intent)
        applyAutoSendExtra(intent)
        applyModerationExtra(intent)
        // Применение конфига ядра — в onCreate, вне композиции и до любого раннего
        // выхода по гейту экрана (диагноз A7: ранний выход по PIN-гейту гасил
        // переприменение конфига, и ядро оставалось на дефолтном эмуляторном адресе).
        applyCoreConfig()
        setContent {
            // Единая тема продукта из shared: светлая/тёмная схема + токены.
            SpiderTheme(darkTheme = isSystemInDarkTheme()) {
            // Android 15 рисует окно под системными панелями: без safe-drawing кнопки
            // («Участники», «Назад») уезжают под статус-бар и навигацию и не нажимаются.
            Box(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
            // Запечатанное хранилище заперто до ввода PIN (C6.3): сначала PIN-экран
            // (создание на первом запуске / разблокировка / wipe после 5 неверных PIN),
            // основной UI — только после успешного unlock.
            var pinGateOpen by remember {
                mutableStateOf(pinController.state != PinController.PinState.Unlocked)
            }
            var pinMode by remember {
                mutableStateOf(
                    if (pinController.state == PinController.PinState.NeedsCreation) {
                        PinMode.CREATE
                    } else {
                        PinMode.UNLOCK
                    }
                )
            }
            // Отказ старта ядра из фона (FGS, watchdog, boot-receiver) доходит до
            // домашнего экрана состоянием приложения, а не только logcat (F15).
            // Наблюдатель стоит ДО ранних выходов по гейтам экрана: иначе на
            // запертом хранилище статус ядра не обновляется вовсе.
            LaunchedEffect(Unit) {
                SpiderCoreRuntime.coreFailure.collect { reason ->
                    if (reason != null) coreStatus.value = coreStatusFailed(reason)
                }
            }
            if (pinGateOpen) {
                PinScreen(
                    controller = pinController,
                    mode = pinMode,
                    onUnlocked = {
                        SpiderCoreRuntime.seedDemoRoomsIfUnlocked()
                        // Конверты, пришедшие на запертое хранилище (§C6.3):
                        // применяем только теперь, когда писать уже некуда не надо.
                        roomController.onStorageUnlocked()
                        applyCoreConfigAfterUnlockIfDrifted()
                        pinGateOpen = false
                    },
                    onWiped = { pinMode = PinMode.CREATE }
                )
                return@SpiderTheme
            }
            // Гейт первой личности (F2): без сохранённой seed-фразы и без явного
            // разрешения эфемерной личности основной UI не открывается — сначала
            // онбординг, иначе каждый старт молча создавал новую личность.
            var identityGateOpen by remember {
                mutableStateOf(
                    !IdentityBootstrap.identityConfigured(SeedVault(this@MainActivity).load())
                )
            }
            if (identityGateOpen) {
                OnboardingScreen(
                    controller = roomController,
                    onBack = {
                        identityGateOpen =
                            !IdentityBootstrap.identityConfigured(SeedVault(this@MainActivity).load())
                    },
                    pairingGatewayProvider = { roomController.pairing() }
                )
                return@SpiderTheme
            }
            val pinChange by pinChangeOpen
            if (pinChange) {
                PinScreen(
                    controller = pinController,
                    mode = PinMode.CHANGE,
                    onUnlocked = { pinChangeOpen.value = false },
                    onBack = { pinChangeOpen.value = false }
                )
                return@SpiderTheme
            }
            // Снимок соединения из состояния контроллера: события ядра читает только
            // RoomController, второй сборщик украл бы часть событий общей очереди.
            val connection = rememberConnectionSnapshot(roomController)
            var running by remember { mutableStateOf(false) }

            // Сценарий Ф4 «комната + операция модерации» двумя настоящими клиентами:
            // вход по room_id из extra, объявление себя JOIN-конвертом, ожидание
            // DM-сессии и состава комнаты, операция каждому другому участнику.
            val e2eRoom by e2eModerationRoom
            val e2eAction by e2eModerationAction
            LaunchedEffect(e2eRoom) {
                if (e2eRoom == null) return@LaunchedEffect
                val roomIdHex = e2eRoom ?: return@LaunchedEffect
                if (!e2eRoomHexValid(roomIdHex)) {
                    android.util.Log.d(
                        "spider-chat",
                        "moderation scenario: комната не 32 байта (64 hex): $roomIdHex"
                    )
                    return@LaunchedEffect
                }
                // Канал открываем с повторами: ядро может ещё не успеть стартовать.
                val joined = joinRoomWithRetry(
                    roomIdHex,
                    join = roomController::joinRoom,
                    onGiveUp = {
                        val reason = roomController.lastJoinFailureReason
                        android.util.Log.d(
                            "spider-chat",
                            "moderation scenario: комнату не открыть после " +
                                "$E2E_JOIN_ATTEMPTS попыток" +
                                if (reason.isNullOrBlank()) "" else ": $reason"
                        )
                    }
                )
                if (!joined) return@LaunchedEffect
                // Объявляем себя в комнате общим кодеком: состав видят обе стороны.
                roomController.sendModerationEnvelope(
                    roomIdHex,
                    EnvelopeType.JOIN.code,
                    RoomOpsCodec.encodeJoin(JoinOp(roomController.authorKeyHex))
                )
                android.util.Log.d("spider-chat", "moderation scenario: join-конверт отправлен")
                // Ждём DM-сессию с пиром: без неё кадр не расшифровывается получателем.
                val dmEstablished = withTimeoutOrNull(E2E_DM_WAIT_MS) {
                    roomController.dmSessions.first { it.isNotEmpty() }
                } != null
                android.util.Log.d("spider-chat", "moderation scenario: dm=$dmEstablished")
                // Ждём состав комнаты: цели операций — все участники кроме себя.
                var targets = emptyList<String>()
                repeat(E2E_MEMBER_WAIT_STEPS) {
                    targets = roomController.roomMembers(roomIdHex)
                        .filter { it != roomController.authorKeyHex }
                    if (targets.isNotEmpty()) return@repeat
                    delay(E2E_MEMBER_POLL_MS)
                }
                if (targets.isEmpty()) {
                    // Явный маркер причины: без целей операция не ушла бы молча.
                    android.util.Log.d(
                        "spider-chat",
                        "moderation scenario: состав комнаты пуст, операции не отправлены"
                    )
                    return@LaunchedEffect
                }
                android.util.Log.d(
                    "spider-chat",
                    "moderation scenario: целей ${targets.size}"
                )
                targets.forEach { target ->
                    roomController.moderate(roomIdHex, moderationActionOf(e2eAction), target)
                }
            }
            val payload by sharedPayload


            // Прогресс вложения — только из записи передачи (§Ф5): чанки, которые
            // ведут события ядра. Пока записи нет, передача инициирована и стоит
            // на нуле — прежней имитации шагов по таймеру здесь больше нет.
            LaunchedEffect(attachmentMediaId, transfer) {
                while (true) {
                    val current = transfer ?: return@LaunchedEffect
                    if (current.state != TransferState.IN_PROGRESS) return@LaunchedEffect
                    delay(200L)
                    val mediaId = attachmentMediaId ?: break
                    val record = roomController.mediaTransferOf(mediaId) ?: continue
                    transfer = FileTransfer(
                        id = current.id,
                        name = current.name,
                        sizeBytes = current.sizeBytes,
                        sentBytes =
                            if (record.totalChunks <= 0) 0L
                            else current.sizeBytes * record.receivedChunks / record.totalChunks,
                        state =
                            if (record.status.isTerminalTransfer()) TransferState.DONE
                            else TransferState.IN_PROGRESS
                    )
                }
            }
            val pairing by pairingOpen
            if (pairing) {
                PairingScreen(
                    controller = roomController,
                    onBack = { pairingOpen.value = false }
                )
                return@SpiderTheme
            }
            val dialog by dialogRoom
            if (dialog != null) {
                val roomIdHex = dialog ?: return@SpiderTheme
                // Открытие комнаты отмечает её прочитанной на текущий момент.
                roomReadState.markRead(roomIdHex, System.currentTimeMillis())
                // Состояние комнаты пересчитывается на каждый входящий конверт:
                // иначе join/leave/роли в таймлайне не появлялись до повторного входа.
                val dialogStateToken by roomController.messagesRefresh.collectAsState()
                RoomDialogScreen(
                    controller = roomController,
                    roomIdHex = roomIdHex,
                    systemEvents =
                        systemEventsOf(stateFor(roomIdHex, dialogStateToken)),
                    connection = connection,
                    // this внутри Box — BoxScope, поэтому контекст берём явно от Activity.
                    context = this@MainActivity,
                    // Диалог комнаты перехватывает ветку раньше members-экрана — закрываем его, иначе «Участники» не открывается.
                    onOpenMembers = { membersRoom.value = roomIdHex; dialogRoom.value = null },
                    onBack = { dialogRoom.value = null },
                    autoSendText = autoSendText.value,
                    onAttachFile = { filePicker.pick() },
                    attachment = attachment,
                    transfer = transfer,
                    attachmentStatus = attachmentStatus,
                    onAttachmentSend = {
                        attachment?.let { att ->
                            when (val result = roomController.sendAttachment(
                                roomIdHex,
                                att.name,
                                att.sizeBytes,
                                attachmentHash
                            )) {
                                is SendStatus.Queued -> {
                                    attachmentStatus = "вложение в очереди, outbox #" + result.outboxId
                                    attachment = null
                                    attachmentHash = null
                                    attachmentMediaId = null
                                    transfer = null
                                }
                                is SendStatus.Failed -> attachmentStatus = "вложение: " + result.message
                            }
                        }
                    },
                    onAttachmentCancel = {
                        attachment = null
                        attachmentMediaId = null
                        transfer = null
                    },
                    onRequestRecordAudio = {
                        recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                )
                return@SpiderTheme
            }
            val members by membersRoom
            val target by moderationTarget
            // Участники и модерация работают в рамках одной комнаты: membersRoom
            // остаётся установленным, пока открыт любой из двух экранов.
            if (members != null) {
                val membersRoomIdHex = members ?: return@SpiderTheme
                if (target != null) {
                    val targetKeyHex = target ?: return@SpiderTheme
                    val moderationStateToken by roomController.messagesRefresh.collectAsState()
                    ModerationScreen(
                        controller = roomController,
                        state =
                            stateFor(membersRoomIdHex, moderationStateToken),
                        targetKeyHex = targetKeyHex,
                        onApplyState = { updated ->
                            val states = roomStates.value.toMutableMap()
                            states[updated.roomIdHex] = updated
                            roomStates.value = states
                        },
                        onInvalidateState = {
                            // Пересчёт состояния комнаты из записей хранилища:
                            // модерация (muted/banned) применяется движком RoomEngine,
                            // а не оптимистичной копией в UI.
                            val states = roomStates.value.toMutableMap()
                            states.remove(membersRoomIdHex)
                            roomStates.value = states
                        },
                        onBack = { moderationTarget.value = null }
                    )
                    return@SpiderTheme
                }
                val membersStateToken by roomController.messagesRefresh.collectAsState()
                MembersScreen(
                    controller = roomController,
                    state =
                        stateFor(membersRoomIdHex, membersStateToken),
                    onModerateMember = { moderationTarget.value = it },
                    onBack = { membersRoom.value = null }
                )
                return@SpiderTheme
            }
            val settings by settingsOpen
            if (settings) {
                SettingsScreen(
                    controller = roomController,
                    settingsStore = networkSettingsStore,
                    appVersion = appVersion(),
                    onBack = { settingsOpen.value = false },
                    onOpenIdentityBackup = { identityBackupOpen.value = true }
                )
                return@SpiderTheme
            }
            val identityBackup by identityBackupOpen
            if (identityBackup) {
                IdentityBackupScreen(
                    pairingGatewayProvider = { roomController.pairing() },
                    onBack = { identityBackupOpen.value = false }
                )
                return@SpiderTheme
            }
            val onboarding by onboardingOpen
            if (onboarding) {
                OnboardingScreen(
                    controller = roomController,
                    onBack = { onboardingOpen.value = false },
                    pairingGatewayProvider = { roomController.pairing() }
                )
                return@SpiderTheme
            }
            val fileTransfer by fileTransferOpen
            if (fileTransfer) {
                // Реальная передача (§Ф5): байты выбранного файла читаются из
                // кэш-копии и уходят чанками через файловый слой ядра; исход с
                // причиной показывает экран, а не молчаливое «отправлено».
                RealFileTransferScreen(
                    controller = roomController,
                    picked = pickedFile,
                    statusText = fileTransferStatus,
                    onPickFile = { filePicker.pick() },
                    onSend = { picked ->
                        val path = picked.cachePath
                        if (path == null) {
                            fileTransferStatus = "вложение не отправлено: содержимое файла недоступно"
                            return@RealFileTransferScreen
                        }
                        val roomIdHex =
                            dialogRoom.value ?: RoomController.DEMO_ROOM_ID_HEX
                        sendScope.launch {
                            val bytes = withContext(Dispatchers.IO) { File(path).readBytes() }
                            val outcome = roomController.sendAttachmentBytes(
                                roomIdHex,
                                picked.name,
                                picked.sizeBytes,
                                picked.sha256Hex,
                                bytes,
                                roomController.connectedPeers.value.firstOrNull()
                            )
                            fileTransferStatus = attachmentOutcomeLabel(outcome)
                        }
                    },
                    onBack = { fileTransferOpen.value = false }
                )
                return@SpiderTheme
            }
            val mediaTransfers by mediaTransfersOpen
            if (mediaTransfers) {
                val transfers by roomController.mediaTransfersFlow.collectAsState()
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.padding(UiSpec.ScreenPadding)) {
                        MediaTransfersPanel(
                            transfers = transfers,
                            interrupts = roomController.transferInterrupts(),
                            pauses = roomController.transferPauses(),
                            rejections = roomController.transferRejections(),
                            resumes = roomController.transferResumes(),
                            resumeRefusals = roomController.transferResumeRefusals()
                        )
                        Button(onClick = { mediaTransfersOpen.value = false }) {
                            Text(text = "Назад")
                        }
                    }
                }
                return@SpiderTheme
            }
            val call by callOpen
            if (call) {
                CallScreen(
                    controller = roomController,
                    onBack = { callOpen.value = false }
                )
                return@SpiderTheme
            }
            val rooms by roomsOpen
            if (rooms) {
                RoomListScreen(
                    controller = roomController,
                    readState = roomReadState,
                    connection = connection,
                    onOpenRoom = { dialogRoom.value = it },
                    onBack = { roomsOpen.value = false }
                )
                return@SpiderTheme
            }
            Surface(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier.padding(UiSpec.ScreenPadding),
                    verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
                ) {
                    Text(text = "spider-chat", style = LocalSpiderTypography.current.headline)
                    // Статус сервиса общим чипом: смысл несут значок и текст, цвет лишь тон.
                    SpiderStatusChip(
                        tone = if (running) StatusTone.Success else StatusTone.Error,
                        icon = if (running) "✓" else "✕",
                        text = if (running) "сервис запущен" else "сервис остановлен"
                    )
                    // Отказ ядра — ошибко-тоном (роль error + значок «!»), успех и
                    // «не запущено» — приглушённо: причина отказа больше не выглядит
                    // информационной строкой (F10).
                    val core by coreStatus
                    StatusText(text = core.text, isError = core.isError)
                    // Меню сгруппировано по смыслу и по весу кнопок: главное действие —
                    // Primary, остальное — Secondary/Text. Раньше все кнопки были одного
                    // вида и меню не читалось.
                    MenuSection(title = "Сервис") {
                        SpiderButton(
                            text = "Запустить сервис",
                            onClick = { startSwarm(); running = true },
                            modifier = Modifier.fillMaxWidth()
                        )
                        SpiderButton(
                            text = "Остановить сервис",
                            onClick = { stopSwarm(); running = false },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SpiderButton(
                            text = "Исключить из оптимизации батареи",
                            onClick = { requestIgnoreBatteryOptimizations() },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = batteryStatus.value,
                            style = LocalSpiderTypography.current.label,
                            color = LocalSpiderColors.current.onSurfaceVariant
                        )
                        Text(
                            text = standbyStatus.value,
                            style = LocalSpiderTypography.current.label,
                            color = LocalSpiderColors.current.onSurfaceVariant
                        )
                    }
                    MenuSection(title = "Комнаты и связь") {
                        SpiderButton(
                            text = "Комнаты",
                            onClick = { roomsOpen.value = true },
                            modifier = Modifier.fillMaxWidth()
                        )
                        SpiderButton(
                            text = "Камера и QR (blind-pairing)",
                            onClick = { openPairing() },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SpiderButton(
                            text = "Звонки",
                            onClick = { callOpen.value = true },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    MenuSection(title = "Файлы и сеть") {
                        SpiderButton(
                            text = "Передача файлов",
                            onClick = { fileTransferOpen.value = true },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SpiderButton(
                            text = "Передачи медиа",
                            onClick = { mediaTransfersOpen.value = true },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SpiderButton(
                            text = "Настройки сети",
                            onClick = { settingsOpen.value = true },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    MenuSection(title = "Личность и хранилище") {
                        SpiderButton(
                            text = "Личность (онбординг)",
                            onClick = { onboardingOpen.value = true },
                            variant = SpiderButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SpiderButton(
                            text = "Сменить PIN хранилища",
                            onClick = { pinChangeOpen.value = true },
                            variant = SpiderButtonVariant.Text,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (payload != null) {
                        Card(modifier = Modifier.padding(top = UiSpec.SectionSpacing)) {
                            Column(modifier = Modifier.padding(UiSpec.CardPadding)) {
                                Text(text = "Получено для отправки в комнату")
                                if (!payload!!.subject.isNullOrBlank()) {
                                    Text(text = payload!!.subject!!)
                                }
                                Text(text = payload!!.text)
                                Text(text = "Откройте «Комнату» и отправьте оттуда")
                            }
                        }
                    }
                }
            }
            }
            }
        }
    }

    // Повторный share при запущенной активности (launchMode=singleTop).
    // Область активности для разовых фоновых вызовов (поворот конфига после
    // повторного интента): новые зависимости зона не тянет.
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onDestroy() {
        activityScope.cancel()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        // Сетевые extras повторного интента переприменяем: адрес стенда может
        // прийти в живой процесс (boot-receiver/FGS уже подняли ядро на дефолте),
        // и без поворота конфига DHT-кворум недостижим (замер A8 13:46).
        val addrsBefore = networkSettingsStore.loadOrDefault().bootstrapAddrs
        applyBootstrapExtra(intent)
        applyRelayAddrsExtra(intent)
        applyDesktopPeerKeyExtra(intent)
        applyModerationExtra(intent)
        if (networkSettingsStore.loadOrDefault().bootstrapAddrs != addrsBefore) {
            activityScope.launch {
                withContext(Dispatchers.IO) {
                    SpiderCoreRuntime.reapplyConfigIfChanged(this@MainActivity)
                }
            }
        }
    }

    // Применение конфига ядра вне композиции (диагноз A7): ранний выход по PIN-гейту
    // гасил переприменение конфига, и ядро оставалось на дефолтном эмуляторном адресе.
    // Вызывается из onCreate после разбора intent-extra'ов стенда.
    private fun applyCoreConfig() {
        val settings = networkSettingsStore.loadOrDefault()
        startupBootstrapAddrs = settings.bootstrapAddrs
        android.util.Log.d("spider-chat", bootstrapAddrsLogLine(settings.bootstrapAddrs))
        activityScope.launch {
            val startResult = withContext(Dispatchers.IO) {
                android.util.Log.d("spider-chat", "coreGateway=" + if (coreGateway == null) "null" else "ok")
                SpiderCoreRuntime.reapplyConfigIfChanged(this@MainActivity)
            }
            android.util.Log.d("spider-chat", coreStartLogLine(startResult.toString()))
            coreStatus.value = when (startResult) {
                is DomainResult.Error -> coreStatusFailed(startResult.error.message)
                is DomainResult.Success<*> -> coreStatusRunning()
            }
        }
    }

    // Конфиг применён на старте активности; после разблокировки PIN догоняем только
    // реальный уход настроек за время гейта, а не повторяем применение вслепую.
    private fun applyCoreConfigAfterUnlockIfDrifted() {
        val current = networkSettingsStore.loadOrDefault().bootstrapAddrs
        when (unlockCoreConfigAction(startupBootstrapAddrs, current)) {
            is UnlockCoreConfigAction.AlreadyApplied ->
                android.util.Log.d("spider-chat", "pin unlocked: конфиг ядра применён на старте")
            is UnlockCoreConfigAction.Reapply -> {
                android.util.Log.d("spider-chat", "pin unlocked: конфиг ушёл за время гейта, переприменяем")
                activityScope.launch {
                    withContext(Dispatchers.IO) {
                        SpiderCoreRuntime.reapplyConfigIfChanged(this@MainActivity)
                    }
                }
            }
        }
    }

  private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        if (intent.type?.startsWith("text/plain") != true) return

        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        sharedPayload.value = SharedPayload(
            subject = intent.getStringExtra(Intent.EXTRA_SUBJECT),
            text = text
        )
    }

    // Стендовые extras меняют поведение swarm и могут слать текст от имени
    // пользователя, поэтому принимаются только в debug-сборке (F-15 аудита):
    // в release настройки берутся из NetworkSettingsStore, а не из чужого intent.
    private fun standExtrasAllowed(): Boolean = BuildConfig.DEBUG

    // Bootstrap-адрес из intent-extra ( harness задаёт его извне ): добавляет адрес
    // в сохранённые сетевые настройки, чтобы core_start picked it up при старте ядра.
    private fun applyBootstrapExtra(intent: Intent?) {
        if (!standExtrasAllowed()) return
        val addr = intent?.getStringExtra(EXTRA_BOOTSTRAP_ADDR)?.trim() ?: return
        if (addr.isEmpty()) return
        val settings = networkSettingsStore.loadOrDefault()
        // Адрес из intent-extra задаёт стенд: он заменяет список, иначе к адресу
        // гейта добавляется мёртвый адрес по умолчанию и DHT-клиент не знает, к какому
        // bootstrap идти.
        networkSettingsStore.save(settings.copy(bootstrapAddrs = listOf(addr)))
    }

    // Комната для диалога при запуске: по умолчанию демо-комната
    // (детерминированный room_id для гейта Phase 3); intent-extra OPEN_ROOM_ID
    // переопределяет её.
    private fun openDialogRoom(intent: Intent?) {
        // Демо-комната по умолчанию — не стендовый extra, её задаём всегда;
        // переопределение комнаты из чужого intent — только в debug (F-15).
        val extraRoom = intent?.getStringExtra(EXTRA_OPEN_ROOM_ID)?.takeIf { it.isNotEmpty() }
        val roomId = if (extraRoom != null && standExtrasAllowed()) {
            extraRoom
        } else {
            RoomController.DEMO_ROOM_ID_HEX
        }
        dialogRoom.value = roomId
    }

    // Сохраняет текст для автоотправки из intent-extra (используется гейтом Phase 3).
    private fun applyAutoSendExtra(intent: Intent?) {
        if (!standExtrasAllowed()) return
        val text = intent?.getStringExtra(EXTRA_AUTO_SEND_TEXT)?.trim() ?: return
        if (text.isNotEmpty()) {
            autoSendText.value = text
        }
    }

    // Сценарий Ф4 (tests/e2e/room-moderation): комната и операция модерации из
    // intent-extra. Как и прочие стендовые extras — только в debug (F-15).
    private fun applyModerationExtra(intent: Intent?) {
        if (!standExtrasAllowed()) return
        val room = intent?.getStringExtra(EXTRA_ROOM_ID_HEX)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val action = intent?.getStringExtra(EXTRA_MODERATION_ACTION)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        e2eModerationRoom.value = room.lowercase()
        e2eModerationAction.value = action.lowercase()
        android.util.Log.d("spider-chat", "moderation scenario: room=$room action=$action")
    }

    // Список relay-адресов стенда из intent-extra: уходит в настройки сети и оттуда
    // в конфиг ядра (relayAddrs), чтобы ядро резервировало circuit и публиковало его
    // в DHT как маршрут первого класса (гейт Фазы 1 при запрете прямого пути).
    private fun applyRelayAddrsExtra(intent: Intent?) {
        if (!standExtrasAllowed()) return
        val addrs = relayAddrsFromExtra(intent?.getStringExtra(EXTRA_RELAY_ADDRS))
        if (addrs.isEmpty()) return
        val settings = networkSettingsStore.loadOrDefault()
        networkSettingsStore.save(settings.copy(relayAddrs = addrs))
        android.util.Log.d("spider-chat", "relay addrs injected via intent: ${addrs.joinToString(",")}")
    }

    // Сохраняет транспортный peer_id desktop-клиента из intent-extra для поиска в DHT.
    private fun applyDesktopPeerKeyExtra(intent: Intent?) {
        if (!standExtrasAllowed()) return
        val key = intent?.getStringExtra(EXTRA_DESKTOP_PEER_KEY)?.trim() ?: return
        if (key.isNotEmpty()) {
            val settings = networkSettingsStore.loadOrDefault()
            networkSettingsStore.save(settings.copy(desktopPeerKey = listOf(key)))
            // Живой контроллер получает ключ сразу: ядро мог быть поднято раньше
            // инъекции, а идемпотентный startWith ключ уже не применит — поиск
            // пира оставался пустым («peer lookup desktop:» пусто, диагноз A7 B1).
            SpiderCoreRuntime.applyDesktopPeerKey(key)
            android.util.Log.d("spider-chat", "desktop peer_key=$key injected via intent")
        }
    }

    // Исключение из батарейной оптимизации: без него на API 31+ watchdog не сможет
    // перезапустить сервис из фона. Отказ пользователя не ломает экран — статус обновляется.
    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            refreshSurvivalStatuses()
            return
        }

        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.fromParts("package", packageName, null))
        if (direct.resolveActivity(packageManager) != null) {
            batteryOptimizationLauncher.launch(direct)
            return
        }

        // Запасной вариант: общий экран настроек оптимизации батареи.
        batteryOptimizationLauncher.launch(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        )
    }

    private fun refreshSurvivalStatuses() {
        val powerManager = getSystemService(PowerManager::class.java)
        batteryStatus.value =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                powerManager?.isIgnoringBatteryOptimizations(packageName) == true
            ) {
                "исключение из оптимизации батареи получено"
            } else {
                "исключение из оптимизации батареи не получено"
            }

        standbyStatus.value = buildString {
            append("режим ожидания: ")
            append(if (powerManager?.isDeviceIdleMode == true) "активен" else "нет")
            append(", экономия энергии: ")
            append(if (powerManager?.isPowerSaveMode == true) "вкл" else "выкл")
            // Текущий режим swarm из политики (Ф6): ACTIVE / REDUCED_POLL / IDLE.
            append(", swarm: ")
            append(SpiderCoreRuntime.standbyPolicy.mode.name)
        }
    }

    // Версия приложения из пакета: не требует включения buildConfig в gradle.
    private fun appVersion(): String =
        try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }

    private fun openPairing() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
        pairingOpen.value = true
    }

    // Старт только из foreground: с API 31 фоновый старт FGS запрещён.
    private fun startSwarm() {
        Notifications.ensureChannels(this)
        val intent = Intent(this, SwarmKeepAliveService::class.java)
            .setAction(SwarmKeepAliveService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopSwarm() {
        // Останавливаем и ядро: иначе «стоп» гасил только уведомление, а связь жила
        // (F-17 — watchdog и сервис смотрят на признак жизни ядра).
        SpiderCoreRuntime.stop()
        stopService(Intent(this, SwarmKeepAliveService::class.java))
    }

    private fun requestNotificationsPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationsPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
