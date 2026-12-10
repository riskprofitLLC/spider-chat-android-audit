package spider.chat.android

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// Сценарий Ф4 (tests/e2e/room-moderation): вход в комнату с повторами. Замер A7
// показал живое приложение без маркера «room joined» — одноразовый отказ
// channel_open (ядро стартует асинхронно) съедал сценарий целиком.
class E2eJoinRetryTest {

    // Успех с первой попытки: повторов и маркера отказа нет.
    @Test
    fun succeedsOnFirstAttempt() = runBlocking {
        var giveUps = 0
        var calls = 0
        val joined = joinRoomWithRetry(
            "room",
            attempts = 3,
            retryDelayMs = 1L,
            join = {
                calls += 1
                true
            },
            onGiveUp = { giveUps += 1 }
        )
        assertTrue(joined)
        assertEquals(1, calls)
        assertEquals(0, giveUps)
    }

    // Отказы ядра до готовности: повтор открывает канал, отказ не выходит.
    @Test
    fun retriesUntilCoreReady() = runBlocking {
        var giveUps = 0
        var calls = 0
        val joined = joinRoomWithRetry(
            "room",
            attempts = 5,
            retryDelayMs = 1L,
            join = {
                calls += 1
                calls >= 3
            },
            onGiveUp = { giveUps += 1 }
        )
        assertTrue(joined)
        assertEquals(3, calls)
        assertEquals(0, giveUps)
    }

    // Ядро так и не поднялось: ровно attempts попыток, маркер причины один.
    @Test
    fun givesUpAfterAttemptsWithSingleMarker() = runBlocking {
        var giveUps = 0
        var calls = 0
        val joined = joinRoomWithRetry(
            "room",
            attempts = 4,
            retryDelayMs = 1L,
            join = {
                calls += 1
                false
            },
            onGiveUp = { giveUps += 1 }
        )
        assertFalse(joined)
        assertEquals(4, calls)
        assertEquals(1, giveUps)
    }

    // Окно повтора укладывается в таймаут сценария вместе с ожиданиями DM и
    // состава: константы нельзя увеличить, не сломав гейт молча.
    @Test
    fun retryWindowFitsScenarioBudget() {
        val windowMs = E2E_JOIN_ATTEMPTS * E2E_JOIN_RETRY_MS +
            E2E_DM_WAIT_MS +
            E2E_MEMBER_WAIT_STEPS * E2E_MEMBER_POLL_MS
        assertTrue(
            windowMs < SCENARIO_TIMEOUT_BUDGET_MS,
            "окно сценария $windowMs мс не укладывается в бюджет $SCENARIO_TIMEOUT_BUDGET_MS мс"
        )
    }

    private companion object {
        // Таймаут сценария по умолчанию (tests/e2e/room-moderation/run.sh:
        // SPIDER_ROOM_TIMEOUT_SEC=180) в миллисекундах.
        const val SCENARIO_TIMEOUT_BUDGET_MS = 180_000L
    }

    // Комната сценария обязана быть 32 байта (C1): дефолт харнеса room-moderation
    // присылал 16 байт — клиент честно бракует, но после 30 повторов и без явной
    // причины. Быстрый отказ с маркером вместо повторов.
    @Test
    fun scenarioRoomMustBeThirtyTwoBytes() {
        assertTrue(e2eRoomHexValid("11".repeat(32)))
        assertFalse(e2eRoomHexValid("11".repeat(16)), "16 байт — не комната C1")
        assertFalse(e2eRoomHexValid("11".repeat(31)))
        assertFalse(e2eRoomHexValid("zz".repeat(32)), "не hex")
        assertFalse(e2eRoomHexValid(""))
    }

    // Переприменение конфига: поворот ядра нужен, только когда адреса стенда
    // реально отличаются от тех, с которыми оно поднято (замер A8 — кворум
    // недостижим, пока ядро сидит на дефолте после интента).
    @Test
    fun configReapplyDecisionComparesAddresses() {
        assertTrue(infraConfigChanged(listOf("/ip4/10.0.2.2/tcp/4011/p2p/a"), emptyList()))
        assertTrue(
            infraConfigChanged(
                listOf("/ip4/10.0.2.2/tcp/4011/p2p/a"),
                listOf("/ip4/127.0.0.1/tcp/39823/p2p/b")
            )
        )
        assertFalse(
            infraConfigChanged(
                listOf("/ip4/127.0.0.1/tcp/39823/p2p/b"),
                listOf("/ip4/127.0.0.1/tcp/39823/p2p/b")
            )
        )
        assertFalse(infraConfigChanged(emptyList(), emptyList()))
    }

    // Смена listen-адреса (в т.ч. порта) после старта ядра — тоже повод перезапустить
    // ядро и переанонсировать адрес: иначе в DHT остаётся старый порт (A7 B1).
    @Test
    fun configReapplyDecisionDetectsListenPortChange() {
        assertTrue(
            infraConfigChanged(
                listOf("/ip4/0.0.0.0/tcp/41741"),
                listOf("/ip4/0.0.0.0/tcp/41613")
            )
        )
        assertTrue(
            infraConfigChanged(
                listOf("/ip4/0.0.0.0/tcp/0"),
                listOf("/ip4/0.0.0.0/tcp/41613")
            )
        )
        assertFalse(
            infraConfigChanged(
                listOf("/ip4/0.0.0.0/tcp/0"),
                listOf("/ip4/0.0.0.0/tcp/0")
            )
        )
    }
}
