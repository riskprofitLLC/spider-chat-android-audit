package spider.chat.ui.components

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderShapes

// Карточка продукта: единые цвета поверхности и радиус из токенов.
@Composable
fun SpiderCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalSpiderColors.current
    ElevatedCard(
        modifier = modifier,
        shape = LocalSpiderShapes.current.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = colors.surfaceVariant,
            contentColor = colors.onSurfaceVariant
        ),
        content = content
    )
}
