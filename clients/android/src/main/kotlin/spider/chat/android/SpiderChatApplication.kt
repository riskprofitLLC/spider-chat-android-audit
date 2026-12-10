package spider.chat.android

import android.app.Application
import android.os.Process

// Точка входа процесса для любого компонента: Activity, foreground-сервис swarm,
// watchdog и BOOT_COMPLETED-receiver (F-17). Свойство пути к нативному ядру должно
// быть выставлено до создания UniffiCoreGateway независимо от того, чем поднят
// процесс — раньше это делалось только в MainActivity.onCreate, и холодный старт
// из сервиса падал с UnsatisfiedLinkError.
class SpiderChatApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // Безусловный маркер старта процесса: в дампах сценариев пустой logcat был
        // неотличим от «клиент молчит» — на самом деле процесс мог не подняться
        // вовсе (эмулятор убит на ходу). Одна строка разделяет два разных провала.
        android.util.Log.d(
            "spider-chat",
            "app start pid=" + Process.myPid() + " process=" + getProcessName()
        )
        NativeCoreLib.ensureLibraryName()
    }
}