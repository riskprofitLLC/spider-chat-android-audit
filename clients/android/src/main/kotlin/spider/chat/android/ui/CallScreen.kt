package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import spider.chat.domain.CallEndContext
import spider.chat.domain.CallFailureReason
import spider.chat.domain.CallSession
import spider.chat.domain.CallSessionState
import spider.chat.domain.CallSignalKind
import spider.chat.domain.fromContext
import spider.chat.domain.CallSignalOp
import spider.chat.domain.RoomOpsCodec
import spider.chat.android.platform.AudioDevice

// Экран звонков: сигналинг (C3 0x09) и состояния сессий из событий ядра.
// Медиа-путь подключён (F-z55): PCM 16 кГц через ядро (call-audio-spec v1).
// Экран показывает ход сигналинга и состояния сессий.
@Composable
fun CallScreen(controller: RoomController, onBack: () -> Unit) {
    val sessions by controller.callSessions.collectAsState()
    val signals by controller.callSignals.collectAsState()
    // Аудио-устройства звонка (Ф5): выбор переживает смену состояния сессии.
    val audioOutputs by controller.callAudio.outputs.collectAsState()
    val audioInputs by controller.callAudio.inputs.collectAsState()
    val selectedOutput by controller.callAudio.selectedOutput.collectAsState()
    val selectedInput by controller.callAudio.selectedInput.collectAsState()

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Звонки", style = LocalSpiderTypography.current.title)
            Text(
                text = "Сигналинг C3 0x09; медиа-подключение подключается отдельно.",
                style = LocalSpiderTypography.current.label,
                color = LocalSpiderColors.current.onSurfaceVariant
            )

            Text(text = "Сессии", style = LocalSpiderTypography.current.title)
            // Аномалии переходов (§Ф5): store фиксирует их явно — UI не молчит.
            val anomalies = controller.callAnomalies()
            if (anomalies.isNotEmpty()) {
                Text(
                    text = "переходы не по таблице: " + anomalies.size,
                    style = LocalSpiderTypography.current.label,
                    color = LocalSpiderColors.current.error
                )
            }
            if (sessions.isEmpty()) {
                EmptyStateText(text = "Сессий нет")
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(sessions) { session ->
                        // Вывод — чистая функция общей модели (callSessionView);
                        // причина отказа (§Ф5) — из контекста клиента.
                        val view = callSessionView(session)
                        // Причина отказа — маппинг общего домена из контекста клиента (§Ф5).
                        val reason = CallFailureReason.UNKNOWN.fromContext(
                            controller.callEndContexts()[view.sessionIdHex]
                                ?: CallEndContext.UNKNOWN_EVENT
                        )
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(vertical = UiSpec.ItemSpacing)
                        ) {
                            Column(modifier = Modifier.padding(UiSpec.SectionSpacing)) {
                                Text(
                                    text = view.sessionIdHex.take(16) + "…",
                                    style = LocalSpiderTypography.current.body
                                )
                                Text(
                                    text = callStateLabelWithReason(session.state, reason),
                                    style = LocalSpiderTypography.current.label,
                                    // Терминальные состояния (сбой) — цветом ошибки.
                                    color =
                                        if (view.terminal && session.state == CallSessionState.FAILED)
                                            LocalSpiderColors.current.error
                                        else LocalSpiderColors.current.onSurfaceVariant
                                )
                                // Участники из модели общего store: без медиа-стека
                                // это всё, что клиент знает о сессии.
                                Text(
                                    text = "участников: " + view.participantsCount,
                                    style = LocalSpiderTypography.current.label,
                                    color = LocalSpiderColors.current.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Выбор устройств ввода/вывода (Ф5): списки из платформы, отметка выбора.
            Text(text = "Аудио (устройства)", style = LocalSpiderTypography.current.title)
            if (audioOutputs.isEmpty() && audioInputs.isEmpty()) {
                EmptyStateText(text = "Аудиоустройства не перечислены")
            } else {
                Text(text = "Выход:", style = LocalSpiderTypography.current.label)
                audioOutputs.forEach { device ->
                    AudioDeviceRow(
                        device = device,
                        selected = selectedOutput?.id == device.id,
                        onSelect = { controller.callAudio.selectOutput(device) }
                    )
                }
                Text(text = "Вход:", style = LocalSpiderTypography.current.label)
                audioInputs.forEach { device ->
                    AudioDeviceRow(
                        device = device,
                        selected = selectedInput?.id == device.id,
                        onSelect = { controller.callAudio.selectInput(device) }
                    )
                }
            }

            Text(text = "Кадры сигналинга", style = LocalSpiderTypography.current.title)
            if (signals.isEmpty()) {
                EmptyStateText(text = "Кадров сигналинга нет")
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(signals) { op ->
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(vertical = UiSpec.ItemSpacing)
                        ) {
                            Text(
                                text = callSignalLabel(op),
                                style = LocalSpiderTypography.current.label,
                                color = LocalSpiderColors.current.onSurfaceVariant,
                                modifier = Modifier.padding(UiSpec.SectionSpacing)
                            )
                        }
                    }
                }
            }

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}

// Строка выбора аудио-устройства в списке экрана звонка.
@Composable
private fun AudioDeviceRow(device: AudioDevice, selected: Boolean, onSelect: () -> Unit) {
    Button(
        onClick = onSelect,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = UiSpec.ItemSpacing)
            .heightIn(min = UiSpec.MinTouchTarget)
    ) {
        Text(text = (if (selected) "✓ " else "") + audioDeviceLabel(device))
    }
}

// Состояние сессии по коду ядра: известный код — сам, неизвестный — FAILED.
// Единый фолбэк клиента; тест паритета проверяет все коды + неизвестный.
internal fun callSessionStateOrFailed(code: Byte): CallSessionState =
    CallSessionState.fromCode(code) ?: CallSessionState.FAILED

// Вывод сессии для UI — чистая функция общей модели CallSession: id в hex,
// подпись состояния, число участников, терминальность. Ничего не изобретено
// локально — все поля из shared-модели.
data class CallSessionView(
    val sessionIdHex: String,
    val stateLabel: String,
    val participantsCount: Int,
    val terminal: Boolean
)

internal fun callSessionView(session: CallSession): CallSessionView = CallSessionView(
    sessionIdHex = RoomOpsCodec.bytesToHex(session.sessionId),
    stateLabel = callStateLabel(session.state),
    participantsCount = session.participants.size,
    terminal = session.state == CallSessionState.ENDED || session.state == CallSessionState.FAILED
)

// Человекочитаемое состояние сессии (чистая функция — проверяется тестом).
internal fun callStateLabel(state: CallSessionState): String =
    when (state) {
        CallSessionState.CALLING -> "исходящий вызов"
        CallSessionState.RINGING -> "звонок"
        CallSessionState.ACTIVE -> "разговор"
        CallSessionState.ENDED -> "завершён"
        CallSessionState.FAILED -> "сбой"
    }

// Подпись кадра сигналинга по kind'у кодекка и идентификатору сессии.
internal fun callSignalLabel(op: CallSignalOp): String =
    when (op.kind) {
        CallSignalKind.OFFER -> "offer"
        CallSignalKind.ANSWER -> "answer"
        CallSignalKind.ICE_CANDIDATE -> "ice-candidate"
        CallSignalKind.BYE -> "bye"
        CallSignalKind.DECLINE -> "decline"
    } + " · seq " + op.seq + " · сессия " + op.sessionIdHex.take(12)