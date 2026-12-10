package spider.chat.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.ModerationAction

// Guarding стендовых intent-extra (F-15 аудита): MainActivity экспортирована
// (LAUNCHER + ACTION_SEND), поэтому в release чужой intent не должен уводить swarm
// на свой bootstrap, подменять ключ пира или слать текст от имени пользователя.
class MainActivityStandExtrasTest {

    @Test
    fun debugBuildAcceptsStandExtra() {
        assertTrue(standExtraAllowed(debugBuild = true, extraPresent = true))
    }

    @Test
    fun releaseBuildRejectsStandExtra() {
        assertFalse(standExtraAllowed(debugBuild = false, extraPresent = true))
    }

    @Test
    fun missingExtraIsIgnoredInAnyBuild() {
        assertFalse(standExtraAllowed(debugBuild = true, extraPresent = false))
        assertFalse(standExtraAllowed(debugBuild = false, extraPresent = false))
    }

    // Сценарий Ф4 (tests/e2e/room-moderation) включается только в debug и только
    // при наличии ОБЕИХ extras — комнаты и действия.
    @Test
    fun moderationScenarioActiveOnlyInDebugWithBothExtras() {
        assertTrue(
            standModerationScenarioActive(
                debugBuild = true,
                roomExtraPresent = true,
                actionExtraPresent = true
            )
        )
        assertFalse(
            standModerationScenarioActive(
                debugBuild = false,
                roomExtraPresent = true,
                actionExtraPresent = true
            )
        )
        assertFalse(
            standModerationScenarioActive(
                debugBuild = true,
                roomExtraPresent = true,
                actionExtraPresent = false
            )
        )
    }

    // Имя действия сценария Ф4 -> операция домена: mute|kick|ban, прочее — mute.
    @Test
    fun moderationActionOfMapsScenarioNames() {
        assertEquals(ModerationAction.Mute(E2E_MUTE_DURATION_MS), moderationActionOf("mute"))
        assertEquals(ModerationAction.Kick(null), moderationActionOf("KICK"))
        assertEquals(ModerationAction.Ban(null, null), moderationActionOf("ban"))
        assertEquals(ModerationAction.Mute(E2E_MUTE_DURATION_MS), moderationActionOf("чужое"))
    }
}
// Решение об ужесточении пределов приёма медиа по уровню trim (гейт Ф6): давление
// распознаётся от RUNNING_LOW и тяжелее, но уход UI в фон давлением не является.
class TrimPressureTest {

    @Test
    fun runningLowAndCriticalArePressure() {
        assertTrue(
            trimLevelIndicatesPressure(
                android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
            )
        )
        assertTrue(
            trimLevelIndicatesPressure(
                android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            )
        )
    }

    @Test
    fun backgroundLevelsArePressure() {
        // Фоновые уровни — настоящая нехватка памяти для процесса с живым swarm.
        assertTrue(
            trimLevelIndicatesPressure(
                android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            )
        )
        assertTrue(
            trimLevelIndicatesPressure(
                android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
            )
        )
    }

    @Test
    fun uiHiddenAndModerateAreNotPressure() {
        // Уход UI в фон и умеренный уровень — ещё не нехватка памяти.
        assertFalse(
            trimLevelIndicatesPressure(
                android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
            ),
            "уход UI в фон не должен ужесточать пределы приёма"
        )
        assertFalse(
            trimLevelIndicatesPressure(
                android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
            )
        )
    }
}
