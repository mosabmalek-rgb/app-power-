package com.example

import com.example.data.ReadingCycleCalculator
import com.example.data.ReadingCycleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.*

class ReadingCycleTest {

    @Test
    fun testEvery10DaysCycle() {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        
        // Day 5 -> 1 to 10
        val date1 = sdf.parse("2026-10-05")!!
        val range1 = ReadingCycleCalculator.calculateCurrentCycleRange(ReadingCycleType.EVERY_10_DAYS, referenceDate = date1)
        assertTrue(range1.labelAr.contains("1 - 10"))

        // Day 15 -> 11 to 20
        val date2 = sdf.parse("2026-10-15")!!
        val range2 = ReadingCycleCalculator.calculateCurrentCycleRange(ReadingCycleType.EVERY_10_DAYS, referenceDate = date2)
        assertTrue(range2.labelAr.contains("11 - 20"))

        // Day 25 -> 21 to 31
        val date3 = sdf.parse("2026-10-25")!!
        val range3 = ReadingCycleCalculator.calculateCurrentCycleRange(ReadingCycleType.EVERY_10_DAYS, referenceDate = date3)
        assertTrue(range3.labelAr.contains("21 - 31"))
    }

    @Test
    fun testEvery15DaysCycle() {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        
        val date1 = sdf.parse("2026-10-05")!!
        val range1 = ReadingCycleCalculator.calculateCurrentCycleRange(ReadingCycleType.EVERY_15_DAYS, referenceDate = date1)
        assertTrue(range1.labelAr.contains("1 - 15"))

        val date2 = sdf.parse("2026-10-20")!!
        val range2 = ReadingCycleCalculator.calculateCurrentCycleRange(ReadingCycleType.EVERY_15_DAYS, referenceDate = date2)
        assertTrue(range2.labelAr.contains("16 - 31"))
    }

    @Test
    fun testMonthlyCycle() {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val date = sdf.parse("2026-10-05")!!
        val range = ReadingCycleCalculator.calculateCurrentCycleRange(ReadingCycleType.MONTHLY, referenceDate = date)
        assertTrue(range.labelAr.contains("1 - 31"))
    }

    @Test
    fun testWeeklyCycle() {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val saturday = sdf.parse("2026-10-03")!! // Saturday
        val range = ReadingCycleCalculator.calculateCurrentCycleRange(ReadingCycleType.WEEKLY, weeklyStartDay = Calendar.SATURDAY, referenceDate = saturday)
        assertTrue(range.labelAr.contains("السبت"))
    }

    @Test
    fun rejectsMalformedServerCycleBoundsWithoutInventingAnInstant() {
        val invalid = listOf(
            "2026-10-29T22:00:00Z extra",
            "2026-10-29T22:00:00",
            "2026-02-30T22:00:00Z",
            "2026-10-29T22:00:00+00:00junk",
            "2026-10-29T22:00:00+00:99"
        )
        for (start in invalid) {
            assertNull(start, ReadingCycleCalculator.fromServerBounds(
                ReadingCycleType.MONTHLY, "cycle", start, "2026-11-29T22:00:00Z", "test", "Asia/Gaza"
            ))
        }
        assertNull(ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "cycle", "2026-10-29T22:00:00Z",
            "2026-11-29T22:00:00Z extra", "test", "Asia/Gaza"
        ))
    }

    @Test
    fun captureUsesOneInstantAndRetainsMinutePrecisionInsideCycle() {
        val cycle = com.example.data.CycleDateRange(
            ReadingCycleType.MONTHLY, 60_000L, 119_999L, "test", "test",
            cycleKey = "cycle"
        )
        assertNull(ReadingCycleCalculator.captureReadingInstant(cycle, 59_999L))
        assertEquals(60_000L, ReadingCycleCalculator.captureReadingInstant(cycle, 60_000L))
        assertEquals(60_000L, ReadingCycleCalculator.captureReadingInstant(cycle, 119_999L))
        assertNull(ReadingCycleCalculator.captureReadingInstant(cycle, 120_000L))
        assertNull(ReadingCycleCalculator.captureReadingInstant(cycle.copy(startMillis = 60_001L), 60_001L))
    }

    @Test
    fun subMillisecondBoundsAreRoundedInwardAndNeverAdmitAnEarlierMinute() {
        val exact = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "cycle",
            "2026-12-07T08:00:00.000000Z", "2026-12-07T08:02:00.000000Z", "test", "UTC"
        )!!
        val rounded = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "cycle",
            "2026-12-07T10:00:00.000001+02:00", "2026-12-07T10:02:00.000999+02:00", "test", "Asia/Gaza"
        )!!
        assertEquals(exact.startMillis + 1L, rounded.startMillis)
        assertEquals(exact.endMillis, rounded.endMillis)
        assertNull(ReadingCycleCalculator.captureReadingInstant(rounded, exact.startMillis))
        assertNull(ReadingCycleCalculator.captureReadingInstant(rounded, exact.startMillis + 1L))
        assertEquals(exact.startMillis + 60_000L, ReadingCycleCalculator.captureReadingInstant(rounded, exact.startMillis + 60_000L))
        assertEquals(exact.endMillis, ReadingCycleCalculator.captureReadingInstant(rounded, exact.endMillis))
        assertNull(ReadingCycleCalculator.captureReadingInstant(rounded, exact.endMillis + 1L))
    }

    @Test
    fun rejectsSubMillisecondRangeWithoutRepresentableInstant() {
        assertNull(ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "cycle",
            "2026-12-07T08:00:00.000001Z", "2026-12-07T08:00:00.000999Z", "test", "UTC"
        ))
    }

    @Test
    fun legacyReadingDatesRequireCompleteValidInput() {
        val cycle = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "cycle",
            "2026-12-01T00:00:00Z", "2026-12-31T23:59:59.999Z", "test", "UTC"
        )!!
        val invalid = listOf(
            "2026-12-07 garbage", "2026-12-07 25:00",
            "2026-12-07 08:10:99", "2026-12-07 08:10:00junk",
            "2026-12-07 08:10:00.123", "2026-02-30", "2026-12-7"
        )
        for (value in invalid) {
            assertNull(value, ReadingCycleCalculator.parseDateToTimestamp(value, "UTC"))
            assertTrue(value, !ReadingCycleCalculator.isDateInCycle(value, cycle))
        }
        assertEquals(1796601600000L, ReadingCycleCalculator.parseDateToTimestamp("2026-12-07", "UTC"))
        assertEquals(1796631000000L, ReadingCycleCalculator.parseDateToTimestamp("2026-12-07 08:10", "UTC"))
        assertEquals(1796631059000L, ReadingCycleCalculator.parseDateToTimestamp("2026-12-07 08:10:59", "UTC"))
        assertTrue(ReadingCycleCalculator.isDateInCycle("2026-12-07 08:10:59", cycle))
    }

    @Test
    fun legacyDuplicateSearchIncludesTheEntireInclusiveEndingMinute() {
        val cycle = com.example.data.CycleDateRange(
            ReadingCycleType.MONTHLY, 1796631000000L - 59_999L, 1796631000000L,
            "test", "test", timeZoneId = "UTC", cycleKey = "cycle"
        )
        for (offset in listOf(0L, 1L, 59_998L, 59_999L)) {
            val bounds = ReadingCycleCalculator.legacyDuplicateSearchBounds(
                cycle.copy(endMillis = 1796631000000L + offset)
            )
            assertEquals("2026-12-07 08:09", bounds.first)
            assertEquals("2026-12-07 08:11", bounds.second)
            assertTrue("2026-12-07 08:10" >= bounds.first && "2026-12-07 08:10" < bounds.second)
        }
        assertEquals(
            "2026-12-07 08:09" to "2026-12-07 08:12",
            ReadingCycleCalculator.legacyDuplicateSearchBounds(cycle.copy(endMillis = 1796631060000L))
        )
        assertEquals(
            "2026-12-07 10:09" to "2026-12-07 10:11",
            ReadingCycleCalculator.legacyDuplicateSearchBounds(cycle.copy(timeZoneId = "Asia/Gaza"))
        )
    }

    @Test
    fun rejectsUnknownAuthoritativeZonesAndNoncanonicalBounds() {
        for (zone in listOf("", "Asia/Unknown", " Asia/Gaza", "UTC ")) {
            assertNull(zone, ReadingCycleCalculator.fromServerBounds(
                ReadingCycleType.MONTHLY, "cycle", "2026-12-01T00:00:00Z",
                "2026-12-31T23:59:59Z", "test", zone
            ))
        }
        assertNull(ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "cycle", " 2026-12-01T00:00:00Z",
            "2026-12-31T23:59:59Z", "test", "UTC"
        ))
    }

    @Test
    fun storedReadingMinuteMatchesCycleZoneRatherThanDeviceZone() {
        val original = TimeZone.getDefault()
        try {
            val millis = 1796631000000L
            for (deviceZone in listOf("America/Los_Angeles", "Asia/Tokyo", "UTC")) {
                TimeZone.setDefault(TimeZone.getTimeZone(deviceZone))
                assertEquals("2026-12-07 08:10", ReadingCycleCalculator.formatReadingMinute(millis, "UTC"))
                assertEquals("2026-12-07 10:10", ReadingCycleCalculator.formatReadingMinute(millis, "Asia/Gaza"))
                val cycle = com.example.data.CycleDateRange(
                    ReadingCycleType.MONTHLY, millis, millis + 59_999L, "test", "test",
                    timeZoneId = "Asia/Gaza", cycleKey = "cycle"
                )
                val (start, end) = ReadingCycleCalculator.legacyDuplicateSearchBounds(cycle)
                val reading = ReadingCycleCalculator.formatReadingMinute(millis, cycle.timeZoneId)
                assertTrue(reading >= start && reading < end)
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun adjacentAuthoritativeCyclesDoNotOverlapAtYearRollover() {
        val previous = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "MONTHLY:2026-12-01",
            "2026-12-01T00:00:00+02:00", "2026-12-31T23:59:59.999999+02:00",
            "previous", "Asia/Gaza"
        )!!
        val next = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "MONTHLY:2027-01-01",
            "2026-12-31T22:00:00Z", "2027-01-31T21:59:59.999999Z",
            "next", "Asia/Gaza"
        )!!
        assertEquals(previous.endMillis + 1L, next.startMillis)
        assertNull(ReadingCycleCalculator.captureReadingInstant(previous, next.startMillis))
        assertNull(ReadingCycleCalculator.captureReadingInstant(next, previous.endMillis))
        assertEquals(next.startMillis, ReadingCycleCalculator.captureReadingInstant(next, next.startMillis))
        assertTrue(ReadingCycleCalculator.isDateInCycle("2026-12-31 23:59", previous))
        assertTrue(!ReadingCycleCalculator.isDateInCycle("2026-12-31 23:59", next))
        assertTrue(!ReadingCycleCalculator.isDateInCycle("2027-01-01 00:00", previous))
        assertTrue(ReadingCycleCalculator.isDateInCycle("2027-01-01 00:00", next))
    }

    @Test
    fun equivalentOffsetBoundsProduceIdenticalCaptureInstants() {
        val utc = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.WEEKLY, "cycle",
            "2026-12-07T08:00:00Z", "2026-12-07T08:59:59.999999Z", "test", "Asia/Gaza"
        )!!
        val offset = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.WEEKLY, "cycle",
            "2026-12-07T10:00:00+02:00", "2026-12-07T10:59:59.999999+02:00", "test", "Asia/Gaza"
        )!!
        assertEquals(utc, offset)
        for (instant in listOf(utc.startMillis - 1L, utc.startMillis, utc.endMillis, utc.endMillis + 1L)) {
            assertEquals(
                ReadingCycleCalculator.captureReadingInstant(utc, instant),
                ReadingCycleCalculator.captureReadingInstant(offset, instant)
            )
        }
    }

    @Test
    fun serverCycleBoundsPreserveCanonicalIdentityAndTimezone() {
        val range = ReadingCycleCalculator.fromServerBounds(
            ReadingCycleType.MONTHLY, "MONTHLY:2026-10-30",
            "2026-10-29T22:00:00+00:00", "2026-11-28T21:59:59.999999+00:00",
            "دورة شهرية تبدأ في 30", "Asia/Gaza"
        )
        assertTrue(range != null)
        assertEquals("MONTHLY:2026-10-30", range?.cycleKey)
        assertEquals("Asia/Gaza", range?.timeZoneId)
        assertTrue(range!!.startMillis < range.endMillis)
    }
}
