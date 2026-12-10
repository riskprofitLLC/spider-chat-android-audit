package spider.chat.ui.components

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderTypography

// Варианты кнопки: основной, вторичный, деструктивный, текстовый.
enum class SpiderButtonVariant { Primary, Secondary, Destructive, Text }

// Кнопка продукта: все состояния (enabled/disabled/loading), touch-цель >= 48.dp.
// В состоянии loading кнопка заблокирована и показывает индикатор вместо текста.
@Composable
fun SpiderButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: SpiderButtonVariant = SpiderButtonVariant.Primary,
    enabled: Boolean = true,
    loading: Boolean = false
) {
    val colors = LocalSpiderColors.current
    val typo = LocalSpiderTypography.current
    val colorsForVariant = when (variant) {
        SpiderButtonVariant.Primary -> ButtonDefaults.buttonColors(
            containerColor = colors.primary,
            contentColor = colors.onPrimary
        )
        SpiderButtonVariant.Secondary -> ButtonDefaults.outlinedButtonColors(
            contentColor = colors.primary
        )
        SpiderButtonVariant.Destructive -> ButtonDefaults.buttonColors(
            containerColor = colors.error,
            contentColor = colors.onError
        )
        SpiderButtonVariant.Text -> ButtonDefaults.textButtonColors(
            contentColor = colors.primary
        )
    }
    val clickable = enabled && !loading
    val buttonModifier = modifier.heightIn(min = 48.dp)
    when (variant) {
        SpiderButtonVariant.Primary, SpiderButtonVariant.Destructive -> Button(
            onClick = onClick,
            enabled = clickable,
            colors = colorsForVariant,
            modifier = buttonModifier
        ) { ButtonContent(text, loading, colors.onPrimary.takeIf { variant == SpiderButtonVariant.Primary } ?: colors.onError) }
        SpiderButtonVariant.Secondary -> OutlinedButton(
            onClick = onClick,
            enabled = clickable,
            colors = colorsForVariant,
            modifier = buttonModifier
        ) { ButtonContent(text, loading, colors.primary) }
        SpiderButtonVariant.Text -> TextButton(
            onClick = onClick,
            enabled = clickable,
            colors = colorsForVariant,
            modifier = buttonModifier
        ) { ButtonContent(text, loading, colors.primary) }
    }
}

@Composable
private fun ButtonContent(text: String, loading: Boolean, contentColor: Color) {
    if (loading) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            color = contentColor,
            strokeWidth = 2.dp
        )
    } else {
        Text(text = text, style = LocalSpiderTypography.current.label)
    }
}
