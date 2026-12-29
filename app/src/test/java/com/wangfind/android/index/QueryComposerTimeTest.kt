package com.wangfind.android.index

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryComposerTimeTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val newYork = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 12, 29)

    @Test fun oneMinuteIncludesAllMillisecondsOfTheSelectedMinuteForBothKindsAndAllAliases() {
        val start = Instant.parse("2026-12-29T01:30:00Z").toEpochMilli()
        val end = start + 60_000
        val expected = mapOf(
            "" to listOf(start, end), "=" to listOf(start, end),
            ">" to listOf(end), ">=" to listOf(start), "<" to listOf(start), "<=" to listOf(end)
        )
        for (field in listOf(QueryField.DATE, QueryField.MODIFIED)) {
            val column = if (field == QueryField.DATE) "event_time" else "modified"
            for (key in field.aliases) for ((op, times) in expected) {
                for (minute in listOf("2026-12-29T09:30", "2026-12-29t09:30")) {
                    val query = "$key:$op$minute"
                    assertEquals(field, QueryComposer.parts(query).single().field)
                    val parsed = SearchQuery.parse(query, shanghai, today)
                    assertEquals(query, times, parsed.values.map { it.toLong() })
                    val sql = when (op) {
                        ">", ">=" -> "$column>=?"
                        "<", "<=" -> "$column<?"
                        else -> "($column>=? AND $column<?)"
                    }
                    assertEquals(query, listOf(sql), parsed.clauses)
                }
            }
        }
    }

    @Test fun datesRemainWholeCalendarDaysAndAliasWordsAreNotTimestamps() {
        val start = Instant.parse("2026-12-28T16:00:00Z").toEpochMilli()
        for (word in listOf("今天", "today", "昨天", "yesterday")) {
            val first = if (word == "今天" || word == "today") start else start - 86_400_000
            for (text in listOf(word, "date:$word", "added:$word", "dm:$word", "修改:$word")) {
                assertEquals(text, listOf(first, first + 86_400_000),
                    SearchQuery.parse(text, shanghai, today).values.map { it.toLong() })
            }
        }
        val longDay = SearchQuery.parse("date:2026-11-01", newYork, today).values.map { it.toLong() }
        assertEquals(25L * 3_600_000, longDay.last() - longDay.first())
    }

    @Test fun nonexistentMinutesFallBackToLiteralTextAndAmbiguousMinutesUseFirstOccurrence() {
        val skipped = "date:2026-03-08t02:30"
        assertEquals(listOf(MatchTerm(MatchField.TEXT, skipped)), SearchQuery.parse(skipped, newYork, today).hints)
        val earlier = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val repeated = SearchQuery.parse("dm:2026-11-01T01:30", newYork, today)
        assertEquals(listOf(earlier, earlier + 60_000), repeated.values.map { it.toLong() })
        for (invalid in listOf("2026-02-29T10:00", "2026-03-01T24:00", "2026-03-01T10:60",
            "2026-03-01T10:00:00", "2026-03-01T10:00Z", "今天T10:00")) {
            assertNull(invalid, QueryComposer.put("", QueryField.DATE, invalid))
        }
    }

    @Test fun closedRangePreservesBothBoundsWhenOneSideIsAWholeDay() {
        val field = QueryField.MODIFIED
        val date = "2026-12-29"
        val minute = "2026-12-29T23:59"
        val raw = requireNotNull(QueryComposer.putRange("类别 dm:", field, minute, date, 1))
        assertEquals("类别 dm:>=$minute dm:<=$date", raw)
        assertEquals("类别 dm:<=$date", QueryComposer.remove(raw, 1))
        assertEquals("类别 dm:>=$minute", QueryComposer.remove(raw, 2))
        val span = SearchQuery.parse(raw, shanghai, today).values.drop(1).map { it.toLong() }
        assertEquals(60_000L, span.last() - span.first())
        assertTrue(QueryComposer.putRange("", field, minute, minute) != null)
        assertNull(QueryComposer.putRange("", field, minute, "2026-12-29T23:58"))
        assertNull(QueryComposer.putRange("", field, "2026-12-30", minute))
        assertNull(QueryComposer.putRange("", field, "今天", "昨天"))
        assertNull(QueryComposer.putRange("", QueryField.TYPE, date, date))
    }
}
