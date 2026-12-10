package spider.chat.domain

// Платформенно-нейтральная фабрика персистентного хранилища (F-26): клиенты создают
// durable storage через неё и НЕ импортируют SQLDelight сами — драйвер выбирается
// в actual-реализациях (jvmMain — JdbcSqliteDriver по пути файла, androidMain —
// AndroidSqliteDriver по имени БД + Context).
fun interface StorageFactory {
    // Создаёт и открывает (миграции вперёд) хранилище по платформенному пути/имени БД.
    // Открывается успешно или бросает IllegalStateException (MigrationFailed) —
    // работать поверх повреждённой схемы нельзя (storage-schema §1).
    fun create(databasePath: String): StorageRepository
}

// Платформенная фабрика. context — только для Android (android.content.Context);
// на JVM игнорируется (null допустим).
expect fun platformStorageFactory(context: Any? = null): StorageFactory

// Фабрика ЗАПЕЧАТАННОГО хранилища (C6.3 option C): create() возвращает
// SealedStorageRepository поверх CoreGateway.storage* — оно само распознаёт файл
// (magic -> Sealed, plain v5 -> upgrade при первом unlock, нет файла -> создание по PIN).
// Клиент затем вызывает open() и unlock(pin); без шифрования — platformStorageFactory выше.
// На Android create() принимает ИМЯ БД (как и platformStorageFactory), sealed-файл и
// plain-temp живут в databases dir рядом.
expect fun platformSealedStorageFactory(gateway: CoreGateway, context: Any? = null): StorageFactory
