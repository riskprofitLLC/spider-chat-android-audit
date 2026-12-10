package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderShapes
import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import androidx.core.content.ContextCompat
import spider.chat.android.data.VoicePlaybackStore
import spider.chat.android.platform.VoicePlayer
import spider.chat.android.platform.VoiceRecorder
import spider.chat.ui.FileTransfer
import spider.chat.ui.PickedFile
import spider.chat.ui.TransferState
import spider.chat.ui.VoiceMessage
import spider.chat.ui.VoiceMessageCard
import spider.chat.ui.VoiceMessageState
import spider.chat.ui.ActiveCallPanel
import spider.chat.ui.components.SpiderStatusChip
import spider.chat.ui.components.StatusTone
import spider.chat.ui.formatDuration
import spider.chat.ui.formatBytes
import java.util.UUID
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.focus.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import spider.chat.domain.MessageDelivery
import spider.chat.domain.SendStatus

// Сообщение для списка диалога; payload скелета — открытый текст.
data class DialogMessage(
    val seq: Long,
    val timestampMs: Long,
    val text: String,
    val outgoing: Boolean,
    // Автор записи: дедуп лога — по паре (author_key, seq), у каждого автора
    // свой счётчик seq, поэтому одного seq для идентификации недостаточно.
    val authorKeyHex: String = "",
    // Статус доставки исходящего сообщения: заполняется RoomController после send(); для входящих — null.
    val delivery: MessageDelivery? = null,
    // Сообщение ждёт офлайн-доставки через SF-блоб (STORE_FORWARD): подпись
    // «ждёт офлайн-доставки» вместо «отправлено» (delivery-status.md §5, паритет с desktop).
    val sfWaiting: Boolean = false
)

// Элемент таймлайна диалога: сообщение, системное событие или голосовое.
sealed interface TimelineItem {
    data class Message(val message: DialogMessage) : TimelineItem
    data class System(val event: SystemEvent) : TimelineItem
    data class Voice(val message: VoiceMessage) : TimelineItem
}

// Таймлайн диалога: сообщения, системные события и голосовые комнаты в одном порядке по времени.
fun buildTimeline(
    messages: List<DialogMessage>,
    events: List<SystemEvent>,
    voices: List<VoiceMessage>
): List<TimelineItem> {
    val messageItems = messages.map { TimelineItem.Message(it) }
    val eventItems = events.map { TimelineItem.System(it) }
    val voiceItems = voices.map { TimelineItem.Voice(it) }
    return (messageItems + eventItems + voiceItems).sortedBy { item ->
        when (item) {
            is TimelineItem.Message -> item.message.timestampMs
            is TimelineItem.System -> item.event.timestampMs
            is TimelineItem.Voice -> item.message.timestampMs
        }
    }
}

// Ключ элемента таймлайна для LazyColumn. Дедуп лога — по паре (author_key, seq):
// у двух авторов комнаты свой счётчик seq, поэтому ключ только по seq давал
// дубликат «m:0» и ронял приложение («Key was already used») на втором клиенте.
internal fun timelineItemKey(item: TimelineItem): String = when (item) {
    is TimelineItem.Message -> "m:" + item.message.authorKeyHex + ":" + item.message.seq
    is TimelineItem.System ->
        "s:" + item.event.kind + ":" + item.event.targetKeyHex + ":" + item.event.timestampMs
    is TimelineItem.Voice -> "v:" + item.message.id
}

// Экран диалога комнаты: список и ввод идут через RoomController; статус доставки
// показывается в пузыре исходящего сообщения (отправлено/доставлено/ошибка).
// Вложение-файл через нативный пикер: карточка с прогрессом шагами, как на desktop.
// Системные события (join/leave/role) показаны отдельным типом записей.
@Composable
fun RoomDialogScreen(
    controller: RoomController,
    roomIdHex: String,
    systemEvents: List<SystemEvent>,
    connection: ConnectionSnapshot,
    context: Context,
    onOpenMembers: () -> Unit,
    onBack: () -> Unit,
    onAttachFile: () -> Unit,
    attachment: PickedFile?,
    transfer: FileTransfer?,
    attachmentStatus: String,
    onAttachmentSend: () -> Unit,
    onAttachmentCancel: () -> Unit,
    onRequestRecordAudio: () -> Unit,
    autoSendText: String? = null
) {
    var input by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    // Признак ошибки для статусной строки внизу экрана (красный текст).
    var statusIsError by remember { mutableStateOf(false) }
    // Список перечитывается на каждый входящий конверт: токен обновления инкрементит
    // RoomController, collectAsState будит композицию, remember(token) берёт свежий список.
    // Прежний вариант снимал список один раз при входе — чужие сообщения не появлялись.
    val refreshToken by controller.messagesRefresh.collectAsState()
    var messages by remember(refreshToken) { mutableStateOf(controller.messages(roomIdHex)) }
    var lastDebouncedText by remember { mutableStateOf("") }
    // Отправить текст из поля ввода: общая точка для Enter/IME Done и кнопки "Отправить".
    val sendInput = {
        android.util.Log.d("spider-chat-sendInput", "sendInput called, input='" + input + "'")
        if (input.isNotBlank()) {
            when (val result = controller.send(roomIdHex, input)) {
                is SendStatus.Queued -> {
                    status = "в очереди, outbox #" + result.outboxId
                    statusIsError = false
                    lastDebouncedText = ""
                    input = ""
                    messages = controller.messages(roomIdHex)
                }
                is SendStatus.Failed -> {
                    status = "не доставлено: " + result.message
                    statusIsError = true
                }
            }
        }
    }

    // Автоотправка текста из intent-extra (используется гейтом Phase 3 вместо adb input).
    // Ждём установления DM-сессии с пиром («dm-established» из ядра): без неё кадр не
    // расшифровывается получателем. Живую сессию берём из StateFlow контроллера —
    // снимок connection создаётся на композиции и внутри эффекта не обновляется.
    // Если сессия не поднялась за таймаут — отправляем всё равно: outbox с дренажом
    // доставит конверт, когда сессия появится.
    LaunchedEffect(autoSendText) {
        android.util.Log.d("spider-chat-autosend", "LaunchedEffect fired, autoSendText='$autoSendText'")
        if (autoSendText != null) {
            val startedAt = System.currentTimeMillis()
            val established = withTimeoutOrNull(AUTO_SEND_WAIT_MS) {
                controller.dmSessions.first { it.isNotEmpty() }
            } != null
            val waitedMs = System.currentTimeMillis() - startedAt
            android.util.Log.d(
                "spider-chat-autosend",
                "sending auto text: '$autoSendText' (dm-established=$established, waited ${waitedMs}ms)"
            )
            input = autoSendText
            // Не вызываем sendInput() здесь — дебаунс LaunchedEffect(input) ниже
            // отправит текст один раз, когда поле стабилизируется.
        }
    }

    // Дебаунс-отправка при изменении текста (для adb input text, когда keyevent 66
    // не срабатывает на аппаратной клавиатуре эмулятора). После 800 мс без изменений
    // текста отправляем сообщение автоматически.
    LaunchedEffect(input) {
        if (input.isNotBlank() && input != lastDebouncedText) {
            delay(800)
            if (input.isNotBlank() && input != lastDebouncedText) {
                lastDebouncedText = input
                sendInput()
            }
        }
    }

    // Автофокус поля ввода при открытии диалога: тогда adb input text + Enter
    // (и ручной ввод) попадают в поле без лишних касаний — нужно для гейта Phase 3.
    // Периодически обновляем фокус, чтобы поле оставалось активным для adb input.
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        while (true) {
            delay(1000)
            focusRequester.requestFocus()
        }
    }

    val voiceMessages = remember(roomIdHex) {
        mutableStateListOf<VoiceMessage>().apply {
            addAll(controller.voiceMessages(roomIdHex))
        }
    }
    val recorder = remember(roomIdHex) { VoiceRecorder(context.cacheDir) }
    val player = remember(roomIdHex) { VoicePlayer() }
    // Позиции воспроизведения переживают смену конфигурации и смерть процесса:
    // play стартует с сохранённой позиции, stop/dispose сохраняет текущую.
    val playbackStore = remember(roomIdHex) {
        VoicePlaybackStore(VoicePlaybackStore.storeFileIn(context.cacheDir))
    }
    var recording by remember { mutableStateOf(false) }
    var recordingElapsedMs by remember { mutableStateOf(0L) }
    var playingVoiceId by remember { mutableStateOf<String?>(null) }

    DisposableEffect(roomIdHex) {
        onDispose {
            // Сохраняем позицию активного воспроизведения перед уходом с экрана.
            playingVoiceId?.let { id ->
                val msg = voiceMessages.firstOrNull { it.id == id }
                if (msg != null) {
                    playbackStore.savePosition(id, player.currentPositionMs().toLong(), msg.durationMs)
                }
            }
            recorder.cancel()
            player.stop()
        }
    }

    player.onCompletion = {
        val index = voiceMessages.indexOfFirst { it.id == playingVoiceId }
        if (index >= 0 && voiceMessages[index].state == VoiceMessageState.PLAYING) {
            voiceMessages[index] = voiceMessages[index].copy(state = VoiceMessageState.PLAYED)
        }
        playingVoiceId?.let { playbackStore.clear(it) }
        playingVoiceId = null
    }

    // Тикер времени записи для кнопки и подсказки.
    LaunchedEffect(recording) {
        while (recording) {
            delay(RECORDING_TICK_MS)
            recordingElapsedMs += RECORDING_TICK_MS
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
            ) {
                Text(
                    text = "Комната",
                    style = LocalSpiderTypography.current.headline,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = onOpenMembers) {
                    Text(text = "Участники")
                }
            }

            // Индикация соединения и транспорта для комнаты; офлайн — явным чипом-предупреждением.
            val (connTone, connChipText) = connectionChipState(connection)
            SpiderStatusChip(
                tone = connTone,
                icon = if (connTone == StatusTone.Warning) "⚠" else "◉",
                text = connChipText
            )
            Text(
                text = peerStatusText(connection) + " • " + dmStatusText(connection) +
                    " • " + channelStatusText(connection, roomIdHex),
                style = LocalSpiderTypography.current.label
            )

            // Операции связки устройств (C2/F-z53): принятые грант и ответ ядра
            // отдаёт меткой состояния канала — показываем обмен в диалоге комнаты.
            val deviceLinkNotices by controller.deviceLinkNotices.collectAsState()
            val roomDeviceLinkNotices = remember(deviceLinkNotices, roomIdHex) {
                deviceLinkNotices.filter { it.roomIdHex == roomIdHex }
            }
            roomDeviceLinkNotices.forEach { notice ->
                Text(
                    text = deviceLinkCaption(notice),
                    style = LocalSpiderTypography.current.label,
                    color = LocalSpiderColors.current.primary
                )
            }

            // Отказы приёма конвертов ядром (C7): причина по коду типа называется
            // прямо в диалоге — молчаливой пори записи нет.
            val envelopeRejections by controller.envelopeRejections.collectAsState()
            val roomRejections = remember(envelopeRejections, roomIdHex) {
                envelopeRejections.filter {
                    it.roomIdHex == roomIdHex || it.roomIdHex.isEmpty()
                }
            }
            roomRejections.forEach { notice ->
                Text(
                    text = envelopeRejectionCaption(notice.rejection),
                    style = LocalSpiderTypography.current.label,
                    color = LocalSpiderColors.current.error,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Звонок (Ф5): сигналинг C3 0x09 + медиа-путь (PCM 16 кГц через ядро).
            // Панель показывает фазу сессии; звук идёт отдельным потоком кадров.
            // Состояние — из домена (CallUiStateDeriver), платформенного кода нет.
            val callSessions by controller.callSessions.collectAsState()
            val callSignals by controller.callSignals.collectAsState()
            val callState = remember(callSessions, callSignals, roomIdHex, refreshToken) {
                controller.activeCallState(roomIdHex)
            }
            val pendingOffer = remember(callSignals, roomIdHex) {
                controller.pendingIncomingOffer(roomIdHex)
            }
            val callStateText = remember(callSignals, roomIdHex) {
                controller.callStateText(roomIdHex)
            }
            if (callStateText.isNotEmpty()) {
                Text(
                    text = callStateText,
                    style = LocalSpiderTypography.current.label,
                    color = LocalSpiderColors.current.onSurfaceVariant
                )
            }
            if (callState.isActive) {
                ActiveCallPanel(
                    state = callState,
                    onAccept = {
                        val offer = pendingOffer ?: return@ActiveCallPanel
                        when (val result = controller.answerCall(roomIdHex, offer.op.sessionIdHex)) {
                            is SendStatus.Queued -> {
                                status = "ответ передан ядру (outbox #" + result.outboxId + ")"
                                statusIsError = false
                            }
                            is SendStatus.Failed -> {
                                status = "не отправлено: " + result.message
                                statusIsError = true
                            }
                        }
                    },
                    onDecline = {
                        pendingOffer?.let { controller.declineCall(it.op.sessionIdHex, roomIdHex) }
                    },
                    onEnd = {
                        callState.sessionIdHex?.let { controller.endCallLocally(it, roomIdHex) }
                    },
                    nowMs = { System.currentTimeMillis() }
                )
            } else {
                Button(
                    onClick = {
                        when (val result = controller.startCall(roomIdHex)) {
                            is SendStatus.Queued -> {
                                status = "offer передан ядру (outbox #" + result.outboxId + ")"
                                statusIsError = false
                            }
                            is SendStatus.Failed -> {
                                status = "не отправлено: " + result.message
                                statusIsError = true
                            }
                        }
                    }
                ) {
                    Text(text = "Позвонить")
                }
            }

            if (messages.isEmpty() && systemEvents.isEmpty()) {
                EmptyStateText(text = "Сообщений пока нет — напишите первым")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
                ) {
                    items(
                        buildTimeline(messages, systemEvents, voiceMessages.toList()),
                        key = { item -> timelineItemKey(item) }
                    ) { item ->
                        when (item) {
                            is TimelineItem.Message -> {
                                // Пузырь сообщения: исходящее справа (primaryContainer),
                                // входящее слева (surfaceVariant); ширина не шире 80% экрана.
                                val outgoing = item.message.outgoing
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment =
                                        if (outgoing) Alignment.CenterEnd else Alignment.CenterStart
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(UiSpec.BubbleMaxWidthFraction),
                                        verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing),
                                        horizontalAlignment =
                                            if (outgoing) Alignment.End else Alignment.Start
                                    ) {
                                        // Время записи над пузырем: без него пузыри не читаются как переписка.
                                        Text(
                                            text = bubbleTimeText(item.message.timestampMs),
                                            style = LocalSpiderTypography.current.label,
                                            color = LocalSpiderColors.current.onSurfaceVariant
                                        )
                                        Surface(
                                            color =
                                                if (outgoing) LocalSpiderColors.current.primary
                                                else LocalSpiderColors.current.surfaceVariant,
                                            shape = LocalSpiderShapes.current.medium,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                text = item.message.text,
                                                color =
                                                    if (outgoing) LocalSpiderColors.current.onPrimary
                                                    else LocalSpiderColors.current.onSurfaceVariant,
                                                modifier = Modifier.padding(UiSpec.CardPadding)
                                            )
                                        }
                                        if (outgoing) {
                                            val delivery = item.message.delivery
                                            val statusText = when (delivery) {
                                                // Статуса ещё нет — запись ждёт подтверждения.
                                                null -> "ждёт доставки"
                                                MessageDelivery.Sent ->
                                                    if (item.message.sfWaiting) "ждёт офлайн-доставки" else "отправлено"
                                                is MessageDelivery.Delivered -> "доставлено"
                                                is MessageDelivery.Failed -> "ошибка: ${delivery.message}"
                                            }
                                            // Статус доставки: значок + подпись, цвет лишь подкрепляет.
                                            Text(
                                                text = deliveryStatusIcon(delivery, item.message.sfWaiting) +
                                                    " " + statusText,
                                                style = LocalSpiderTypography.current.label,
                                                color = when (delivery) {
                                                    is MessageDelivery.Failed ->
                                                        LocalSpiderColors.current.error
                                                    else ->
                                                        LocalSpiderColors.current.onSurfaceVariant
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            is TimelineItem.System -> Text(
                                text = "• " + systemEventCaption(item.event),
                                style = LocalSpiderTypography.current.label,
                                color = LocalSpiderColors.current.primary,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )
                            is TimelineItem.Voice -> Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.CenterEnd
                            ) {
                                VoiceMessageCard(
                                    message = item.message,
                                    onTogglePlayback = {
                                        val index = voiceMessages.indexOfFirst { it.id == item.message.id }
                                        if (index < 0) return@VoiceMessageCard

                                        if (playingVoiceId == item.message.id) {
                                            // Пауза: позиция сохраняется для resume.
                                            playbackStore.savePosition(
                                                item.message.id,
                                                player.currentPositionMs().toLong(),
                                                item.message.durationMs
                                            )
                                            player.stop()
                                            voiceMessages[index] = voiceMessages[index].copy(
                                                state = VoiceMessageState.PLAYED
                                            )
                                            playingVoiceId = null
                                            return@VoiceMessageCard
                                        }

                                        val previousIndex = voiceMessages.indexOfFirst {
                                            it.id == playingVoiceId
                                        }
                                        if (previousIndex >= 0) {
                                            voiceMessages[previousIndex] = voiceMessages[previousIndex].copy(
                                                state = VoiceMessageState.PLAYED
                                            )
                                        }

                                        // Resume с сохранённой позиции (0 — с начала).
                                        val resumeAtMs = playbackStore.positionOf(item.message.id)?.toInt() ?: 0
                                        if (player.play(item.message.path, resumeAtMs)) {
                                            voiceMessages[index] = voiceMessages[index].copy(
                                                state = VoiceMessageState.PLAYING
                                            )
                                            playingVoiceId = item.message.id
                                        } else {
                                            voiceMessages[index] = voiceMessages[index].copy(
                                                state = VoiceMessageState.PLAYBACK_FAILED
                                            )
                                            playingVoiceId = null
                                            status = "не удалось воспроизвести голосовое сообщение"
                                            statusIsError = true
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Карточка вложения: имя, размер, прогресс заглушки, затем отправка/отмена.
            transfer?.let { transfer ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(UiSpec.CardPadding),
                        verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
                        ) {
                            Text(
                                text = "${attachment?.name ?: transfer.name} · " +
                                    formatBytes(transfer.sizeBytes),
                                maxLines = 1,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "${transfer.percent}%",
                                style = LocalSpiderTypography.current.label
                            )
                        }
                        LinearProgressIndicator(
                            progress = { transfer.progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        when (transfer.state) {
                            TransferState.IN_PROGRESS -> Unit
                            TransferState.DONE -> Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
                            ) {
                                Button(onClick = onAttachmentSend) {
                                    Text(text = "Отправить")
                                }
                                Button(onClick = onAttachmentCancel) {
                                    Text(text = "Отмена")
                                }
                            }
                        }
                    }
                }
            }

            if (attachmentStatus.isNotEmpty()) {
                StatusText(text = attachmentStatus, isError = attachmentStatus.contains("не доставлено") || attachmentStatus.contains("ошибка"))
            }

            // Запись голосового сообщения: разрешение микрофона, запись/стоп, таймер.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
            ) {
                val microphoneGranted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                Button(
                    enabled = microphoneGranted,
                    onClick = {
                        if (!microphoneGranted) {
                            onRequestRecordAudio()
                        } else if (recording) {
                            val recorded = recorder.stop()
                            recording = false
                            recordingElapsedMs = 0L
                            if (recorded == null) {
                                status = "запись пустая, микрофон недоступен"
                                statusIsError = true
                            } else {
                                val message = VoiceMessage(
                                    id = UUID.randomUUID().toString(),
                                    roomIdHex = roomIdHex,
                                    path = recorded.path,
                                    durationMs = recorded.durationMs,
                                    sizeBytes = recorded.sizeBytes,
                                    timestampMs = System.currentTimeMillis()
                                )
                                val saved = controller.saveVoiceMessage(message)
                                if (saved == null) {
                                    java.io.File(recorded.path).delete()
                                    status = "не удалось сохранить голосовое сообщение"
                                    statusIsError = true
                                } else {
                                    voiceMessages.add(saved)
                                    status = "голосовое сохранено · " + formatDuration(saved.durationMs)
                                    statusIsError = false
                                }
                            }
                        } else {
                            recordingElapsedMs = 0L
                            recording = recorder.start()
                            if (!recording) {
                                status = "микрофон недоступен"
                                statusIsError = true
                            }
                        }
                    }
                ) {
                    Text(text = if (recording) "Стоп" else "Записать")
                }
                if (recording) {
                    Text(
                        text = formatDuration(recordingElapsedMs),
                        style = LocalSpiderTypography.current.label,
                        color = LocalSpiderColors.current.primary
                    )
                }
                if (!microphoneGranted) {
                    // Отказ разрешения — значком и текстом: не только красным цветом.
                    Text(
                        text = "⚠ разрешение микрофона не получено",
                        style = LocalSpiderTypography.current.label,
                        color = LocalSpiderColors.current.error
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(text = "Сообщение") },
                    // Enter (keyevent 66) — отправить сообщение из диалога (gate: adb input + Enter).
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions {
                        sendInput()
                    },
                    modifier = Modifier.weight(1f)
                    .focusRequester(focusRequester)
                )
                Button(
                    enabled = input.isNotBlank(),
                    onClick = { sendInput() }
                ) {
                    Text(text = "Отправить")
                }
                Button(onClick = onAttachFile) {
                    Text(text = "Вложение")
                }
            }

            if (status.isNotEmpty()) {
                StatusText(text = status, isError = statusIsError)
            }

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}

// Подпись принятой операции связки устройств для диалога (C2/F-z53).
fun deviceLinkCaption(notice: DeviceLinkNotice): String = when (notice.kind) {
    DeviceLinkKind.GRANT -> "Связка устройств: получен грант привязки нового устройства"
    DeviceLinkKind.REPLY -> "Связка устройств: получен запечатанный ответ сопряжения"
}

// Шаг таймера времени записи, мс.
private const val RECORDING_TICK_MS = 200L

// Сколько ждать установления DM-сессии перед автоотправкой из intent-extra (мс).
// Замер гейта Ф3: announce ~2 с, поиск и подключение desktop ~20-25 с от старта —
// 15 с не хватало, первый конверт уходил без сессии и падал NoRoute, seq жегся
// впустую. 30 с покрывают типичную установку сессии и остаются в пределах окна
// приёма гейта (60 с): при полном отсутствии сессии отправка всё равно уйдёт.
private const val AUTO_SEND_WAIT_MS: Long = 30000
