package spider.chat.domain

// Единое отображение доставки сообщения для ОБОИХ клиентов (линия Ф6, гейт
// «UX „сообщение ждёт“ одинаков на Android и Ubuntu»): чистая функция доменного
// состояния — SfDelivery + DeliveryStatus, без клиентских копий. Клиенты только
// рендерят text/kind; строки фиксированы здесь (паритет пinned тестами).
sealed interface DeliveryPresentation {
    val kind: Kind
    // null — подпись не рисуется (нет статуса доставки).
    val text: String?

    enum class Kind { NONE, SENT, SF_WAITING, DELIVERED, FAILED }

    data object None : DeliveryPresentation {
        override val kind = Kind.NONE
        override val text: String? = null
    }

    data class Sent(val label: String) : DeliveryPresentation {
        override val kind = Kind.SENT
        override val text: String = label
    }

    // Ждёт офлайн-доставки через SF-блоб (решение SfDelivery = STORE_FORWARD,
    // срок не истёк): подпись сменяется на «доставлено» по ack после реконнекта.
    data class SfWaiting(val label: String) : DeliveryPresentation {
        override val kind = Kind.SF_WAITING
        override val text: String = label
    }

    data class Delivered(val label: String) : DeliveryPresentation {
        override val kind = Kind.DELIVERED
        override val text: String = label
    }

    data class Failed(val label: String) : DeliveryPresentation {
        override val kind = Kind.FAILED
        override val text: String = label
    }
}

// Подпись статуса доставки под сообщением: чистая функция (статус пузыря,
// решение SfDelivery). sfDecision = null — запись не ждёт SF (прямая доставка).
fun presentDelivery(
    delivery: MessageDelivery?,
    sfDecision: SfDeliveryDecision?
): DeliveryPresentation =
    when (delivery) {
        null -> DeliveryPresentation.None
        MessageDelivery.Sent ->
            if (sfDecision != null &&
                sfDecision.route == SfRoute.STORE_FORWARD &&
                sfDecision.failureReason == null
            ) {
                DeliveryPresentation.SfWaiting("ждёт офлайн-доставки")
            } else {
                DeliveryPresentation.Sent("отправлено")
            }
        is MessageDelivery.Delivered -> DeliveryPresentation.Delivered("доставлено")
        is MessageDelivery.Failed -> DeliveryPresentation.Failed("ошибка: ${delivery.message}")
    }

// Полная модель из записи outbox: решение SfDelivery + маппинг состояния считаются
// здесь, клиент передаёт только запись и факт наличия маршрута.
fun presentOutboxDelivery(
    entry: OutboxEntry,
    routeAvailable: Boolean,
    nowMs: Long,
    sfTtlMs: Long
): DeliveryPresentation {
    val decision = SfDelivery.decide(entry, routeAvailable, nowMs, sfTtlMs)
    val delivery = entry.state.toMessageDelivery(entry.id, decision.failureReason)
    return presentDelivery(delivery, decision)
}

// Подпись агрегата «ждут доставки» для шапки диалога/трея: null при пустой очереди.
fun pendingDeliveryLabel(pendingCount: Int): String? =
    if (pendingCount > 0) "ждут доставки: $pendingCount" else null
