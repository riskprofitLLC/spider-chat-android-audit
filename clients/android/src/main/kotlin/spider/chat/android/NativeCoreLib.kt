package spider.chat.android

// Путь к нативному ядру для uniffi-биндингов: jniLibs кладёт libspider_core.so в APK,
// система извлекает её в нативную директорию приложения, и JNA находит её по
// bare-имени. Полный путь с разделителем ломает JNA («Directory separator should not
// appear in library name»), а дефолт биндингов — хостовый target/debug, которого на
// устройстве нет: без этого свойства холодный старт из сервиса падал с
// UnsatisfiedLinkError.
object NativeCoreLib {

    const val LIBRARY_NAME = "spider_core"

    // Идемпотентно и без перезаписи: явно заданное значение (например, тестами) сохраняется.
    fun ensureLibraryName() {
        if (System.getProperty(PROPERTY) == null) {
            System.setProperty(PROPERTY, LIBRARY_NAME)
        }
    }

    const val PROPERTY = "spider.core.lib"
}