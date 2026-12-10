package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

// QR из текста: BitMatrix или null, если текст не кодируется.
fun qrBitMatrix(text: String, sizePx: Int): com.google.zxing.common.BitMatrix? =
    runCatching {
        QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            sizePx,
            sizePx,
            mapOf(EncodeHintType.MARGIN to 1)
        )
    }.getOrNull()

// Отрисовка QR на Canvas: по прямоугольнику на модуль матрицы.
// Цвет модулей — из темы (onSurface), чтобы QR сохранял контраст в любой схеме.
@Composable
fun QrImage(matrix: com.google.zxing.common.BitMatrix, modifier: Modifier) {
    // Цвет вне drawRect-ламбды: она не @Composable.
    val moduleColor = LocalSpiderColors.current.onSurface
    Canvas(modifier = modifier) {
        val cell = size.minDimension / matrix.width.toFloat()
        for (x in 0 until matrix.width) {
            for (y in 0 until matrix.height) {
                if (matrix.get(x, y)) {
                    drawRect(
                        color = moduleColor,
                        topLeft = androidx.compose.ui.geometry.Offset(
                            x * cell,
                            y * cell
                        ),
                        size = androidx.compose.ui.geometry.Size(cell, cell)
                    )
                }
            }
        }
    }
}