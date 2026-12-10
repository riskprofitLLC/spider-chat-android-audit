package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import spider.chat.domain.EnvelopeType
import spider.chat.domain.ModerationAction
import spider.chat.domain.RoleAuthorization
import spider.chat.domain.RoleOp
import spider.chat.domain.RoomRole
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.RoomState
import spider.chat.domain.SendStatus

// Действия экрана берутся из единой таблицы (ModerationActionTable): подпись, эффект и
// отмена описаны один раз, кнопки не могут расходиться с таблицей.
private val MUTE_10M = ModerationAction.Mute(ModerationActionTable.MUTE_10_MIN_MS)
private val UNMUTE = ModerationAction.Mute(0)
private val KICK = ModerationAction.Kick(reason = null)
private val BAN = ModerationAction.Ban(untilMs = null, reason = null)
private val PIN = ModerationAction.Pin("00".repeat(32), 0L)

// Экран действий модерации: каждое действие — реальный конверт нужного типа C3,
// отправка только через RoomController.moderate (единственная точка предохранителей).
@Composable
fun ModerationScreen(
    controller: RoomController,
    state: RoomState,
    targetKeyHex: String,
    onApplyState: (RoomState) -> Unit,
    // Сброс кэша состояния комнаты: после эха операции MainActivity пересчитывает
    // состояние через RoomEngine из записей хранилища (muted/banned приходят из движка).
    onInvalidateState: () -> Unit,
    onBack: () -> Unit
) {
    var status by remember { mutableStateOf("") }
    // Признак ошибки для статусной строки (красный текст).
    var statusIsError by remember { mutableStateOf(false) }

    // Своя роль и права по общей матрице RoleAuthorization (домен — источник вердиктов):
    // экран честно различает модератора и обычного участника вместо молчаливой отправки.
    val actorRole = state.effectiveRoles()[controller.authorKeyHex]
    val canModerate = RoleAuthorization.canModerate(actorRole)
    val canAssignRole =
        RoleAuthorization.canChangeRole(actorRole, state.effectiveRoles().isNotEmpty())

    // Сырой конверт кодек — только для операций без предохранителя модерации:
    // роль (0x06), join/leave. Действия модерации сюда не заходят.
    val sendRaw: (Int, ByteArray) -> Unit = { type, payload ->
        when (
            val result =
                controller.sendModerationEnvelope(state.roomIdHex, type, payload)
        ) {
            is SendStatus.Queued -> {
                status = "в очереди, outbox #" + result.outboxId
                statusIsError = false
            }
            is SendStatus.Failed -> {
                status = "не доставлено: " + result.message
                statusIsError = true
            }
        }
        onInvalidateState()
    }

    // Назначение роли — запись 0x06 role.
    val roleAction: (RoomRole) -> Unit = { role ->
        // Нет права — текстовая причина ДО отправки, конверт не уходит в outbox.
        val refusal = roleChangeRefusalReason(state, controller.authorKeyHex)
        if (refusal != null) {
            status = refusal
            statusIsError = true
        } else {
            val payload = RoomOpsCodec.encodeRole(RoleOp(targetKeyHex, role))
            sendRaw(EnvelopeType.ROLE.code, payload)
            // Оптимистичное отражение состояния до появления apply-движка в shared.
            val updatedRoles = state.roles.toMutableMap()
            updatedRoles[targetKeyHex] = role
            onApplyState(state.copy(roles = updatedRoles))
        }
    }

    // Модерация участника — реальные операции C3 (0x11–0x13, 0x15), не room_meta-флаги.
    // Отправка ТОЛЬКО через controller.moderate: там предохранитель «нельзя применить
    // операцию к себе» и проверка ключа цели. Прежний путь (собрать конверт самому и
    // уйти в sendModerationEnvelope) обходил guard — закрыто.
    val moderationAction: (ModerationAction) -> Unit = { action ->
        // Нет права — честный отказ с причиной; иначе операция ушла бы в outbox и молча
        // выпала бы на apply у всех устройств (RoomEngine игнорирует без роли).
        val refusal = moderationRefusalReason(state, controller.authorKeyHex)
        if (refusal != null) {
            status = refusal
            statusIsError = true
        } else {
            when (val result = controller.moderate(state.roomIdHex, action, targetKeyHex)) {
                is SendStatus.Queued -> {
                    status =
                        ModerationActionTable.labelOf(action) +
                            ": в очереди, outbox #" + result.outboxId
                    statusIsError = false
                }
                is SendStatus.Failed -> {
                    status =
                        ModerationActionTable.labelOf(action) +
                            ": не доставлено: " + result.message
                    statusIsError = true
                }
            }
            onInvalidateState()
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Модерация", style = LocalSpiderTypography.current.headline)
            Text(
                text = "Участник " + targetKeyHex.take(8),
                style = LocalSpiderTypography.current.monospace
            )
            // Своя роль видна явно: участник сразу понимает объём своих прав.
            Text(
                text = "Ваша роль: " + (actorRole?.wireName ?: "участник"),
                style = LocalSpiderTypography.current.label
            )
            if (!canModerate || !canAssignRole) {
                Text(
                    text =
                        if (!canModerate && !canAssignRole)
                            "Модерация и назначение ролей — только owner/admin/moderator."
                        else if (!canModerate)
                            "Модерация участников — только owner/admin/moderator."
                        else "Назначение ролей — только owner/admin/moderator.",
                    style = LocalSpiderTypography.current.label
                )
            }

            Text(text = "Назначить роль", style = LocalSpiderTypography.current.title)
            // Ряд ролей скроллится горизонтально: 4 кнопки не влезают в узкий экран.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
            ) {
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { roleAction(RoomRole.OWNER) }
                ) {
                    Text(text = "owner")
                }
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { roleAction(RoomRole.ADMIN) }
                ) {
                    Text(text = "admin")
                }
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { roleAction(RoomRole.MODERATOR) }
                ) {
                    Text(text = "moderator")
                }
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { roleAction(RoomRole.MEMBER) }
                ) {
                    Text(text = "member")
                }
            }

            Text(text = "Модерация участника", style = LocalSpiderTypography.current.title)
            // Подписи кнопок — из единой таблицы действий: экран и таблица не расходятся.
            Row(horizontalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)) {
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { moderationAction(MUTE_10M) }
                ) {
                    Text(text = ModerationActionTable.labelOf(MUTE_10M))
                }
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { moderationAction(UNMUTE) }
                ) {
                    Text(text = ModerationActionTable.labelOf(UNMUTE))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)) {
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { moderationAction(KICK) }
                ) {
                    Text(text = ModerationActionTable.labelOf(KICK))
                }
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = { moderationAction(BAN) }
                ) {
                    Text(text = ModerationActionTable.labelOf(BAN))
                }
            }

            // pin (C3 v2.2, 0x15): закрепляет последнее сообщение участника в
            // комнате — цель pin это сообщение (автор + seq), а не участник.
            Row(horizontalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)) {
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = {
                        val last = controller.messages(state.roomIdHex)
                            .lastOrNull { it.authorKeyHex.equals(targetKeyHex, ignoreCase = true) }
                        if (last == null) {
                            status = "у участника нет сообщений для закрепления"
                            statusIsError = true
                        } else {
                            moderationAction(ModerationAction.Pin(last.authorKeyHex, last.seq))
                        }
                    }
                ) {
                    Text(text = ModerationActionTable.labelOf(PIN))
                }
            }

            if (status.isNotEmpty()) {
                StatusText(text = status, isError = statusIsError)
            }

            Text(
                text =
                    "Операции уходят конвертами C3 0x11–0x13 и 0x15 (pin); состояние " +
                        "комнаты (muted/banned/pinned) пересчитывает RoomEngine после эха записи.",
                style = LocalSpiderTypography.current.label,
                modifier = Modifier.fillMaxWidth()
            )

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}

// Причина отказа в модерации участника по матрице RoleAuthorization (домен —
// единственный источник вердиктов): null — операция разрешена. Не-модератор
// получает текстовую причину ДО отправки, а не молчаный no-op конверта, который
// RoomEngine отбросит на всех устройствах.
fun moderationRefusalReason(state: RoomState, actorKeyHex: String): String? {
    val role = state.effectiveRoles()[actorKeyHex]
    return if (RoleAuthorization.canModerate(role)) null
    else "нет прав на модерацию: нужна роль owner/admin/moderator"
}

// Причина отказа в назначении роли по той же матрице: bootstrap комнаты (ролей ещё
// нет) разрешён любому, далее — только модератору. null — операция разрешена.
fun roleChangeRefusalReason(state: RoomState, actorKeyHex: String): String? {
    val role = state.effectiveRoles()[actorKeyHex]
    val rolesAssigned = state.effectiveRoles().isNotEmpty()
    return if (RoleAuthorization.canChangeRole(role, rolesAssigned)) null
    else "нет прав назначать роли: нужна роль owner/admin/moderator"
}
