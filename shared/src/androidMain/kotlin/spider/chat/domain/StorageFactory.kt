package spider.chat.domain

import android.content.Context

// Android: фабрика хранилища поверх AndroidSqliteDriver (БД по имени в app-хранилище).
actual fun platformStorageFactory(context: Any?): StorageFactory {
    val ctx = context as? Context
        ?: throw IllegalArgumentException("Android: platformStorageFactory требует android.content.Context")
    return StorageFactory { name ->
        SqliteStorageRepository(androidSqlDriver(ctx, name)).apply {
            when (val result = open()) {
                is DomainResult.Success -> Unit
                is DomainResult.Error -> throw IllegalStateException("open хранилища: ${result.error}")
            }
        }
    }
}

// Android: create() принимает имя БД; запечатанный файл и plain-temp (name.plain) живут
// в databases dir — драйвер образа открывает ровно тот файл, куда SealedStorageRepository
// пишет расшифрованный образ (File(plainPath).name -> getDatabasePath).
actual fun platformSealedStorageFactory(gateway: CoreGateway, context: Any?): StorageFactory {
    val ctx = context as? Context
        ?: throw IllegalArgumentException("Android: platformSealedStorageFactory требует android.content.Context")
    return StorageFactory { name ->
        val sealedPath = ctx.getDatabasePath(name).absolutePath
        SealedStorageRepository(
            sealedPath,
            driverFactory = { plainPath -> androidSqlDriver(ctx, java.io.File(plainPath).name) },
            gateway
        ).apply {
            when (val result = open()) {
                is DomainResult.Success -> Unit
                is DomainResult.Error -> throw IllegalStateException("open хранилища: ${result.error}")
            }
        }
    }
}
