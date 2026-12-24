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

    @Test fun plug_in_time_is_learned_across_midnight() {
        fun at(h: Int, m: Int) = h * 3600 + m * 60
        assertEquals(at(23, 50), Rules.typicalTime(listOf(at(23, 40), at(0, 20), at(23, 50), at(1, 0), at(22, 0))))
    }

    @Test fun the_most_careful_effort_that_fits_the_night_is_chosen() {
        val speeds = mapOf("fast" to 12f, "medium" to 6f, "slow" to 2f)
        assertEquals("medium", Rules.effortFor(speeds, 72_000, 6 * 3600L))
        assertEquals("fast", Rules.effortFor(speeds, 72_000, 60L))
        assertEquals("medium", Rules.effortFor(mapOf("fast" to 0f, "medium" to 0f), 72_000, 60L))
    }

    @Test fun resolution_only_shrinks_to_standard_sizes_in_the_same_shape() {
        val spec = Spec(true, "medium", 22, 10_000_000, 1080)
        assertEquals(1920 to 1080, spec.outputSize(3840, 2160))
        assertEquals(1080 to 1920, spec.outputSize(2160, 3840))
        assertEquals(1280 to 720, spec.outputSize(1280, 720))
        assertEquals(spec, Spec.decode(spec.encode()))
    }
}
