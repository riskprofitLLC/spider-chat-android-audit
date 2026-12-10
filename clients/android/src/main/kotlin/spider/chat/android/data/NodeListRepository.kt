package spider.chat.android.data

import android.content.Context
import android.content.SharedPreferences

// Статус подписанного списка узлов (F-z81): чем именно клиент пользуется и
// почему. verified=false всегда с причиной — экран настроек и лог показывают
// пометку «не проверен», а не молчаливо берут непроверенные адреса.
data class NodeListStatus(
    val verified: Boolean,
    val source: String,
    val nodeCount: Int = 0,
    val version: Int = 0,
    val expiresAtText: String = "",
    val reason: String = "",
    // Пояснение при проверенном статусе (например, отклонённый откат версии).
    val note: String = ""
)

// Минимальное key-value хранилище: SharedPreferences в приложении, карта в
// памяти в тестах — репозиторий списка узлов не зависит от Android.
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

// Адаптер SharedPreferences под KeyValueStore.
class PrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).commit()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }
}

// Репозиторий подписанного списка узлов клиента (F-z81): держит последний
// ПРОВЕРЕННЫЙ список в prefs (офлайн-старт Ф6), обновляет его по HTTP и никогда
// не отдаёт наружу адреса из непроверенного документа.
class NodeListRepository(
    private val store: KeyValueStore,
    private val pinnedKeyPem: () -> String?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val fetcher: (String) -> Pair<String?, String?> = { url ->
        fetchNodeManifestBody(url)
    }
) {

    // Статус кэша: проверка подписи закреплённым ключом и срока на каждый чтение.
    fun cachedStatus(): NodeListStatus {
        val raw = store.getString(KEY_MANIFEST_JSON)
            ?: return NodeListStatus(false, "нет", reason = "список узлов ещё не загружен")
        return verifyCached(raw).second
    }

    // Адреса из кэша только если список проверен и свежий — иначе пусто.
    // Документ разбирается ОДИН раз вместе с проверкой.
    fun verifiedBootstrapAddrs(): List<String> {
        val raw = store.getString(KEY_MANIFEST_JSON) ?: return emptyList()
        val (manifest, status) = verifyCached(raw)
        if (!status.verified || manifest == null) return emptyList()
        return manifest.nodes.map { node -> node.addr }
    }

    // Обновление списка по HTTP. Неудача (сеть/разбор/подпись/срок) не трогает
    // кэш — клиент продолжает на последнем проверенном списке.
    fun refresh(url: String): NodeListStatus {
        if (url.isBlank()) {
            return NodeListStatus(false, "сеть", reason = "адрес манифеста не задан")
        }
        val (body, fetchReason) = fetcher(url)
        if (body == null) {
            return NodeListStatus(false, "сеть", reason = fetchReason ?: "загрузка не удалась")
        }
        // Проверяем документ ДО записи в кэш: непроверенный список не сохраняется.
        return when (val parsed = parseNodeManifest(body)) {
            is NodeManifestParse.Bad ->
                NodeListStatus(false, "сеть", reason = parsed.reason)
            is NodeManifestParse.Ok -> {
                val manifest = parsed.manifest
                val pem = pinnedKeyPem()
                    ?: return NodeListStatus(false, "сеть", reason = "закреплённый ключ недоступен")
                val key = parseManifestPublicKey(pem)
                    ?: return NodeListStatus(
                        false,
                        "сеть",
                        reason = "закреплённый ключ манифеста не разбирается как P-256"
                    )
                nodeManifestSignatureReason(manifest, key)?.let { reason ->
                    return NodeListStatus(false, "сеть", reason = reason)
                }
                nodeManifestFreshnessReason(manifest, nowMs())?.let { reason ->
                    return NodeListStatus(false, "сеть", reason = reason)
                }
                nodeManifestNodesBindingReason(manifest)?.let { reason ->
                    return NodeListStatus(false, "сеть", reason = reason)
                }
                // Откат версии (F-z99): старый, но подписанный доверенным ключом и
                // ещё свежий документ в окне TTL не вытесняет новый кэш — удалённые
                // из списка узлы не воскресают, добавленные остаются достижимыми.
                // Сравниваем только с проверенным кэшем: просроченный или
                // непроверенный документ клиент и так не использует.
                val cachedVersion = store.getString(KEY_MANIFEST_JSON)
                    ?.let { raw ->
                        val (cached, status) = verifyCached(raw)
                        if (status.verified && cached != null) cached.version else null
                    }
                if (cachedVersion != null && manifest.version < cachedVersion) {
                    return verifyCached(store.getString(KEY_MANIFEST_JSON).orEmpty())
                        .second.copy(
                        note =
                            "обновление отклонено: откат версии ${manifest.version} " +
                                "после $cachedVersion"
                    )
                }
                store.putString(KEY_MANIFEST_JSON, body)
                store.putString(KEY_MANIFEST_SOURCE, "сеть")
                statusOf(manifest, "сеть")
            }
        }
    }

    // Полная проверка кэша тем же путём, что и сеть: разбор → подпись → срок →
    // связывание pubkey. Разобранный список отдаётся рядом со статусом, чтобы
    // читатели не разбирали документ повторно (замечание аудита к F-z81).
    private fun verifyCached(raw: String): Pair<NodeManifest?, NodeListStatus> {
        val parsed = parseNodeManifest(raw)
        if (parsed is NodeManifestParse.Bad) {
            return Pair(
                null,
                NodeListStatus(false, "кэш отклонён", reason = parsed.reason)
            )
        }
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        fun reject(reason: String): Pair<NodeManifest?, NodeListStatus> =
            Pair(null, NodeListStatus(false, "кэш отклонён", reason = reason))
        val pem = pinnedKeyPem() ?: return reject("закреплённый ключ недоступен")
        val key = parseManifestPublicKey(pem)
            ?: return reject("закреплённый ключ манифеста не разбирается как P-256")
        nodeManifestSignatureReason(manifest, key)?.let { return reject(it) }
        nodeManifestFreshnessReason(manifest, nowMs())?.let { return reject(it) }
        nodeManifestNodesBindingReason(manifest)?.let { return reject(it) }
        return Pair(
            manifest,
            statusOf(manifest, store.getString(KEY_MANIFEST_SOURCE) ?: "кэш")
        )
    }

    // Статус проверенного списка с пометкой источника (сеть/кэш).
    private fun statusOf(manifest: NodeManifest, source: String): NodeListStatus =
        NodeListStatus(
            verified = true,
            source = source,
            nodeCount = manifest.nodes.size,
            version = manifest.version,
            expiresAtText = manifest.expiresAtText
        )

    companion object {
        const val KEY_MANIFEST_JSON = "node_list_json"
        const val KEY_MANIFEST_SOURCE = "node_list_source"
    }
}
// Закреплённый публичный ключ манифеста из assets приложения (F-z81).
fun pinnedManifestKeyPem(context: Context): String? =
    try {
        context.applicationContext.assets.open("manifest.pub").bufferedReader().use { it.readText() }
    } catch (_: Exception) {
        null
    }
