package app.archivist

import org.junit.Assert.assertTrue
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class RulesTest {
    private val mb = 1_000_000L

    @Test fun only_a_later_release_is_announced() {
        assertTrue(Updates.newer("v0.1.40", 31))
        assertFalse(Updates.newer("v0.1.31", 31))
        assertFalse(Updates.newer("something else", 31))
        assertEquals(listOf("A panel", "A button"), Updates.news("What is new:\n- A panel\n- A button\n\nDownload archivist.apk."))
    }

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
        fun at(y: Float) = androidx.compose.ui.geometry.Offset(0f, y)
        fun scroll(moved: Float, left: Float = 0f) =
            header.onPostScroll(at(moved), at(left), androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput)
        scroll(-60f)
        assertEquals(-60f, header.offset, 0.01f)
        scroll(-2000f)
        assertEquals(-100f, header.offset, 0.01f)
        scroll(400f)
        assertEquals(-100f, header.offset, 0.01f)
        scroll(-10f) // Changing direction starts the count again.
        scroll(400f)
        assertEquals(-100f, header.offset, 0.01f)
        scroll(130f)
        assertEquals(0f, header.offset, 0.01f)
        scroll(-80f)
        scroll(50f, left = 10f) // Reaching the top brings it back.
        assertEquals(0f, header.offset, 0.01f)
        scroll(0f, left = 0f) // A page too short to move keeps it.
        assertEquals(0f, header.offset, 0.01f)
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

    @Test fun time_estimates_follow_what_the_phone_really_did() {
        val test = mapOf("fast" to 30f, "slow" to 10f)
        fun expect(effort: String, hdr: Boolean, real: Map<String, Float>) =
            Rules.expectedSpeed(effort, hdr, { test[it] ?: 0f }) { real[it] ?: 0f }
        assertEquals(30f, expect("fast", false, emptyMap()), 0.01f)
        assertEquals(8.1f, expect("fast", true, emptyMap()), 0.01f)
        assertEquals(2.5f, expect("slow", true, mapOf("slow" to 2.5f)), 0.01f)
        assertEquals(7.5f, expect("fast", true, mapOf("slow" to 2.5f)), 0.01f)
        assertEquals(4f, Rules.blend(6f, 2f), 0.01f)
        assertEquals(2f, Rules.blend(0f, 2f), 0.01f)
    }

    @Test fun a_video_is_only_offered_what_fits_its_state() {
        assertTrue(Rules.canCompress(null))
        listOf(Status.ENCODING, Status.REVIEW, Status.REPLACING, Status.DONE).forEach { assertFalse(Rules.canCompress(it)) }
        assertEquals(listOf(Status.PLANNED, Status.PAUSED), Status.entries.filter(Rules::canTakeOut))
        Status.entries.forEach { assertTrue(it.name, Rules.standing(it, false) != null) }
    }

    @Test
    fun dolby_vision_is_kept_only_when_a_plain_picture_is_underneath() {
        assertEquals(Range.HLG, Rules.range(dolby = false, profile = 0, transfer = 7))
        assertEquals(Range.HDR10, Rules.range(dolby = false, profile = 0, transfer = 6))
        assertEquals(Range.HLG, Rules.range(dolby = true, profile = 0x100, transfer = 7))
        assertEquals(Range.HDR10, Rules.range(dolby = true, profile = 0x100, transfer = 6))
        assertEquals(Range.UNKEEPABLE, Rules.range(dolby = true, profile = 0x20, transfer = 6))
        assertEquals(Range.UNKEEPABLE, Rules.range(dolby = true, profile = 0x80, transfer = 6))
        assertEquals(Range.UNKEEPABLE, Rules.range(dolby = true, profile = 0, transfer = 0))
    }

    @Test
    fun hdr10_screen_record_is_read_in_its_order() {
        val values = intArrayOf(34000, 16000, 13250, 34500, 7500, 3000, 15635, 16450, 1000, 50, 900, 300)
        val info = ByteArray(25)
        values.forEachIndexed { i, v ->
            info[1 + i * 2] = v.toByte()
            info[2 + i * 2] = (v shr 8).toByte()
        }
        assertEquals("G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)" to "900,300", Rules.hdr10(info))
        assertEquals(null, Rules.hdr10(null))
    }

    @Test
    fun a_video_left_alone_comes_with_advice_that_fits() {
        assertTrue(Rules.advice("HDR10 or Dolby Vision, left as it is").contains("Try it again"))
        assertTrue(Rules.advice("Slow motion, left as it is").contains("nothing to change"))
        assertTrue(Rules.advice("Result was not at least 20 % smaller: 1 MB").contains("slower effort"))
    }

    @Test
    fun compress_anyway_is_offered_only_where_something_can_come_out() {
        assertTrue(Rules.risk("Slow motion, left as it is") != null)
        assertTrue(Rules.risk("Result was not at least 20 % smaller: 1 MB") != null)
        assertEquals(null, Rules.risk("Its kind of sound (MP3) cannot be kept"))
        assertEquals(null, Rules.risk("A kind of Dolby Vision that cannot be kept, so it is left as it is"))
        val spec = Spec(true, "fast", 20f, 1, 0, anyway = true)
        assertEquals(spec, Spec.decode(spec.encode()))
    }

    @Test fun knowsAnEightBitPictureWhateverItsColourTags() {
        assertTrue(Rules.eightBit("hevc", 1))
        assertFalse(Rules.eightBit("hevc", 2))
        assertTrue(Rules.eightBit("avc", 8))
        assertFalse(Rules.eightBit("avc", 16))
        assertFalse(Rules.eightBit("dolby-vision", 256))
    }

    @Test fun saysWhyAVideoIsNotRecommended() {
        // 10 s of 1080p: 4 Mbit/s is lean, 40 Mbit/s is not.
        assertTrue(Rules.whyNot(true, 5_000_000, 10_000, 1920, 1080, 16_000_000)!!.contains("4.0 Mbit/s"))
        assertTrue(Rules.whyNot(true, 50_000_000, 10_000, 1920, 1080, 16_000_000) == null)
        assertTrue(Rules.whyNot(false, 50_000_000, 10_000, 1920, 1080, 16_000_000) != null)
    }

    @Test fun damage_in_one_part_of_a_picture_is_noticed() {
        val a = IntArray(32 * 32) { 120 }
        org.junit.Assert.assertFalse(Rules.looksDifferent(a, IntArray(a.size) { 126 }, 32))
        org.junit.Assert.assertTrue(Rules.looksDifferent(a, IntArray(a.size) { if (it / 32 < 8 && it % 32 < 8) 0 else 120 }, 32))
    }

    @Test fun the_night_waits_for_the_plug_in_hour() {
        fun at(h: Int, m: Int = 0) = java.time.LocalTime.of(h, m)
        org.junit.Assert.assertEquals(510L, Rules.minutesUntilNight(at(14), at(23), at(7)))
        org.junit.Assert.assertEquals(0L, Rules.minutesUntilNight(at(22, 30), at(23), at(7)))
        org.junit.Assert.assertEquals(0L, Rules.minutesUntilNight(at(3), at(23), at(7)))
        org.junit.Assert.assertEquals(0L, Rules.minutesUntilNight(at(23, 45), at(0), at(7)))
        org.junit.Assert.assertEquals(600L, Rules.minutesUntilNight(at(13, 30), at(0), at(7)))
    }

    @Test fun the_limit_is_said_for_each_size() {
        assertEquals("4K: 18 · 1080p: 4.5 · 720p: 2 Mbit/s", Rules.limitInWords(6_000_000))
    }

    @Test fun a_night_is_filled_but_not_overfilled() {
        val plugIn = java.time.LocalTime.of(23, 0)
        val wake = java.time.LocalTime.of(7, 0)
        val afternoon = java.time.LocalDateTime.of(2026, 12, 25, 15, 0)
        assertEquals(8 * 3600L, Rules.nightSeconds(afternoon, plugIn, wake, 0))
        // Done by 20:00, so the night is still whole; done by 1:00, two hours are gone.
        assertEquals(8 * 3600L, Rules.nightSeconds(afternoon, plugIn, wake, 5 * 3600))
        assertEquals(6 * 3600L, Rules.nightSeconds(afternoon, plugIn, wake, 10 * 3600))
        assertEquals(0L, Rules.nightSeconds(afternoon, plugIn, wake, 30 * 3600))
        // In the middle of the night only the rest counts.
        assertEquals(4 * 3600L, Rules.nightSeconds(afternoon.withHour(3), plugIn, wake, 0))
        // Midnight, the setting to begin with.
        assertEquals(7 * 3600L, Rules.nightSeconds(afternoon, java.time.LocalTime.MIDNIGHT, wake, 0))

        assertEquals(2, Rules.fitting(listOf(100, 200, 300), 400))
        assertEquals(1, Rules.fitting(listOf(900, 1), 400))
        assertEquals(0, Rules.fitting(emptyList(), 400))
    }

    @Test fun an_effort_never_measured_is_judged_by_another() {
        fun speed(effort: String, tests: Map<String, Float>, reals: Map<String, Float>) =
            Rules.expectedSpeed(effort, false, { tests[it] ?: 0f }, { reals[it] ?: 0f })
        assertEquals(3f, speed("slow", emptyMap(), mapOf("fast" to 9f)), 0.01f)
        assertEquals(9f, speed("fast", emptyMap(), mapOf("slow" to 3f)), 0.01f)
        assertEquals(10f, speed("slow", mapOf("fast" to 30f), emptyMap()), 0.01f)
        assertEquals(0f, speed("slow", emptyMap(), emptyMap()), 0f)
    }

    @Test fun the_morning_says_what_happened_or_why_not() {
        fun title(log: Night.Log) = Night.report(log) { "$it B" }?.first
        fun text(log: Night.Log) = Night.report(log) { "$it B" }?.second.orEmpty()
        assertEquals("Last night: 6 videos done", title(Night.Log(planned = 9, done = 6, saved = 2100)))
        assertTrue("2100 B" in text(Night.Log(planned = 9, done = 6, saved = 2100)))
        // The first night on the real phone: hours of work and nothing finished.
        val long = Night.Log(planned = 45, workedMs = 3 * 3_600_000L, charged = true, percent = 40)
        assertEquals("Last night: no video finished yet", title(long))
        assertTrue("40 %" in text(long))
        assertTrue("not charging" in text(Night.Log(planned = 3)))
        assertTrue("left alone" in text(Night.Log(planned = 3, charged = true)))
        assertTrue("paused" in text(Night.Log(planned = 3, paused = true)))
        assertEquals(null, title(Night.Log(planned = 3, declined = true)))
        assertEquals(null, title(Night.Log()))
    }

    @Test fun the_diary_is_cut_to_the_chosen_time() {
        val log = "2026-12-25 23:00:00 before\n2026-12-26 01:00:00 Could not compress: Error\n  at app.archivist.X\n2026-12-26 09:00:00 after\n"
        fun at(text: String) = java.time.LocalDateTime.parse(text)
        assertEquals(
            "2026-12-26 01:00:00 Could not compress: Error\n  at app.archivist.X",
            Report.between(log, at("2026-12-26T00:00"), at("2026-12-26T08:00")),
        )
        assertEquals("", Report.between(log, at("2026-12-20T00:00"), at("2026-12-21T00:00")))
    }

    @Test
    fun long_videos_show_a_decimal() {
        assertEquals("4 %", Rules.percent(0.046f, 30_000))
        assertEquals("4.1 %", Rules.percent(0.041f, 600_000))
        // Never ahead of itself.
        assertEquals("99.9 %", Rules.percent(0.9999f, 600_000))
    }

    @Test
    fun standing_still_is_said_once_and_so_is_moving_again() {
        val stall = Stall()
        assertNull(stall.check(1_000, 1_000, false))
        var now = 1_000L
        val said = mutableListOf<String>()
        while (now < 250_000) {
            now += 1_000
            stall.check(now, 1_000, false)?.let(said::add)
        }
        assertEquals(listOf("No new frame for 2 min, it may be stuck"), said)
        assertEquals(4, stall.minutes)
        assertEquals("Moving again after 4 min", stall.check(now + 1_000, now + 500, false))
        assertEquals(0, stall.minutes)
    }

    @Test
    fun cooling_is_not_stuck_and_a_held_app_is_told() {
        val stall = Stall()
        stall.check(1_000, 1_000, true)
        var now = 1_000L
        while (now < 200_000) {
            now += 1_000
            assertNull(stall.check(now, 1_000, true))
        }
        assertEquals("Android held the app still for 10 min", stall.check(now + 600_000, now + 600_000, false))
    }

    @Test
    fun a_waiting_video_says_what_it_waits_for() {
        fun why(urgent: Boolean = false, declined: Boolean = false, full: Boolean = false, night: Boolean = true, charging: Boolean = true, busy: Boolean = false) =
            Rules.waitingFor(urgent, declined, full, night, charging, busy)
        assertEquals("Waiting until tonight", why(night = false, charging = false))
        assertEquals("Waiting for the charger", why(charging = false))
        assertEquals("Waiting until the phone is left alone", why())
        assertEquals("Waiting for its turn", why(urgent = true, night = false))
        assertEquals("Waiting for its turn", why(busy = true))
        assertEquals("Not set to run tonight", why(declined = true))
        assertEquals("Waiting for you to check finished videos", why(full = true, night = false))
    }

    @Test
    fun only_a_video_that_would_hardly_shrink_counts_as_small() {
        assertTrue(Rules.alreadySmall("Would save only about 8 %"))
        assertTrue(Rules.alreadySmall("Result was not at least 20 % smaller: 1 MB would only become 1 MB"))
        assertFalse(Rules.alreadySmall("Slow motion, left as it is"))
        assertFalse(Rules.alreadySmall(null))
    }

    @Test
    fun history_is_newest_compressed_first_and_unknown_dates_come_last() {
        val items = listOf(Past(1, 500, 5, "b"), Past(2, 0, 0, "c"), Past(3, 900, 0, "a"), Past(4, 700, 9, "D"))
        fun order(by: HistorySort) = sortHistory(items, by) { it }.map { it.id }
        assertEquals(listOf(3L, 4L, 1L, 2L), order(HistorySort.NEWEST))
        assertEquals(listOf(1L, 4L, 3L, 2L), order(HistorySort.OLDEST))
        assertEquals(listOf(4L, 1L, 3L, 2L), order(HistorySort.SAVED))
        assertEquals(listOf(3L, 1L, 2L, 4L), order(HistorySort.NAME))
    }

    @Test
    fun the_first_frame_out_is_not_taken_for_the_time_of_every_frame() {
        // Slow effort: 34 frames looked ahead at, the first one out after 28 seconds.
        assertEquals(27_200L, Rules.flushMs(28_000, 0, 35, 34))
        // Ten more out, one each 0.8 s: the 34 still inside take that long each.
        assertEquals(27_200L, Rules.flushMs(36_000, 8_000, 45, 34))
        assertEquals(0L, Rules.flushMs(500, 0, 5, 0))
    }
}
