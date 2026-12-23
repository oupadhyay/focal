package app.focal

import android.app.Application
import android.util.Rational
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class SnoozeOptionsAndPipAspectTest {

    private val zone = ZoneId.of("America/New_York")

    private fun at(text: String): ZonedDateTime = LocalDateTime.parse(text).atZone(zone)

    private fun options(text: String) =
        SnoozeOptions.forNow(at(text)).map { it.label to it.wakeAt.toLocalDateTime().toString() }

    @Test
    fun tuesdayMorningOffersEveryChoiceSoonestFirst() {
        assertEquals(
            listOf(
                "Later Today" to "2026-12-22T13:15",
                "This Evening" to "2026-12-22T18:00",
                "Tomorrow" to "2026-12-23T09:00",
                "This Weekend" to "2026-12-26T09:00",
                "Next Week" to "2026-12-28T09:00",
            ),
            options("2026-12-22T10:15:42"),
        )
    }

    @Test
    fun lateNightAndSundayDropChoicesThatMakeNoSense() {
        assertEquals(listOf("Tomorrow", "This Weekend", "Next Week"), options("2026-12-22T23:30:00").map { it.first })
        // Tomorrow is Monday, so "Next Week" would be the same moment.
        assertEquals(listOf("Tomorrow"), options("2026-12-27T22:00:00").map { it.first })
        // On Friday, "Tomorrow" and "This Weekend" are the same moment.
        assertEquals(1, options("2026-12-25T22:00:00").count { it.second == "2026-12-26T09:00" })
    }

    @Test
    fun everyChoiceIsInTheFutureAllWeek() {
        var now = at("2026-12-21T00:00:00")
        repeat(24 * 7 * 2) {
            val choices = SnoozeOptions.forNow(now)
            assertTrue("At $now", choices.isNotEmpty() && choices.all { it.wakeAt.isAfter(now) })
            assertEquals(choices.size, choices.map { it.wakeAt.toInstant() }.toSet().size)
            now = now.plusMinutes(30)
        }
    }

    @Test
    fun clockChangeKeepsTheLocalHour() {
        // US clocks go forward on 2027-03-14.
        assertEquals("2027-03-14T09:00", options("2027-03-13T20:00:00").first { it.first == "Tomorrow" }.second)
    }

    @Test
    fun pipAspectFollowsTheVideoInsideAndroidLimits() {
        assertEquals(Rational(16, 9), BrowserActivity.pipAspectRatio(1920, 1080))
        assertEquals(Rational(9, 16), BrowserActivity.pipAspectRatio(720, 1280))
        assertEquals(Rational(239, 100), BrowserActivity.pipAspectRatio(4000, 1000))
        assertEquals(Rational(100, 239), BrowserActivity.pipAspectRatio(100, 1000))
        assertNull(BrowserActivity.pipAspectRatio(0, 1080))
        assertNull(BrowserActivity.pipAspectRatio(1920, -1))
    }
}
