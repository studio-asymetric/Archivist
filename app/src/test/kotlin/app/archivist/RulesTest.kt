package app.archivist

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class RulesTest {
    private val mb = 1_000_000L

    @Test fun dalibors_phone_footage_is_picked_up() =
        assertTrue(Rules.isAboveThreshold(5000 * mb, 600_000, 1920, 1080, 60f, 16_000_000))

    @Test fun iphone_sized_footage_is_left_alone() =
        assertFalse(Rules.isAboveThreshold(850 * mb, 900_000, 1920, 1080, 60f, 16_000_000))

    @Test fun portrait_and_landscape_are_treated_alike() =
        assertEquals(Rules.scaled(10_000_000, 1920, 1080, 60f), Rules.scaled(10_000_000, 1080, 1920, 60f))

    @Test fun larger_or_barely_smaller_results_are_never_offered() {
        assertFalse(Rules.savesEnough(100, 110))
        assertFalse(Rules.savesEnough(100, 81))
        assertTrue(Rules.savesEnough(100, 80))
        assertFalse(Rules.savesEnough(100, 0))
    }

    @Test fun next_alarm_is_today_or_tomorrow() {
        val noon = LocalDateTime.of(2026, 12, 24, 12, 0)
        assertEquals(noon.withHour(23).withMinute(30), Rules.next(LocalTime.of(23, 30), noon))
        assertEquals(noon.plusDays(1).withHour(7), Rules.next(LocalTime.of(7, 0), noon))
    }
}
