package spider.chat.domain

// Наполнение списка устройств личности из продакшн-пути (C2/F-z51): primary —
// авторский ключ сохранённой личности, linked — устройства из учтённых грантов
// связки ядра (CoreGateway.deviceLinkGrants). Без этой точки таблица devices
// наполнялась только в тестах: ни один производственный путь не создавал и не
// связывал устройство. Вызывается клиентом после сохранения/восстановления
// личности; идемпотентен — повторная синхронизация ничего не дублирует.
class DeviceRoster(
    private val storage: StorageRepository,
    private val grants: () -> DomainResult<List<DeviceLinkGrantRecord>>
) {

    // Число записанных записей (создано или обновлено); отказ ядра проводится как есть.
    fun sync(identityIdHex: String, primaryDeviceKeyHex: String, nowMs: Long): DomainResult<Int> {
        val list = when (val result = grants()) {
            is DomainResult.Error -> return result
            is DomainResult.Success -> result.value
        }

        var written = 0
        val primaryKey = primaryDeviceKeyHex.lowercase()

        // Primary: своё устройство личности с ролью primary (§2 storage-schema).
        val existingPrimary = storage.device(primaryKey)
        if (existingPrimary == null ||
            existingPrimary.role != DeviceRole.PRIMARY ||
            existingPrimary.identityIdHex != identityIdHex
        ) {
            storage.saveDevice(
                DeviceRecord(
                    deviceKeyHex = primaryKey,
                    identityIdHex = identityIdHex,
                    role = DeviceRole.PRIMARY,
                    addedAtMs = existingPrimary?.addedAtMs ?: nowMs,
                    label = existingPrimary?.label
                )
            )
            written++
        }

        // Linked: по одному устройству на учтённый грант связки.
        for (grant in list) {
            val key = RoomOpsCodec.bytesToHex(grant.linkedDeviceKey)
            if (key == primaryKey) continue
            val existing = storage.device(key)
            if (existing != null &&
                existing.role == DeviceRole.LINKED &&
                existing.identityIdHex == identityIdHex
            ) {
                continue
            }
            storage.saveDevice(
                DeviceRecord(
                    deviceKeyHex = key,
                    identityIdHex = identityIdHex,
                    role = DeviceRole.LINKED,
                    addedAtMs = grant.timestampMs,
                    label = existing?.label
                )
            )
            written++
        }
        return DomainResult.Success(written)
    }
}