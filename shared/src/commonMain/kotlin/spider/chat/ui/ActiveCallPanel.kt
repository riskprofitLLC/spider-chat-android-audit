package spider.chat.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.delay
import spider.chat.domain.CallUiPhase
import spider.chat.domain.CallUiState
import spider.chat.domain.formatCallDuration
import spider.chat.ui.components.SpiderButton
import spider.chat.ui.components.SpiderButtonVariant
import spider.chat.ui.components.SpiderCard
import spider.chat.ui.components.SpiderStatusChip
import spider.chat.ui.components.StatusTone
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderSpacing
import spider.chat.ui.theme.LocalSpiderTypography

// Панель звонка для диалога комнаты: входящий вызов (принять/отклонить),
// исходящий (ожидание ответа) и активный разговор с таймером и кнопкой завершения.
// Состояние приходит из домена (CallUiState), платформенного кода здесь нет.
@Composable
fun ActiveCallPanel(
    state: CallUiState,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onEnd: () -> Unit,
    // Источник времени — платформенный (System.currentTimeMillis); в commonMain его нет.
    nowMs: () -> Long,
    modifier: Modifier = Modifier
) {
    if (state.phase == CallUiPhase.IDLE) return
    val spacing = LocalSpiderSpacing.current
    val typo = LocalSpiderTypography.current
    val colors = LocalSpiderColors.current

    // Тикер таймера: раз в секунду пересчитываем длительность от startedAtMs.
    var now by remember(state.sessionIdHex, state.phase) { mutableLongStateOf(nowMs()) }
    LaunchedEffect(state.sessionIdHex, state.phase) {
        while (true) {
            delay(1000)
            now = nowMs()
        }
    }

    SpiderCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(spacing.medium),
            verticalArrangement = Arrangement.spacedBy(spacing.small)
        ) {
            when (state.phase) {
                CallUiPhase.INCOMING -> {
                    SpiderStatusChip(
                        tone = StatusTone.Info,
                        icon = "☎",
                        text = "Входящий вызов"
                    )
                    Text(
                        text = "Собеседник вызывает вас",
                        style = typo.body,
                        color = colors.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(spacing.small)
                    ) {
                        SpiderButton(
                            text = "Принять",
                            onClick = onAccept,
                            modifier = Modifier.weight(1f)
                        )
                        SpiderButton(
                            text = "Отклонить",
                            variant = SpiderButtonVariant.Destructive,
                            onClick = onDecline,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                CallUiPhase.OUTGOING -> {
                    SpiderStatusChip(
                        tone = StatusTone.Warning,
                        icon = "☎",
                        text = "Вызов…"
                    )
                    Text(
                        text = "Ожидание ответа собеседника",
                        style = typo.body,
                        color = colors.onSurfaceVariant
                    )
                    SpiderButton(
                        text = "Завершить",
                        variant = SpiderButtonVariant.Destructive,
                        onClick = onEnd,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                CallUiPhase.ACTIVE -> {
                    SpiderStatusChip(
                        tone = StatusTone.Success,
                        icon = "✓",
                        text = "Разговор"
                    )
                    Text(
                        text = formatCallDuration(now - state.startedAtMs),
                        style = typo.headline,
                        color = colors.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    SpiderButton(
                        text = "Завершить",
                        variant = SpiderButtonVariant.Destructive,
                        onClick = onEnd,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                CallUiPhase.IDLE -> Unit
            }
        }
    }
}
