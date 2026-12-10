package spider.chat.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import spider.chat.domain.MediaStatus
import spider.chat.domain.MessageDelivery
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderSpacing
import spider.chat.ui.theme.LocalSpiderTypography

// Тонкая прослойка над токенами дизайн-системы из shared (LocalSpider*):
// собственных значений здесь нет, только маппинг на роли общих токенов.
// Экранам запрещены сырые hex/dp — только эти геттеры и LocalSpider* напрямую.
object UiSpec {
    val ScreenPadding: Dp @Composable get() = LocalSpiderSpacing.current.large
    val SectionSpacing: Dp @Composable get() = LocalSpiderSpacing.current.small
    val ItemSpacing: Dp @Composable get() = LocalSpiderSpacing.current.xSmall
    val CardPadding: Dp @Composable get() = LocalSpiderSpacing.current.medium
    // Минимальная высота интерактивного элемента (touch-цель 48dp): в shared токена нет.
    val MinTouchTarget = 48.dp
    // Максимальная ширина пузыря сообщения диалога от ширины экрана.
    const val BubbleMaxWidthFraction = 0.8f
}

// Текст бейджа непрочитанных: выше 99 — «99+», чтобы бейдж не разъезжал.
fun unreadBadgeText(count: Int): String =
    if (count > 99) "99+" else count.toString()

// Время записи в пузыре диалога (HH:mm): зона передаётся явно, поэтому хостовый
// тест считает метку без зависимости от часов машины.
fun bubbleTimeText(timestampMs: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
    val at = java.time.Instant.ofEpochMilli(timestampMs).atZone(zone)
    return "%02d:%02d".format(at.hour, at.minute)
}

// Значок статуса доставки исходящего: смысл несут значок и подпись, цвет лишь тон.
fun deliveryStatusIcon(delivery: MessageDelivery?, sfWaiting: Boolean): String =
    when {
        delivery is MessageDelivery.Failed -> "✕"
        delivery is MessageDelivery.Delivered -> "✓✓"
        // Статуса ещё нет или ждём офлайн-доставку — ещё не доставлено.
        sfWaiting || delivery == null -> "⏳"
        else -> "✓"
    }

// Статус передачи — ошибочный (красный в UI); FAILED не должен быть немым.
fun transferStatusIsError(status: MediaStatus): Boolean = status == MediaStatus.FAILED

// Строка статуса внизу экрана: ошибка — ролью error плюс значок "!", остальное —
// приглушённо. Ошибка не должна читаться только цветом (смысл дублирует значок).
@Composable
fun StatusText(text: String, isError: Boolean = false, modifier: Modifier = Modifier) {
    val colors = LocalSpiderColors.current
    Text(
        text = if (isError) "! $text" else text,
        style = LocalSpiderTypography.current.label,
        color = if (isError) colors.error else colors.onSurfaceVariant,
        modifier = modifier
    )
}

// Пустое состояние списка: по центру, приглушённым цветом, с отступом сверху.
@Composable
fun EmptyStateText(text: String, modifier: Modifier = Modifier) {
    val spacing = LocalSpiderSpacing.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = spacing.small),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(spacing.xSmall)
    ) {
        Text(
            text = text,
            style = LocalSpiderTypography.current.body,
            color = LocalSpiderColors.current.onSurfaceVariant
        )
    }
}
