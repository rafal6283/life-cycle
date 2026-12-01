package pl.rafal.lifecycle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rafal.lifecycle.data.Goal
import pl.rafal.lifecycle.data.GoalPeriod
import pl.rafal.lifecycle.data.GoalType
import pl.rafal.lifecycle.domain.Goals
import java.time.LocalDate

class GoalsScreenTest {
    @Test
    fun limit_czasu_przed_ekranem() {
        val today = LocalDate.of(2026, 12, 2) // środa
        val g = Goal(1, Goals.SCREEN, GoalType.MAX, GoalPeriod.DAY, 120, 0, true)
        val screen = mapOf(today to 150 * 60_000L, today.minusDays(1) to 60 * 60_000L)
        val p = Goals.progress(g, emptyList(), today, 0L, screen)
        assertTrue(p.exceeded)
        assertEquals(150 * 60_000L, p.value)
        val w = Goals.progress(g.copy(type = GoalType.COUNT, minutes = 90, count = 2), emptyList(), today, 0L, screen)
        assertEquals(1L, w.value)
        assertEquals(Goals.SCREEN_NAME, Goals.name(g, emptyMap()))
    }
}
