package spider.chat.domain

// Каноническая сериализация состояния комнаты (Ф4): детерминированная строка
// для сравнения состояний на разных устройствах — гейт «группа сходится к одному
// состоянию» проверяется через равенство канонических форм, а не по полям.
// Порядок ключей и записей фиксирован, байты — hex; каноническая форма не зависит
// от порядка, в котором записи подавались движку.

private fun StringBuilder.line(key: String, value: String) {
    append(key).append('=').append(value).append('\n')
}

private fun String?.canon(): String = this ?: "-"

// Каноническая форма одного сообщения: поля по фиксированному порядку,
// payload — hex (data class сравнил бы ByteArray по ссылке).
private fun RoomMessage.canonical(): String = buildString {
    line("author", authorKeyHex)
    line("seq", seq.toString())
    line("ts", timestampMs.toString())
    line("type", typeCode.toString())
    line("payload", RoomOpsCodec.bytesToHex(payloadBytes))
    line("edited", editedPayloadBytes?.let { RoomOpsCodec.bytesToHex(it) } ?: "-")
    line("deleted", deleted.toString())
    line("lastEditBy", lastEditBy?.let { "${it.authorKeyHex}#${it.seq}" } ?: "-")
    line("lastDeleteBy", lastDeleteBy?.let { "${it.authorKeyHex}#${it.seq}" } ?: "-")
}

private fun LogRef.canon(): String = "$authorKeyHex#$seq"

private fun MuteInfo.canonical(): String = buildString {
    line("target", authorKeyHex)
    line("mutedAt", mutedAtMs.toString())
    line("duration", durationMs.toString())
    line("reason", reason.canon())
    line("by", mutedBy.canon())
}

private fun BanInfo.canonical(): String = buildString {
    line("target", authorKeyHex)
    line("bannedAt", bannedAtMs.toString())
    line("until", untilMs?.toString() ?: "-")
    line("reason", reason.canon())
    line("by", bannedBy.canon())
}

private fun MemberInfo.canonical(): String = buildString {
    line("device", deviceKeyHex.canon())
    line("joinedAt", joinedAtMs.toString())
    line("by", joinedBy.canon())
}

private fun MediaRefOp.canonical(): String = buildString {
    line("mediaId", mediaIdHex)
    line("transferId", transferId)
    line("fileName", fileName.canon())
    line("mime", mimeType.canon())
    line("size", totalSizeBytes.toString())
    line("chunks", totalChunks.toString())
    line("hash", finalHashHex.canon())
}

// Каноническая форма состояния: все коллекции отсортированы, порядок фиксирован.
fun RoomState.canonicalForm(): String = buildString {
    line("room", roomIdHex)
    line("appliedRecords", appliedRecords.toString())
    line("lastApplied", lastApplied?.canon() ?: "-")
    append("messages\n")
    messages.sortedWith(compareBy({ it.authorKeyHex }, { it.seq }))
        .forEach { append(it.canonical()).append("--\n") }
    append("mediaRefs\n")
    mediaRefs.toSortedMap(compareBy({ it.authorKeyHex }, { it.seq }))
        .forEach { (ref, op) -> append(ref.canon()).append(' ').append(op.canonical()).append("--\n") }
    append("members\n")
    members.toSortedMap().forEach { (k, v) -> append(k).append(' ').append(v.canonical()).append("--\n") }
    append("roles\n")
    roles.toSortedMap().forEach { (k, v) -> append(k).append('=').append(v.wireName).append('\n') }
    append("muted\n")
    muted.toSortedMap().forEach { (k, v) -> append(k).append(' ').append(v.canonical()).append("--\n") }
    append("banned\n")
    banned.toSortedMap().forEach { (k, v) -> append(k).append(' ').append(v.canonical()).append("--\n") }
    append("meta\n")
    if (meta != null) {
        line("name", meta!!.name.canon())
        line("avatar", meta!!.avatarRef.canon())
        line("by", meta!!.appliedBy.canon())
    } else {
        append("-\n")
    }
    // Отказы применения (C7) входят в каноническую форму: сходимость состояний
    // означает и совпадение отказов, иначе отказ был бы невидим для гейта Ф4.
    append("rejected\n")
    rejected
        .sortedWith(compareBy({ it.ref.authorKeyHex }, { it.ref.seq }, { it.typeCode }))
        .forEach { r -> line("${r.ref.canon()}#${r.typeCode}", r.reason) }
}
