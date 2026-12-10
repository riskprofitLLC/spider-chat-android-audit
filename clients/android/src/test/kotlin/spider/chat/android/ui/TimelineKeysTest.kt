package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// Ключи таймлайна для LazyColumn. Дедуп лога — по паре (author_key, seq): у двух
// авторов комнаты свой счётчик seq, поэтому ключ только по seq давал дубликат
// «m:0» и ронял приложение («Key was already used») на втором клиенте — краш
// воспроизведён на эмуляторе при замере сценария Ф4.
class TimelineKeysTest {

    // Два автора с одинаковым seq=0 дают разные ключи.
    @Test
    fun sameSeqDifferentAuthorsHaveDistinctKeys() {
        val mine = DialogMessage(
            seq = 0,
            timestampMs = 1_000L,
            text = "свой",
            outgoing = true,
            authorKeyHex = "aa"
        )
        val theirs = DialogMessage(
            seq = 0,
            timestampMs = 2_000L,
            text = "чужой",
            outgoing = false,
            authorKeyHex = "bb"
        )
        val keys =
            buildTimeline(listOf(mine, theirs), emptyList(), emptyList()).map { timelineItemKey(it) }
        assertEquals(2, keys.toSet().size)
    }

    // Повтор системного события того же вида и цели различается временем.
    @Test
    fun repeatedSystemEventsHaveDistinctKeys() {
        val join =
            SystemEvent(
                kind = SystemEventKind.JOIN,
                actorKeyHex = "aa",
                targetKeyHex = "bb",
                roleName = null,
                timestampMs = 1_000L
            )
        val again = join.copy(timestampMs = 2_000L)
        val keys =
            buildTimeline(emptyList(), listOf(join, again), emptyList()).map { timelineItemKey(it) }
        assertEquals(2, keys.toSet().size)
    }

    // Смешанный таймлайн: ключи уникальны целиком.
    @Test
    fun mixedTimelineKeysAreUnique() {
        val mine =
            DialogMessage(seq = 0, timestampMs = 1_000L, text = "свой", outgoing = true, authorKeyHex = "aa")
        val theirs =
            DialogMessage(seq = 0, timestampMs = 3_000L, text = "чужой", outgoing = false, authorKeyHex = "bb")
        val join =
            SystemEvent(
                kind = SystemEventKind.JOIN,
                actorKeyHex = "aa",
                targetKeyHex = "bb",
                roleName = null,
                timestampMs = 2_000L
            )
        val keys =
            buildTimeline(listOf(mine, theirs), listOf(join), emptyList()).map { timelineItemKey(it) }
        assertEquals(3, keys.toSet().size)
    }
}
