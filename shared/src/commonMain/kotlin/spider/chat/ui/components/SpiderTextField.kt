package spider.chat.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import spider.chat.ui.theme.LocalSpiderColors
import spider.chat.ui.theme.LocalSpiderTypography

// Поле ввода продукта: label, placeholder, текст ошибки, моноширинный режим
// для ключей и адресов. Ошибка показывается текстом, а не только цветом.
@Composable
fun SpiderTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    error: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    monospace: Boolean = false
) {
    val colors = LocalSpiderColors.current
    val typo = LocalSpiderTypography.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(text = label, style = typo.label) },
        placeholder = {
            if (placeholder.isNotEmpty()) {
                Text(text = placeholder, style = typo.body)
            }
        },
        supportingText = {
            if (error != null) {
                Text(text = error, style = typo.label, color = colors.error)
            }
        },
        isError = error != null,
        enabled = enabled,
        singleLine = singleLine,
        textStyle = if (monospace) typo.monospace else typo.body,
        shape = spider.chat.ui.theme.LocalSpiderShapes.current.medium,
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = colors.primary,
            unfocusedIndicatorColor = colors.outline,
            errorIndicatorColor = colors.error,
            errorLabelColor = colors.error,
            errorSupportingTextColor = colors.error
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    )
}
