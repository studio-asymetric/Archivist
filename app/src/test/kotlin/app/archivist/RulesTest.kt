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

    @Test fun resolution_only_shrinks_to_standard_sizes_in_the_same_shape() {
        val spec = Spec(true, "medium", 22.5f, 10_000_000, 1080)
        assertEquals(1920 to 1080, spec.outputSize(3840, 2160))
        assertEquals(1080 to 1920, spec.outputSize(2160, 3840))
        assertEquals(1280 to 720, spec.outputSize(1280, 720))
        assertEquals(spec, Spec.decode(spec.encode()))
    }

    @Test fun forecast_is_careful_when_samples_differ() {
        assertEquals(5, Rules.sampleCount(20_000))
        assertEquals(20, Rules.sampleCount(734_000))
        assertEquals(0.1, Rules.uncertainty(listOf(10.0, 10.0, 10.0)), 0.001)
        assertEquals(0.5, Rules.uncertainty(listOf(1.0, 30.0, 2.0)), 0.001)
        assertEquals(0.2, Rules.uncertainty(listOf(5.0)), 0.001)
    }

    @Test fun slow_encoding_gets_shorter_sections() {
        val spec = Spec(true, "slower", 26.5f, 0, 0)
        val probe = Probe(30f, 1, false, 60_000, 1920, 1080)
        assertEquals(10_000_000, Rules.sectionUs(10_000_000, 0f, probe, spec))
        assertEquals(10_000_000, Rules.sectionUs(10_000_000, 8f, probe, spec))
        assertEquals(4_000_000, Rules.sectionUs(10_000_000, 0.5f, probe, spec))
        assertEquals(2_000_000, Rules.sectionUs(10_000_000, 0.1f, probe, spec))
    }

    @Test fun header_goes_at_once_and_returns_after_half_a_screen() {
        val header = HeaderScroll(height = 100f, halfScreen = 500f)
        fun scroll(y: Float) = header.onPreScroll(androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput)
        scroll(-60f)
        assertEquals(-60f, header.offset)
        scroll(-300f)
        assertEquals(-100f, header.offset)
        scroll(400f)
        assertEquals(-100f, header.offset)
        scroll(-10f) // Changing direction starts the count again.
        scroll(400f)
        assertEquals(-100f, header.offset)
        scroll(130f)
        assertEquals(0f, header.offset)
    }

    @Test fun folders_include_what_is_inside_them() {
        val all = listOf("DCIM/Camera/", "DCIM/Trips/Rome/", "DCIM/Trips/", "Movies/", "/")
        assertEquals(listOf("DCIM/", "Movies/"), Rules.subfolders(all, ""))
        assertEquals(listOf("DCIM/Camera/", "DCIM/Trips/"), Rules.subfolders(all, "DCIM/"))
        assertEquals(listOf("DCIM/Trips/Rome/"), Rules.subfolders(all, "DCIM/Trips/"))
        assertEquals("DCIM/", Rules.parentFolder("DCIM/Trips/"))
        assertEquals("", Rules.parentFolder("DCIM/"))
        assertEquals(true, Rules.isWatched("DCIM/Trips/Rome/", setOf("DCIM/Trips/")))
        assertEquals(false, Rules.isWatched("DCIM/Trips 2/", setOf("DCIM/Trips/")))
        assertEquals(setOf("Movies/", "DCIM/"), Rules.addFolder(setOf("Movies/", "DCIM/Camera/"), "DCIM/"))
    }
}
