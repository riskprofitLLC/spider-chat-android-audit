package spider.chat.android.ui

import android.content.Context
import spider.chat.domain.RoomState
import spider.chat.domain.StorageRepository

// Отметки чтения комнат: клиентский учёт непрочитанного (в storage-schema v1
// таблицы чтения нет). Маркер — время последнего просмотра: он покрывает и
// сообщения, и системные события, у которых нет seq.
// Хранилище отметок над long-ключами: на устройстве — SharedPreferences, в
// хостовых тестах — карта в памяти, поэтому учёт непрочитанного проверяется
// без Android.
interface LongKeyValueStore {
    fun getLong(key: String): Long
    fun putLong(key: String, value: Long)
}

class RoomReadState(private val store: LongKeyValueStore) {

    constructor(context: Context) : this(
        object : LongKeyValueStore {
            private val prefs =
                context.getSharedPreferences("room_read_state", Context.MODE_PRIVATE)

            override fun getLong(key: String): Long = prefs.getLong(key, 0L)

            override fun putLong(key: String, value: Long) {
                prefs.edit().putLong(key, value).apply()
            }
        }
    )

    // 0 по умолчанию: до первого открытия всё в комнате считается непрочитанным.
    fun lastSeenAtMs(roomIdHex: String): Long = store.getLong("ts:" + roomIdHex)

    fun markRead(roomIdHex: String, nowMs: Long) {
        store.putLong("ts:" + roomIdHex, nowMs)
    }
}


// Непрочитанные в комнате: сообщения и события входа/выхода новее отметки чтения.
// Роли в счётчик не берём — это строки состояния, не активность; совпадение
// отметок времени склеиваем через множество, чтобы join+role одного участника
// не считались дважды.
fun unreadCountOf(
    repository: StorageRepository,
    state: RoomState,
    readState: RoomReadState
): Int {
    val seenAt = readState.lastSeenAtMs(state.roomIdHex)
    val stamps = mutableSetOf<Long>()
    repository.envelopesOfRoom(state.roomIdHex).forEach { stamps.add(it.timestampMs) }
    systemEventsOf(state)
        .filter { it.kind != SystemEventKind.ROLE }
        .forEach { stamps.add(it.timestampMs) }
    return stamps.count { it > seenAt }
}