package spider.chat.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderShapes
import spider.chat.ui.theme.LocalSpiderSpacing
import spider.chat.ui.theme.LocalSpiderTypography

// Баннер причины поверх контента (например, «офлайн: сообщения уйдут позже»).
// Причина всегда текстовая, цвет лишь подкрепляет тон.
@Composable
fun SpiderBanner(
    tone: StatusTone,
    icon: String,
    title: String,
    message: String = "",
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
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
        modifier = modifier.fillMaxWidth(),
        shape = LocalSpiderShapes.current.medium,
        color = container,
        contentColor = content
    ) {
        Row(
            modifier = Modifier.padding(spacing.medium),
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = icon, style = typo.title, color = content)
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = typo.title, color = content)
                if (message.isNotEmpty()) {
                    Text(text = message, style = typo.body, color = content)
                }
            }
            if (actionText != null && onAction != null) {
                SpiderButton(
                    text = actionText,
                    onClick = onAction,
                    variant = SpiderButtonVariant.Text
                )
            }
        }
    }
}
