package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.LogRef
import spider.chat.domain.MemberInfo
import spider.chat.domain.RoomRole
import spider.chat.domain.RoomState
import spider.chat.domain.StoredEnvelope

// Системные события диалога и счётчик непрочитанного: чистые функции над RoomState,
// поэтому проверяются на хосте без Android. Отметки чтения — картой в памяти.
class SystemEventsTest {

    private val room = "11".repeat(32)
    private val memberA = "aa".repeat(32)
    private val memberB = "bb".repeat(32)

    private class MapLongStore : LongKeyValueStore {
        val values = LinkedHashMap<String, Long>()
        override fun getLong(key: String): Long = values[key] ?: 0L
        override fun putLong(key: String, value: Long) {
            values[key] = value
        }
    }

    private fun state(
        members: Map<String, MemberInfo>,
        roles: Map<String, RoomRole> = emptyMap()
    ): RoomState = RoomState.empty(room).copy(members = members, roles = roles)

    private fun member(keyHex: String, joinedAtMs: Long) = MemberInfo(
        authorKeyHex = keyHex,
        deviceKeyHex = null,
        joinedAtMs = joinedAtMs,
        joinedBy = LogRef(keyHex, 0)
    )

    // События входа и роли собираются из членства и сортируются по времени.
    @Test
    fun systemEventsSortedByTimeWithJoinsAndRoles() {
        val state = state(
            members = mapOf(
                memberA to member(memberA, joinedAtMs = 100),
                memberB to member(memberB, joinedAtMs = 50)
            ),
            roles = mapOf(memberA to RoomRole.ADMIN)
        )
        val events = systemEventsOf(state)
        assertEquals(3, events.size)
        assertEquals(50L, events[0].timestampMs)
        assertEquals(SystemEventKind.JOIN, events[0].kind)
        assertEquals(memberB, events[0].targetKeyHex)
        assertEquals(100L, events[1].timestampMs)
        assertEquals(SystemEventKind.JOIN, events[1].kind)
        assertEquals(SystemEventKind.ROLE, events[2].kind)
        assertEquals(RoomRole.ADMIN.wireName, events[2].roleName)
    }

    // Ушедший участник роли не имеет: роль живёт только при членстве.
    @Test
    fun roleWithoutMembershipIsNotAnEvent() {
        val state = state(
            members = mapOf(memberA to member(memberA, joinedAtMs = 10)),
            roles = mapOf(memberB to RoomRole.MODERATOR)
        )
        val roles = systemEventsOf(state).filter { it.kind == SystemEventKind.ROLE }
        assert(roles.isEmpty())
    }

    // Подписи событий читаемы и содержат короткий ключ устройства.
    @Test
    fun captionsMentionShortDeviceKey() {
        val join = SystemEvent(
            kind = SystemEventKind.JOIN,
            actorKeyHex = memberA,
            targetKeyHex = memberA,
            roleName = null,
            timestampMs = 1
        )
        val role = join.copy(kind = SystemEventKind.ROLE, roleName = RoomRole.ADMIN.wireName)
        assert(systemEventCaption(join).contains("aa".repeat(4)))
        assert(systemEventCaption(role).contains(RoomRole.ADMIN.wireName))
    }

    // Непрочитанное: сообщения и join'ы новее отметки чтения; роли не считаются.
    @Test
    fun unreadCountsMessagesAndJoinsButNotRoles() {
        val repository = InMemoryStorageRepository().also { it.open() }
        repository.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = memberA,
                seq = 0,
                version = 1,
                typeCode = 1,
                roomIdHex = room,
                prevHashHex = "00".repeat(32),
                timestampMs = 200,
                payloadBytes = byteArrayOf(1),
                signatureHex = "00".repeat(64),
                rawBytes = byteArrayOf(1)
            )
        )
        val state = state(
            members = mapOf(
                memberA to member(memberA, joinedAtMs = 100),
                memberB to member(memberB, joinedAtMs = 300)
            ),
            roles = mapOf(memberA to RoomRole.ADMIN)
        )
        val readState = RoomReadState(MapLongStore())

        // До отметки чтения непрочитанными являются сообщение и оба входа.
        assertEquals(3, unreadCountOf(repository, state, readState))

        // Отметка на 200 оставляет непрочитанным только вход memberB (300).
        readState.markRead(room, 200)
        assertEquals(1, unreadCountOf(repository, state, readState))

        // Отметка в будущем обнуляет счётчик.
        readState.markRead(room, 400)
        assertEquals(0, unreadCountOf(repository, state, readState))
    }

    // Совпавшие отметки времени сообщения и join'а склеиваются: один непрочитанный.
    @Test
    fun equalTimestampsCountOnce() {
        val repository = InMemoryStorageRepository().also { it.open() }
        repository.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = memberA,
                seq = 0,
                version = 1,
                typeCode = 1,
                roomIdHex = room,
                prevHashHex = "00".repeat(32),
                timestampMs = 150,
                payloadBytes = byteArrayOf(1),
                signatureHex = "00".repeat(64),
                rawBytes = byteArrayOf(1)
            )
        )
        val state = state(members = mapOf(memberA to member(memberA, joinedAtMs = 150)))
        assertEquals(1, unreadCountOf(repository, state, RoomReadState(MapLongStore())))
    }
}
