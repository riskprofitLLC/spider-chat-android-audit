package spider.chat.android.data

import android.content.Context
import spider.chat.android.notify.Notifications
import spider.chat.android.platform.AudioManagerDeviceProvider
import spider.chat.android.service.StandbyPolicy
import spider.chat.android.ui.NetworkSettingsStore
import spider.chat.android.ui.RoomController
import spider.chat.domain.CoreConfigRecord
import spider.chat.domain.CoreError
import spider.chat.android.bootstrapAddrsLogLine
import spider.chat.android.coreStartLogLine
import spider.chat.android.infraConfigChanged
import spider.chat.domain.DomainResult
import spider.chat.domain.RealTransportRepository
import spider.chat.domain.RoomRecord
import spider.chat.domain.TransportRepository
import spider.chat.domain.StorageRepository
import spider.chat.domain.UniffiCoreGateway
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Стек ядра процесса: хранилище, транспорт и контроллер UI живут вне Activity,
// поэтому foreground-сервис и watchdog поднимают и восстанавливают swarm, а не
// только уведомление (F-17 аудита, гейт Ф6).
class CoreStack(
    val storage: StorageRepository,
    val gateway: UniffiCoreGateway,
    val transport: TransportRepository,
    val controller: RoomController,
    // Журнал отправки ядра (§Ф5, C5 v3): вливается в ядро при старте.
    val sendLogJournal: spider.chat.domain.SendLogJournal
)

// Единая точка жизни ядра в процессе. Стартовать ядро имеет право только этот
// объект: MainActivity и SwarmKeepAliveService сходятся сюда, иначе второй вызов
// core_start получает отказ «уже запущено» и связь не поднимается вовсе.
object SpiderCoreRuntime {

    // Инициализация uniffi-шлюза с громким actionable отказом: при stale биндингах
    // относительно libspider_core.so uniffi падает по checksum (BLOCKER #24) —
    // оборачиваем в понятное сообщение с командой перегенерации вместо крипто-краша.
    internal fun <T> createCoreGatewaySafely(init: () -> T): T =
        try {
            init()
        } catch (e: Throwable) {
            throw IllegalStateException(
                "uniffi-биндинги spider-core не инициализированы: ${e.message}. " +
                    "Вероятно, биндинги устарели относительно libspider_core.so (checksum mismatch, BLOCKER #24) — " +
                    "перегенерируйте: bash scripts/gen-bindings.sh, затем пересоберите приложение.",
                e
            )
        }

    @Volatile
    private var stack: CoreStack? = null

    @Volatile
    private var coreStarted = false

    // Адреса, с которыми ядро поднято: переприменение конфига сравнивает их с
    // текущими настройками (F-z89-класс гонки — см. reapplyConfigIfChanged).
    private var startedBootstrapAddrs: List<String> = emptyList()

    // Relay-адреса поднятого ядра: смена списка релеев тоже требует переприменения
    // конфига — иначе резервация circuit остаётся на старом узле (гейт Фазы 1).
    private var startedRelayAddrs: List<String> = emptyList()

    // Listen-адреса поднятого ядра: смена listen (другой порт/интерфейс) требует
    // перезапуска ядра — иначе в DHT остаётся анонс старого порта (диагноз A7 B1:
    // в DHT порт 41741 при реальном листенере 41613).
    private var startedListenAddrs: List<String> = emptyList()

    // Признак жизни ядра для watchdog'а (процесс мог быть убит без onDestroy).
    val isRunning: Boolean get() = coreStarted

    // Последний отказ старта ядра с причиной (F15 аудита клиентов): падение в FGS
    // уходило только в logcat, а уведомление продолжало утверждать «сервис жив».
    // Теперь причина видна и в состоянии приложения — домашний экран показывает её
    // ошибко-тоном, а не только журнал.
    private val _coreFailure = MutableStateFlow<String?>(null)
    val coreFailure: StateFlow<String?> = _coreFailure.asStateFlow()

    // Записать отказ старта ядра: зовут и Activity, и foreground-сервис.
    fun reportCoreFailure(reason: String) {
        if (reason.isNotBlank()) _coreFailure.value = reason
    }

    // Успешный старт гасит прежний отказ.
    fun clearCoreFailure() {
        _coreFailure.value = null
    }

    // Процесс-широкая политика режима ожидания swarm (Ф6, экономия батареи):
    // StandbyReceiver обновляет условия, циклы контроллера и watchdog читают
    // интервалы из её текущего профиля.
    val standbyPolicy = StandbyPolicy()

    // Стек процесса без старта ядра: Activity берёт его же, чтобы экраны работали
    // с тем же хранилищем, что и фоновый сервис.
    @Synchronized
    fun stackFor(context: Context): CoreStack = stack ?: createStack(context).also { stack = it }

    // Поднять ядро, если ещё не поднято. Идемпотентно и потокобезопасно:
    // повторный вызов отдаёт живой стек и не роняет процесс отказом ядра.
    // Ключ desktop-пира к ЖИВОМУ контроллеру, без старта ядра: инъекция стенда или
    // файл настроек приходят после поднятия ядра, а идемпотентный startWith такой
    // ключ не применял — поиск пира оставался пустым («peer lookup desktop:»,
    // диагноз A7 B1 на e2e sf-blob-device).
    fun applyDesktopPeerKey(keyHex: String) {
        if (keyHex.isBlank()) return
        stack?.controller?.applyDesktopPeerKey(keyHex)
    }

    @Synchronized
    fun startWith(context: Context): DomainResult<Unit> {
        val current = stackFor(context)
        val appContext = context.applicationContext
        if (coreStarted) {
            // Ядро уже живо: настройки могли измениться после старта (intent-extra
            // стенда, внешний файл). Ключ desktop применяем к живому контроллеру,
            // иначе ранняя инъекция теряется и peerLookup ходит с пустым ключом.
            NetworkSettingsStore(appContext).load().desktopPeerKey.firstOrNull()
                ?.let { current.controller.applyDesktopPeerKey(it) }
            return DomainResult.Success(Unit)
        }
        // F2: без сохранённой фразы и без явного разрешения эфемерной личности
        // ядро не стартует — иначе каждый старт молча создавал новую личность.
        // Пользователь сначала проходит онбординг (экран «Личность»).
        if (!IdentityBootstrap.identityConfigured(SeedVault(appContext).load())) {
            val reason = "личность не настроена: сохраните seed-фразу на экране «Личность»"
            reportCoreFailure(reason)
            return DomainResult.Error(CoreError.Transport.NoRoute(reason))
        }
        val settingsStore = NetworkSettingsStore(appContext)
        // F-z81: подписанный список узлов. Пре-стартовая попытка обновления —
        // только когда адреса не заданы ни пользователем, ни инфраструктурным
        // файлом, и адрес манифеста настроен; отказ старт не блокирует.
        val nodeList = NodeListRepository(
            store = settingsStore.keyValueStore(),
            pinnedKeyPem = { pinnedManifestKeyPem(appContext) }
        )
        // F-z89: сеть уходит с главного потока — синхронный refresh на main
        // давал NetworkOnMainThreadException при настроенном адресе манифеста.
        if (!settingsStore.hasExplicitBootstrap()) {
            val manifestUrl = settingsStore.load().manifestUrl
            if (manifestUrl.isNotBlank()) {
                if (nodeList.cachedStatus().verified) {
                    // Кэш свежий: плановое обновление в фоне, применится на следующем старте.
                    refreshNodeListInBackground(nodeList, manifestUrl)
                } else {
                    // Холодный старт без кэша: одна попытка в отдельном потоке с
                    // ограниченным ожиданием — адреса нужны этому же старту.
                    refreshNodeListAndWait(nodeList, manifestUrl)
                }
            }
        }
        val settings =
            settingsStore.loadOrDefault(nodeList.verifiedBootstrapAddrs())
        // Наблюдаемость применения конфига: строка уходит всегда, кто бы ни стартовал
        // ядро (Activity, FGS, watchdog, boot-receiver) — дефект A7 жил в логе как
        // отсутствие этих строк.
        android.util.Log.d(
            "spider-chat",
            "core start config: " + bootstrapAddrsLogLine(settings.bootstrapAddrs) +
                " relay=" + settings.relayAddrs.joinToString(",") +
                " listen=" + settings.listenAddrs.joinToString(",")
        )
        // Ключ desktop из настроек только если задан: иначе остаётся ключ стенда.
        settings.desktopPeerKey.firstOrNull()?.let { current.controller.applyDesktopPeerKey(it) }
        // F-z93: проверенные адреса уходят отдельным полем и не смешиваются с
        // пользовательскими строками — иначе ядро сыплет infra-user-refused на
        // собственные записи манифеста (merge_infra_addrs, паритет с desktop).
        val result = current.controller.coreStart(
            CoreConfigRecord(
                bootstrapAddrs = settings.bootstrapAddrs,
                relayAddrs = settings.relayAddrs,
                listenAddrs = settings.listenAddrs,
                verifiedBootstrapAddrs = settings.verifiedBootstrapAddrs
            )
        )
        if (result is DomainResult.Success) {
            // §Ф5: влить сохранённый журнал отправки в свежее ядро — иначе после
            // рестарта ядро не сможет докачать блобы по запросу пира.
            when (val r = current.sendLogJournal.restore()) {
                is DomainResult.Error ->
                    android.util.Log.w("spider-chat", "send-log restore refused: ${r.error.message}")
                is DomainResult.Success ->
                    android.util.Log.d("spider-chat", "send-log restored")
                null -> Unit
            }
            coreStarted = true
            startedBootstrapAddrs = settings.bootstrapAddrs
            startedRelayAddrs = settings.relayAddrs
            startedListenAddrs = settings.listenAddrs
            clearCoreFailure()
            android.util.Log.d("spider-chat", coreStartLogLine("Success"))
        } else if (result is DomainResult.Error) {
            // Отказ старта виден пользователю, а не только в logcat (F15).
            reportCoreFailure(result.error.message)
            android.util.Log.d("spider-chat", coreStartLogLine("Error: " + result.error.message))
        }
        return result
    }

    // Останов ядра без сброса стека: экраны держат ссылки на контроллер и после
    // «стопа» должны иметь возможность поднять swarm заново тем же объектом.
    @Synchronized
    fun stop() {
        // §Ф5: выгрузить журнал отправки до остановки ядра.
        stack?.sendLogJournal?.persist(force = true)
        stack?.controller?.coreStop()
        coreStarted = false
        startedBootstrapAddrs = emptyList()
        startedRelayAddrs = emptyList()
        startedListenAddrs = emptyList()
    }

    // Переприменение конфига после старта ядра (F-z89-класс гонки): стенд передаёт
    // адрес bootstrap интентом ПОСЛЕ того, как boot-receiver или FGS подняли ядро на
    // настройках по умолчанию. Идемпотентный startWith такой адрес не применял —
    // announce уходил на несуществующий узел и DHT-кворум был недостижим (замер A8:
    // «core started» с дефолтом в 13:46:19, правильный адрес в лог только в 13:46:23).
    // Возвращает Success без поворота, если конфиг не менялся.
    @Synchronized
    fun reapplyConfigIfChanged(context: Context): DomainResult<Unit> {
        if (!coreStarted) {
            android.util.Log.d("spider-chat", "config reapply: ядро не поднято — старт")
            return startWith(context)
        }
        val settings =
            NetworkSettingsStore(context.applicationContext).loadOrDefault()
        if (!infraConfigChanged(startedBootstrapAddrs, settings.bootstrapAddrs) &&
            !infraConfigChanged(startedRelayAddrs, settings.relayAddrs) &&
            !infraConfigChanged(startedListenAddrs, settings.listenAddrs)
        ) {
            android.util.Log.d("spider-chat", "config reapply: конфиг не менялся")
            return DomainResult.Success(Unit)
        }
        android.util.Log.d("spider-chat", "config reapply: конфиг изменился, перезапуск ядра")
        stop()
        return startWith(context)
    }

    private fun createStack(context: Context): CoreStack {
        val appContext = context.applicationContext
        // Шлюз нужен ДО хранилища: запечатанное хранилище (C6.3 option C) строится
        // через platformSealedStorageFactory(gateway, context) — крипта seal/unlock
        // идёт через CoreGateway.storage*.
        val gateway = createCoreGatewaySafely { UniffiCoreGateway() }
        // Единственный шов выбора StorageRepository (F-26 + C6.3): ЗАПЕЧАТАННОЕ durable
        // хранилище напрямую, без WAL-обёртки — обёртка поверх durable-делегата
        // дублирует записи при рестарте (DURABLE-STORAGE.md, доказано тестом).
        // Хранилище стартует запертым: демо-наполнение — только после unlock (см. seedDemoRoomsIfUnlocked).
        val storage = StorageFactory.default(appContext, gateway)
        // Журнал обработанных SF-блобов (Ф6): переживает смерть процесса и ребут,
        // после рестарта применяются только недостающие блобы (гейт Ф6).
        val sfBlobJournal = DurableSfBlobJournal(
            DurableSfBlobJournal.journalFileIn(appContext.filesDir)
        )
        // Журнал прогресса исходящих передач (§Ф5 durable-resume): переживает смерть
        // процесса, возобновление медиа продолжается с верного чанка.
        val outgoingResumeStore = OutgoingMediaResumeStore(
            OutgoingMediaResumeStore.journalFileIn(appContext.filesDir)
        )
        // Журнал отправки ядра (§Ф5, C5 v3): байты export_send_log переживают
        // смерть процесса; вливаются в ядро после успешного старта.
        val sendLogJournal = spider.chat.domain.SendLogJournal(
            java.io.File(appContext.filesDir, "send-log.bin").absolutePath,
            gateway
        )
        // Верификатор подписи автора на пути приёма (C1, остаток F-25): домен
        // проверяет подпись сам, не полагаясь только на ядро.
        val transport = RealTransportRepository(gateway, verifier = Ed25519Verifier)
        val controller = RoomController(
            storage,
            transport,
            gateway,
            // Личность процесса (C2): валидная фраза в хранилище — восстановление,
            // иначе ядро создаёт новую. Вызов идёт до core_start.
            identityProvider = identityProviderFor(context.applicationContext),
            // Вторая линия проверки подписи автора на приёмном пути (C1): транспорт
            // уже проверил подпись до эмиссии события, клиент перепроверяет сам.
            signatureVerifier = Ed25519Verifier,
            sfBlobJournal = sfBlobJournal,
            standbyPolicy = standbyPolicy,
            // Аудио-устройства звонков (Ф5) — поверх AudioManager приложения.
            audioDeviceProvider = AudioManagerDeviceProvider(appContext),
            // Уведомления о входящих сообщениях при работающем FGS (Ф3).
            incomingNotifier = { _, _, text ->
                Notifications.showIncoming(appContext, null, text)
            },
            // Общие уведомления о событиях: входящий звонок, модерация на себя,
            // доставка после офлайн-периода (аудит путей уведомлений).
            uiNotifier = { title, text ->
                Notifications.showIncoming(appContext, title, text)
            },
            // Файловый слой ядра (F-z55): fileSendChunk/fileTakeCompleted/fileWantChunks;
            // прогресс отправки (§Ф5) драйвер берёт из доменного шлюза напрямую.
            fileGateway = UniffiCoreFileGateway(),
            // Call-сигналинг ядра (F-z55): callSignalEncode/Decode — единый кодек кадров.
            callGateway = UniffiCoreCallGateway(),
            // Крипто-API сопряжения и резервной копии личности (C2/F14): сессия, ключи
            // устройств, грант, запечатанный ответ, seed-фраза и её отпечаток.
            pairingGateway = createCoreGatewaySafely { UniffiCorePairingGateway() },
            // Прогресс исходящих передач (§Ф5): возобновление после рестарта приложения.
            outgoingResumeStore = outgoingResumeStore,
            sendLogJournal = sendLogJournal
        )
        return CoreStack(storage, gateway, transport, controller, sendLogJournal)
    }

    // Поставщик авторского ключа с опорой на хранилище seed-фразы: восстановление
     // личности по фразе (C2) либо создание новой, если фразы нет или она невалидна.
     private fun identityProviderFor(context: Context): () -> ByteArray? {
         val vault = SeedVault(context)
         return {
             val phrase = vault.load()
             if (phrase == null && vault.hasStoredPhrase()) {
                 // Фраза сохранена, но не расшифровывается: молчаливое CreateNew
                 // сменило бы авторский ключ пользователя без следа.
                 android.util.Log.w(
                     "spider-chat",
                     "seed phrase не расшифровывается (ключ keystore сменён?) — создаётся новая личность"
                 )
             }
             when (val start = IdentityBootstrap.resolve(phrase)) {
                 is IdentityBootstrap.Start.Restore ->
                     CoreIdentity.restore(IdentityBootstrap.wordsOf(start.phrase))
                 // Сюда попадаем только при явном разрешении эфемерной личности
                 // (гейт в startWith) либо при гонке «фраза удалена после проверки».
                 IdentityBootstrap.Start.CreateNew ->
                     if (IdentityBootstrap.ephemeralAllowed()) CoreIdentity.create() else null
             }
         }
     }

     // Демо-наполнение после разблокировки запечатанного хранилища: при locked запись
    // в SealedStorageRepository — явный отказ (контракт C6), поэтому seed вызывается
    // из MainActivity после успешного unlock(pin).
    fun seedDemoRoomsIfUnlocked() {
        val current = stack ?: return
        if (current.storage.locked) return
        seedDemoRooms(current.storage)
    }

    // Демо-комнаты процесса: без них список комнат пуст при старте из сервиса.
    private fun seedDemoRooms(repository: StorageRepository) {
        if (repository.rooms().isNotEmpty()) return
        repository.saveRoom(
            RoomRecord(
                roomIdHex = RoomController.DEMO_ROOM_ID_HEX,
                createdAtMs = System.currentTimeMillis(),
                metaJson = """{"name":"Общая комната"}"""
            )
        )
        repository.saveRoom(
            RoomRecord(
                roomIdHex = "33".repeat(32),
                createdAtMs = System.currentTimeMillis(),
                metaJson = """{"name":"Рабочая"}"""
            )
        )
    }

    // Плановое обновление списка узлов в фоне: главный поток не трогаем (F-z89).
    private fun refreshNodeListInBackground(nodeList: NodeListRepository, url: String) {
        Thread { logNodeListRefresh(nodeList.refresh(url)) }
            .apply { isDaemon = true }
            .start()
    }

    // Холодный старт без кэша: попытка в отдельном потоке с ограниченным
    // ожиданием — таймауты загрузки уже ограничены, join страхует от зависшего потока.
    private fun refreshNodeListAndWait(nodeList: NodeListRepository, url: String) {
        val worker = Thread { logNodeListRefresh(nodeList.refresh(url)) }
        worker.isDaemon = true
        worker.start()
        worker.join(NODE_LIST_REFRESH_WAIT_MS)
    }

    private fun logNodeListRefresh(status: NodeListStatus) {
        android.util.Log.d(
            "spider-chat",
            if (status.verified) {
                "node list verified from network: nodes=" + status.nodeCount +
                    " version=" + status.version + " expires=" + status.expiresAtText
            } else {
                "node list refresh failed: " + status.reason
            }
        )
    }

    // Потолок ожидания обновления на холодном старте.
    private const val NODE_LIST_REFRESH_WAIT_MS = 8_000L

}