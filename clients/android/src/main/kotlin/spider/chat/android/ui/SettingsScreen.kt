package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import spider.chat.android.data.NodeListRepository
import spider.chat.android.data.NodeListStatus
import spider.chat.android.data.pinnedManifestKeyPem

// Текст статуса подписанного списка узлов (F-z81): проверенный список
// показывается составом, непроверенный — с причиной, чтобы стендовый адрес
// по умолчанию не выглядел доверенным источником инфраструктурных адресов.
internal fun nodeStatusText(status: NodeListStatus): String =
    if (status.verified) {
        buildString {
            append("проверен (")
            append(status.source)
            append("): узлов ")
            append(status.nodeCount)
            append(", версия ")
            append(status.version)
            append(", действует до ")
            append(status.expiresAtText)
            // Пояснение проверенного статуса (отклонённый откат версии F-z99).
            if (status.note.isNotEmpty()) append(" — ").append(status.note)
        }
    } else {
        buildString {
            append("не проверен")
            if (status.source.isNotEmpty()) append(" (" + status.source + ")")
            if (status.reason.isNotEmpty()) append(": " + status.reason)
        }
    }

// Экран настроек сети: поля bootstrap/relay/listen (форма CoreConfig, C5 v2),
// сохранение в SharedPreferences, текущая личность и версия приложения.
@Composable
fun SettingsScreen(
    controller: RoomController,
    settingsStore: NetworkSettingsStore,
    appVersion: String,
    onBack: () -> Unit,
    // Экран резервной копии личности (C2/F14): seed-фраза и отпечаток из ядра.
    onOpenIdentityBackup: () -> Unit = {}
) {
    val stored = remember { settingsStore.load() }
    var bootstrap by remember {
        mutableStateOf(stored.bootstrapAddrs.joinToString("\n"))
    }
    var relay by remember { mutableStateOf(stored.relayAddrs.joinToString("\n")) }
    var listen by remember { mutableStateOf(stored.listenAddrs.joinToString("\n")) }
    var manifestUrl by remember { mutableStateOf(stored.manifestUrl) }
    var status by remember { mutableStateOf("") }

    // Подписанный список узлов (F-z81): статус из кэша и ручное обновление.
    // Обновление уходит в IO — сеть не блокирует композицию экрана.
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nodeList = remember {
        NodeListRepository(
            store = settingsStore.keyValueStore(),
            pinnedKeyPem = { pinnedManifestKeyPem(context) }
        )
    }
    var nodeStatus by remember { mutableStateOf(nodeList.cachedStatus()) }

    val identity = controller.identities().firstOrNull()

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Настройки сети", style = LocalSpiderTypography.current.headline)

            OutlinedTextField(
                value = bootstrap,
                onValueChange = { bootstrap = it },
                label = { Text(text = "Bootstrap-адреса") },
                placeholder = { Text(text = "/ip4/127.0.0.1/tcp/4001/p2p/...") },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = relay,
                onValueChange = { relay = it },
                label = { Text(text = "Relay-адреса") },
                placeholder = { Text(text = "/ip4/127.0.0.1/tcp/4002/p2p/...") },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = listen,
                onValueChange = { listen = it },
                label = { Text(text = "Listen-адреса") },
                placeholder = { Text(text = "/ip4/0.0.0.0/tcp/0") },
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = {
                    // Сохранение через копию: ключ desktop и адрес манифеста из
                    // хранилища не теряются при сохранении полей экрана.
                    settingsStore.save(
                        stored.copy(
                            bootstrapAddrs = addrLines(bootstrap),
                            relayAddrs = addrLines(relay),
                            listenAddrs = addrLines(listen),
                            manifestUrl = manifestUrl.trim()
                        )
                    )
                    status = "настройки сохранены"
                }
            ) {
                Text(text = "Сохранить")
            }

            if (status.isNotEmpty()) {
                StatusText(text = status)
            }

            Text(text = "Список узлов", style = LocalSpiderTypography.current.title)
            // Непроверенный список узлов — значком и текстом, а не только цветом:
            // «не проверен» должно читаться без восприятия цвета.
            Text(
                text = (if (nodeStatus.verified) "✓ " else "⚠ ") + nodeStatusText(nodeStatus),
                style = LocalSpiderTypography.current.label,
                color =
                    if (nodeStatus.verified) LocalSpiderColors.current.onSurfaceVariant
                    else LocalSpiderColors.current.error
            )
            OutlinedTextField(
                value = manifestUrl,
                onValueChange = { manifestUrl = it },
                label = { Text(text = "Адрес манифеста") },
                placeholder = { Text(text = "http://127.0.0.1:18080/manifest") },
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = {
                    // Состояние загрузки явное: пока сеть не ответила, статус говорит об этом.
                    status = "список узлов обновляется…"
                    scope.launch {
                        nodeStatus = withContext(Dispatchers.IO) {
                            nodeList.refresh(manifestUrl.trim())
                        }
                        status = ""
                    }
                }
            ) {
                Text(text = "Обновить список узлов")
            }
            // Пре-стартовое обновление и применение адресов — на стороне
            // SpiderCoreRuntime.startWith: экран только показывает статус.

            Text(text = "Личность", style = LocalSpiderTypography.current.title)
            if (identity == null) {
                Text(text = "Личность не создана — откройте онбординг")
            } else {
                Text(
                    text = "id: " + identity.identityIdHex,
                    style = LocalSpiderTypography.current.monospace
                )
                Text(
                    text = "ключ primary: " + controller.authorKeyHex,
                    style = LocalSpiderTypography.current.monospace
                )
            }

            Button(onClick = onOpenIdentityBackup) {
                Text(text = "Резервная копия личности")
            }

            Text(
                text = "Версия приложения: " + appVersion,
                style = LocalSpiderTypography.current.label
            )

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}
