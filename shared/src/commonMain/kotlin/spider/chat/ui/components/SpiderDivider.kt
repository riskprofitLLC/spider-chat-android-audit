package spider.chat.ui.components

import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import spider.chat.ui.theme.LocalSpiderColors

// Разделитель по токену outline.
@Composable
fun SpiderDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 1.dp,
        color = LocalSpiderColors.current.outline
    )
}
