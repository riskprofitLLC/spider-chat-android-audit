package spider.chat.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderShapes
import spider.chat.ui.theme.LocalSpiderSpacing
import spider.chat.ui.theme.LocalSpiderTypography

// Тон чипа статуса: смысл дублируется иконкой и текстом, цвет — не единственный носитель.
enum class StatusTone { Neutral, Info, Success, Warning, Error }

// Чип/бейдж статуса: иконка + текст + цвет тона. Touch-цель >= 32.dp по высоте.
@Composable
fun SpiderStatusChip(
    tone: StatusTone,
    icon: String,
    text: String,
    modifier: Modifier = Modifier
) {
    val colors = LocalSpiderColors.current
    val spacing = LocalSpiderSpacing.current
    val typo = LocalSpiderTypography.current
    val (container, content) = when (tone) {
        StatusTone.Neutral -> colors.surfaceVariant to colors.onSurfaceVariant
        StatusTone.Info -> colors.primary to colors.onPrimary
        StatusTone.Success -> colors.success to colors.onSuccess
        StatusTone.Warning -> colors.warning to colors.onWarning
        StatusTone.Error -> colors.error to colors.onError
    }
    Surface(
        modifier = modifier.heightIn(min = 32.dp),
        shape = LocalSpiderShapes.current.pill,
        color = container,
        contentColor = content
    ) {
        Row(
            modifier = Modifier.padding(horizontal = spacing.medium, vertical = spacing.xSmall),
            horizontalArrangement = Arrangement.spacedBy(spacing.xSmall),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = icon, style = typo.label, color = content)
            Text(text = text, style = typo.label, color = content)
        }
    }
}
