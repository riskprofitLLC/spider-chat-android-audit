package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import spider.chat.domain.EnvelopeType
import spider.chat.domain.JoinOp
import spider.chat.domain.LeaveOp
import spider.chat.domain.MemberInfo
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.RoomRole
import spider.chat.domain.RoomState
import spider.chat.domain.SendStatus

// Высота блока системных событий: не на сетке отступов shared — локальная константа.
private val SYSTEM_EVENTS_MAX_HEIGHT = 160.dp

// Экран участников комнаты: состояние RoomState материализуется RoomEngine из
// записей хранилища (MainActivity подаёт реальное состояние вместо мока);
// тап по участнику открывает экран действий модерации.
@Composable
fun MembersScreen(
    controller: RoomController,
    state: RoomState,
    onModerateMember: (String) -> Unit,
    onBack: () -> Unit
) {
    var status by remember { mutableStateOf("") }
    // Признак ошибки для статусной строки (красный текст).
    var statusIsError by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Участники", style = LocalSpiderTypography.current.headline)

            // Групповая эпоха/rekey из shared-модели (GroupEpochState): только
            // member-visible последствия — поколение и кто может читать сейчас.
            val epochView = controller.groupEpochView(state.roomIdHex)
            Text(
                text = "Эпоха: " + groupEpochLabel(epochView, controller.authorKeyHex),
                style = LocalSpiderTypography.current.label,
                color = LocalSpiderColors.current.onSurfaceVariant
            )

            if (state.members.isEmpty()) {
                EmptyStateText(text = "Участников пока нет")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
                ) {
                    items(state.members.keys.toList(), key = { it }) { key ->
                        val role = state.effectiveRoles()[key] ?: RoomRole.MEMBER
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onModerateMember(key) }
                        ) {
                            Row(
                                modifier = Modifier.padding(UiSpec.CardPadding),
                                horizontalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
                            ) {
                                Text(text = key.take(8), modifier = Modifier.weight(1f))
                                Text(
                                    text = role.wireName,
                                    color = LocalSpiderColors.current.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Локальные операции комнаты через кодек (room-state-spec §5):
            // join — конверт 0x04 с ключом устройства, leave — конверт 0x05 с причиной.
            Row(horizontalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)) {
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = {
                        val payload = RoomOpsCodec.encodeJoin(JoinOp(controller.authorKeyHex))
                        when (val result = controller.sendModerationEnvelope(
                            state.roomIdHex,
                            EnvelopeType.JOIN.code,
                            payload
                        )) {
                            is SendStatus.Queued -> {
                                status = "join: в очереди, outbox #" + result.outboxId
                                statusIsError = false
                            }
                            is SendStatus.Failed -> {
                                status = "join: не доставлено: " + result.message
                                statusIsError = true
                            }
                        }
                    }
                ) {
                    Text(text = "Войти")
                }
                Button(
                    modifier = Modifier.heightIn(min = UiSpec.MinTouchTarget),
                    onClick = {
                        val payload = RoomOpsCodec.encodeLeave(LeaveOp("пользователь покидает комнату"))
                        when (val result = controller.sendModerationEnvelope(
                            state.roomIdHex,
                            EnvelopeType.LEAVE.code,
                            payload
                        )) {
                            is SendStatus.Queued -> {
                                status = "leave: в очереди, outbox #" + result.outboxId
                                statusIsError = false
                            }
                            is SendStatus.Failed -> {
                                status = "leave: не доставлено: " + result.message
                                statusIsError = true
                            }
                        }
                    }
                ) {
                    Text(text = "Покинуть")
                }
            }

            Text(text = "Системные сообщения", style = LocalSpiderTypography.current.title)
            // Системные события — второстепенный блок: фиксированная высота,
            // чтобы список участников не делил с ним экран пополам.
            val events = systemEventsOf(state)
            if (events.isEmpty()) {
                EmptyStateText(text = "Системных событий пока нет")
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = SYSTEM_EVENTS_MAX_HEIGHT),
                    verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
                ) {
                    items(
                        events,
                        key = { it.kind.toString() + ":" + it.targetKeyHex }
                    ) { event ->
                        Text(
                            text = "• " + systemEventCaption(event),
                            style = LocalSpiderTypography.current.label,
                            color = LocalSpiderColors.current.onSurfaceVariant
                        )
                    }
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
