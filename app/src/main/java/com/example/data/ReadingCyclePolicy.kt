package com.example.data

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.*

enum class ReadingCycleType(val code: String, val titleAr: String, val descriptionAr: String) {
    WEEKLY("WEEKLY", "كل أسبوع", "أسبوعياً مع تحديد يوم بدء الدورة"),
    EVERY_10_DAYS("EVERY_10_DAYS", "كل 10 أيام (1، 11، 21)", "تقسيم الشهر إلى 3 دورات: (1-10)، (11-20)، (21-نهاية الشهر)"),
    EVERY_15_DAYS("EVERY_15_DAYS", "كل 15 يوم (1، 16)", "تقسيم الشهر إلى دورتين: (1-15)، (16-نهاية الشهر)"),
    MONTHLY("MONTHLY", "كل شهر (1 أو 30 الشهر \"عدا شهر فبراير 28\")", "دورة شهرية منتظمة تغطي دورة القراءات من بداية الشهر حتى نهايته")
}

enum class SubscriberCycleFilter(val titleAr: String) {
    ALL("الكل"),
    UNREAD_THIS_CYCLE("لم تُسجل لهذه الدورة"),
    READ_THIS_CYCLE("تمت قراءتها")
}

data class CycleDateRange(
    val cycleType: ReadingCycleType,
    val startMillis: Long,
    val endMillis: Long,
    val labelAr: String,
    val shortRangeText: String,
    val timeZoneId: String = "Asia/Gaza",
    val cycleKey: String? = null
)

object ReadingCycleCalculator {
    val ARABIC_DAYS = listOf(
        Pair(Calendar.SATURDAY, "السبت"),
        Pair(Calendar.SUNDAY, "الأحد"),
        Pair(Calendar.MONDAY, "الإثنين"),
        Pair(Calendar.TUESDAY, "الثلاثاء"),
        Pair(Calendar.WEDNESDAY, "الأربعاء"),
        Pair(Calendar.THURSDAY, "الخميس"),
        Pair(Calendar.FRIDAY, "الجمعة")
    )

    fun getDayNameAr(dayOfWeek: Int): String {
        return ARABIC_DAYS.find { it.first == dayOfWeek }?.second ?: "السبت"
    }

    private fun safeTimeZone(value: String): TimeZone {
        val requested = value.trim().ifBlank { "Asia/Gaza" }
        val resolved = TimeZone.getTimeZone(requested)
        return if (resolved.id == "GMT" && requested != "GMT" && requested != "UTC") {
            TimeZone.getTimeZone("Asia/Gaza")
        } else resolved
    }

    private fun parseServerInstant(value: String, roundStartUp: Boolean): Long? {
        val text = value
        // The server sends an explicit UTC offset; reject partial dates,
        // trailing input and missing offsets before attempting to parse.
        if (!Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})""").matches(text)) return null
        val normalized = Regex("""\.(\d+)(?=(Z|[+-]\d{2}:\d{2})$)""").replace(text) { match ->
            "." + match.groupValues[1].padEnd(3, '0').take(3)
        }
        val pattern = if (normalized.contains('.')) "yyyy-MM-dd'T'HH:mm:ss.SSSXXX" else "yyyy-MM-dd'T'HH:mm:ssXXX"
        val formatter = SimpleDateFormat(pattern, Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val position = ParsePosition(0)
        val parsed = formatter.parse(normalized, position) ?: return null
        if (position.index != normalized.length) return null
        // The stored cycle has millisecond precision. Round the inclusive
        // lower bound inward (ceil) and the upper bound inward (floor).
        // Truncating both would admit an instant before a fractional start.
        val fraction = text.substringAfter('.', "").takeWhile { it in '0'..'9' }
        val hasSubMillisecondRemainder = fraction.drop(3).any { it != '0' }
        return if (roundStartUp && hasSubMillisecondRemainder) parsed.time + 1L else parsed.time
    }

    // Do not silently substitute the device or Gaza zone for malformed
    // authoritative configuration. Legacy display parsing remains separate.
    fun canonicalTimeZone(value: String): TimeZone? {
        if (value != value.trim() || value.isBlank()) return null
        if (value !in TimeZone.getAvailableIDs() && value != "UTC" && value != "GMT") return null
        return TimeZone.getTimeZone(value)
    }

    fun formatReadingMinute(capturedAt: Long, timeZoneId: String): String {
        val zone = requireNotNull(canonicalTimeZone(timeZoneId)) { "Unknown cycle time zone" }
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = zone
        }.format(Date(capturedAt))
    }

    // Keep the existing minute precision, but never persist an upload instant
    // outside the authoritative cycle (including a sub-minute cycle boundary).
    fun captureReadingInstant(cycle: CycleDateRange, capturedAt: Long): Long? {
        if (capturedAt < 0L || capturedAt !in cycle.startMillis..cycle.endMillis) return null
        val uploadAt = capturedAt - capturedAt % 60_000L
        return uploadAt.takeIf { it in cycle.startMillis..cycle.endMillis }
    }

    // Legacy outbox timestamps are minute-local strings without a cycle key.
    // Search conservatively from the starting minute, through the entire
    // inclusive ending minute. Formatting endMillis + 1 truncates a partial
    // final minute and can miss a saved reading in that minute.
    fun legacyDuplicateSearchBounds(cycle: CycleDateRange): Pair<String, String> {
        require(cycle.startMillis >= 0L && cycle.endMillis >= cycle.startMillis)
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = TimeZone.getTimeZone(cycle.timeZoneId)
        }
        val endExclusive = Math.addExact(cycle.endMillis - cycle.endMillis % 60_000L, 60_000L)
        return formatter.format(Date(cycle.startMillis)) to formatter.format(Date(endExclusive))
    }

    fun fromServerBounds(
        type: ReadingCycleType,
        cycleKey: String,
        startAt: String,
        endAt: String,
        label: String,
        timeZoneId: String
    ): CycleDateRange? {
        val start = parseServerInstant(startAt, roundStartUp = true) ?: return null
        val end = parseServerInstant(endAt, roundStartUp = false) ?: return null
        if (cycleKey.isBlank() || cycleKey != cycleKey.trim() || start < 0L || start >= end) return null
        val zone = canonicalTimeZone(timeZoneId) ?: return null
        val display = label.ifBlank { cycleKey }
        return CycleDateRange(
            cycleType = type,
            startMillis = start,
            endMillis = end,
            labelAr = display,
            shortRangeText = display,
            timeZoneId = zone.id,
            cycleKey = cycleKey
        )
    }

    fun calculateCurrentCycleRange(
        type: ReadingCycleType,
        weeklyStartDay: Int = Calendar.SATURDAY,
        referenceDate: Date = Date()
    ): CycleDateRange {
        val cal = Calendar.getInstance()
        cal.time = referenceDate

        val displayFormat = SimpleDateFormat("d MMMM", Locale("ar"))
        val fullDisplayFormat = SimpleDateFormat("d MMMM yyyy", Locale("ar"))
        val monthYearFormat = SimpleDateFormat("MMMM yyyy", Locale("ar"))

        return when (type) {
            ReadingCycleType.WEEKLY -> {
                val currentDayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
                var diff = currentDayOfWeek - weeklyStartDay
                if (diff < 0) {
                    diff += 7
                }

                val startCal = Calendar.getInstance().apply {
                    time = referenceDate
                    add(Calendar.DAY_OF_YEAR, -diff)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }

                val endCal = Calendar.getInstance().apply {
                    time = startCal.time
                    add(Calendar.DAY_OF_YEAR, 6)
                    set(Calendar.HOUR_OF_DAY, 23)
                    set(Calendar.MINUTE, 59)
                    set(Calendar.SECOND, 59)
                    set(Calendar.MILLISECOND, 999)
                }

                val dayName = getDayNameAr(weeklyStartDay)
                val label = "دورة أسبوعية ($dayName: ${displayFormat.format(startCal.time)} - ${fullDisplayFormat.format(endCal.time)})"
                val shortText = "${displayFormat.format(startCal.time)} - ${displayFormat.format(endCal.time)}"

                CycleDateRange(
                    cycleType = type,
                    startMillis = startCal.timeInMillis,
                    endMillis = endCal.timeInMillis,
                    labelAr = label,
                    shortRangeText = shortText
                )
            }

            ReadingCycleType.EVERY_10_DAYS -> {
                val dayOfMonth = cal.get(Calendar.DAY_OF_MONTH)
                val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)

                val (startDay, endDay, labelSuffix) = when {
                    dayOfMonth in 1..10 -> Triple(1, 10, "دورة 1 - 10")
                    dayOfMonth in 11..20 -> Triple(11, 20, "دورة 11 - 20")
                    else -> Triple(21, maxDay, "دورة 21 - $maxDay")
                }

                val startCal = Calendar.getInstance().apply {
                    time = referenceDate
                    set(Calendar.DAY_OF_MONTH, startDay)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }

                val endCal = Calendar.getInstance().apply {
                    time = referenceDate
                    set(Calendar.DAY_OF_MONTH, endDay)
                    set(Calendar.HOUR_OF_DAY, 23)
                    set(Calendar.MINUTE, 59)
                    set(Calendar.SECOND, 59)
                    set(Calendar.MILLISECOND, 999)
                }

                val monthName = SimpleDateFormat("MMMM", Locale("ar")).format(referenceDate)
                val label = "$labelSuffix $monthName ${cal.get(Calendar.YEAR)}"
                val shortText = "$startDay - $endDay $monthName"

                CycleDateRange(
                    cycleType = type,
                    startMillis = startCal.timeInMillis,
                    endMillis = endCal.timeInMillis,
                    labelAr = label,
                    shortRangeText = shortText
                )
            }

            ReadingCycleType.EVERY_15_DAYS -> {
                val dayOfMonth = cal.get(Calendar.DAY_OF_MONTH)
                val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)

                val (startDay, endDay, labelSuffix) = if (dayOfMonth in 1..15) {
                    Triple(1, 15, "دورة 1 - 15")
                } else {
                    Triple(16, maxDay, "دورة 16 - $maxDay")
                }

                val startCal = Calendar.getInstance().apply {
                    time = referenceDate
                    set(Calendar.DAY_OF_MONTH, startDay)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }

                val endCal = Calendar.getInstance().apply {
                    time = referenceDate
                    set(Calendar.DAY_OF_MONTH, endDay)
                    set(Calendar.HOUR_OF_DAY, 23)
                    set(Calendar.MINUTE, 59)
                    set(Calendar.SECOND, 59)
                    set(Calendar.MILLISECOND, 999)
                }

                val monthName = SimpleDateFormat("MMMM", Locale("ar")).format(referenceDate)
                val label = "$labelSuffix $monthName ${cal.get(Calendar.YEAR)}"
                val shortText = "$startDay - $endDay $monthName"

                CycleDateRange(
                    cycleType = type,
                    startMillis = startCal.timeInMillis,
                    endMillis = endCal.timeInMillis,
                    labelAr = label,
                    shortRangeText = shortText
                )
            }

            ReadingCycleType.MONTHLY -> {
                val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)

                val startCal = Calendar.getInstance().apply {
                    time = referenceDate
                    set(Calendar.DAY_OF_MONTH, 1)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }

                val endCal = Calendar.getInstance().apply {
                    time = referenceDate
                    set(Calendar.DAY_OF_MONTH, maxDay)
                    set(Calendar.HOUR_OF_DAY, 23)
                    set(Calendar.MINUTE, 59)
                    set(Calendar.SECOND, 59)
                    set(Calendar.MILLISECOND, 999)
                }

                val label = "دورة شهر ${monthYearFormat.format(referenceDate)} (1 - $maxDay)"
                val shortText = "شهر ${monthYearFormat.format(referenceDate)}"

                CycleDateRange(
                    cycleType = type,
                    startMillis = startCal.timeInMillis,
                    endMillis = endCal.timeInMillis,
                    labelAr = label,
                    shortRangeText = shortText
                )
            }
        }
    }

    fun parseDateToTimestamp(dateStr: String?, timeZoneId: String = "Asia/Gaza"): Long? {
        if (dateStr.isNullOrBlank()) return null
        val value = dateStr.trim()
        if (value.contains('T')) return parseServerInstant(value, roundStartUp = false)
        val zone = safeTimeZone(timeZoneId)
        // Legacy dates have three supported shapes. A malformed time must
        // never fall back to a shorter date prefix and classify a reading.
        val pattern = when {
            Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""").matches(value) -> "yyyy-MM-dd HH:mm:ss"
            Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}""").matches(value) -> "yyyy-MM-dd HH:mm"
            Regex("""\d{4}-\d{2}-\d{2}""").matches(value) -> "yyyy-MM-dd"
            else -> return null
        }
        val formatter = SimpleDateFormat(pattern, Locale.US).apply {
            isLenient = false
            timeZone = zone
        }
        val position = ParsePosition(0)
        val parsed = formatter.parse(value, position) ?: return null
        return parsed.time.takeIf { position.index == value.length }
    }

    fun isDateInCycle(dateStr: String?, cycleRange: CycleDateRange): Boolean {
        val timestamp = parseDateToTimestamp(dateStr, cycleRange.timeZoneId) ?: return false
        return timestamp in cycleRange.startMillis..cycleRange.endMillis
    }

    fun isSubscriberReadInCycle(
        subscriber: SubscriberEntity,
        pendingReadings: List<PendingReadingEntity>,
        cycleRange: CycleDateRange
    ): Boolean {
        if (subscriber.hasReadingInCurrentCycle &&
            (cycleRange.cycleKey == null || subscriber.currentCycleKey == cycleRange.cycleKey)
        ) return true

        if (pendingReadings.any { reading ->
                reading.subscriberId == subscriber.id && (
                    (cycleRange.cycleKey != null && reading.readingCycleKey == cycleRange.cycleKey) ||
                        (reading.readingCycleKey == null && isDateInCycle(reading.readingDate, cycleRange))
                    )
            }) return true

        return isDateInCycle(subscriber.lastReadingDate, cycleRange)
    }
}
