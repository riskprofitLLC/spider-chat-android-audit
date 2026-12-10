package spider.chat.domain

// Маршрут доставки записи outbox офлайн-адресату (линия Ф6, store-forward).
enum class SfRoute {
    // Прямой канал есть — обычный дренаж outbox.
    DIRECT,
    // Маршрута нет — конверт дополнительно уходит SF-блобом к онлайн-участникам;
    // запись outbox остаётся «ждёт» (MessageDelivery.Sent) до ack получателя.
    STORE_FORWARD
}

// Решение на границе «прямой канал vs SF»: одна общая точка для обоих клиентов.
data class SfDeliveryDecision(
    val route: SfRoute,
    // null, пока запись «ждёт»; при истечении срока хранения — причина видимого
    // Failed (не «ждёт» вечно, правило F-z101).
    val failureReason: String? = null
)

object SfDelivery {

    // Точка решения для записи outbox. routeAvailable — есть ли маршрут к
    // адресату сейчас (ChannelStateChanged/PeerConnected). TTL отсчитывается от
    // создания записи: просрочено строго при now > createdAt + ttl (как
    // StoreForwardPolicy.isExpired для блоба).
    fun decide(
        entry: OutboxEntry,
        routeAvailable: Boolean,
        nowMs: Long,
        sfTtlMs: Long
    ): SfDeliveryDecision {
        if (StoreForwardPolicy.isExpired(entry.createdAtMs, sfTtlMs, nowMs)) {
            return SfDeliveryDecision(
                SfRoute.STORE_FORWARD,
                "истёк срок офлайн-доставки (ttl ${sfTtlMs} мс)"
            )
        }
        return SfDeliveryDecision(
            if (routeAvailable) SfRoute.DIRECT else SfRoute.STORE_FORWARD
        )
    }
}
