package spider.chat.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import spider.chat.ui.components.SpiderButton
import spider.chat.ui.components.SpiderStatusChip
import spider.chat.ui.components.StatusTone
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderSpacing
import spider.chat.ui.theme.LocalSpiderTypography

// Явное состояние экрана. Молчаливой деградации нет: каждое из
// loading / empty / error / offline рендерится своим компонентом,
// error всегда несёт текстовую причину.
sealed interface ScreenState<out T> {
    data object Loading : ScreenState<Nothing>
    data class Empty(val title: String, val message: String = "") : ScreenState<Nothing>
    data class Error(val reason: String, val onRetry: (() -> Unit)? = null) : ScreenState<Nothing>
    data class Offline(val message: String = "Нет соединения", val onRetry: (() -> Unit)? = null) :
        ScreenState<Nothing>
    data class Content<T>(val data: T) : ScreenState<T>
}

// Рендер состояния экрана поверх произвольного контента.
@Composable
fun <T> StateScreen(
    state: ScreenState<T>,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit
) {
    when (state) {
        is ScreenState.Loading -> LoadingState(modifier = modifier)
        is ScreenState.Empty -> EmptyState(
            title = state.title,
            message = state.message,
            modifier = modifier
        )
        is ScreenState.Error -> ErrorState(
            reason = state.reason,
            onRetry = state.onRetry,
            modifier = modifier
        )
        is ScreenState.Offline -> ErrorState(
            reason = state.message,
            onRetry = state.onRetry,
            tone = StatusTone.Warning,
            icon = "⚠",
            modifier = modifier
        )
        is ScreenState.Content -> content(state.data)
    }
}

@Composable
fun LoadingState(modifier: Modifier = Modifier) {
    val spacing = LocalSpiderSpacing.current
    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(spacing.small)
    ) {
        CircularProgressIndicator()
        Text(
            text = "Загрузка…",
            style = LocalSpiderTypography.current.body,
            color = LocalSpiderColors.current.onSurfaceVariant
        )
    }
}

@Composable
fun EmptyState(
    title: String,
    message: String = "",
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpiderSpacing.current
    val typo = LocalSpiderTypography.current
    val colors = LocalSpiderColors.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(spacing.large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(spacing.small)
    ) {
        SpiderStatusChip(tone = StatusTone.Neutral, icon = "○", text = title)
        if (message.isNotEmpty()) {
            Text(
                text = message,
                style = typo.body,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
fun ErrorState(
    reason: String,
    onRetry: (() -> Unit)? = null,
    tone: StatusTone = StatusTone.Error,
    icon: String = "✕",
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpiderSpacing.current
    val typo = LocalSpiderTypography.current
    val colors = LocalSpiderColors.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(spacing.large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(spacing.small)
    ) {
        SpiderStatusChip(tone = tone, icon = icon, text = "Ошибка")
        Text(
            text = reason,
            style = typo.body,
            color = colors.onSurface
        )
        if (onRetry != null) {
            SpiderButton(text = "Повторить", onClick = onRetry)
        }
    }
}
