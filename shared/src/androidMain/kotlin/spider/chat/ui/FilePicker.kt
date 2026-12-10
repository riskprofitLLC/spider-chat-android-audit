package spider.chat.ui

// Заглушка реализации FilePicker для Android.
// Реальную реализацию (ACTION_OPEN_DOCUMENT) подготовит A4 в своей зоне.
actual class FilePicker {
    actual fun pick(): PickedFile? = null
}
