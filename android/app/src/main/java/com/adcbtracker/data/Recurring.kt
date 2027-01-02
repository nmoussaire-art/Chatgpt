package com.adcbtracker.data

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Something that is charged every month (or every second month) around the same day. */
data class RecurringBill(
    val merchant: String,
    val category: Category?,
    /** What the next charge is expected to be. */
    val amountMinor: Long,
    val nextDate: LocalDate,
    val timesSeen: Int,
    val lastDate: LocalDate,
    val lastMinor: Long,
    /** What was usual before the last charge. */
    val usualMinor: Long,
    val transactionIds: Set<Long>,
    val isActive: Boolean,
) {
    val isLastUnusuallyHigh: Boolean get() = lastMinor >= usualMinor * 13 / 10 && lastMinor - usualMinor >= 5_000
}

object Recurring {
    /** Merchant without the order or transfer numbers that change every time ("SHOP R12345" → "shop"). */
    fun key(merchant: String?): String = (merchant ?: "").lowercase(Locale.ROOT)
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { t -> t.isNotEmpty() && t.none(Char::isDigit) }
        .take(3).joinToString(" ")

    private class Chain(first: TransactionWithCategory) {
        val items = mutableListOf(first)
        val last get() = items.last().date
        fun usual() = median(items.takeLast(4).map { it.spendMinor })
    }

    private val TransactionWithCategory.date: LocalDate get() = tx.tsEpochMillis.toUaeDate()

    /** Every series of 3+ charges, including ones that have stopped ([RecurringBill.isActive] is false). */
    fun detect(txs: List<TransactionWithCategory>, asOf: LocalDate): List<RecurringBill> =
        txs.filter { it.spendMinor > 0 && !it.date.isAfter(asOf) }
            .groupBy { key(it.tx.merchant) }
            .filter { (k, list) -> k.isNotEmpty() && list.size >= 3 }
            .flatMap { (_, list) -> chains(list.sortedBy { it.tx.tsEpochMillis }) }
            .map { toBill(it, asOf) }
            .sortedBy { it.nextDate }

    private fun chains(list: List<TransactionWithCategory>): List<Chain> {
        val months = max(1.0, ChronoUnit.DAYS.between(list.first().date, list.last().date) / 30.4 + 1)
        val perMonth = list.size / months
        // Places visited all the time (taxis, supermarkets) match "same day last month" by chance.
        if (perMonth > 4) return emptyList()
        val rare = perMonth <= 2
        fun ratio(a: Long, b: Long) = maxOf(a, b, 1L).toDouble() / maxOf(1L, minOf(a, b))
        // An unusual amount only belongs to a bill if the usual one doesn't turn up that month.
        fun usualComesToo(t: TransactionWithCategory, usual: Long) = list.any {
            it !== t && ratio(it.spendMinor, usual) <= 1.2 && abs(ChronoUnit.DAYS.between(it.date, t.date)) <= 10
        }
        val chains = mutableListOf<Chain>()
        for (t in list) {
            val best = chains.mapNotNull { c ->
                val off = listOf(1L, 2L).minOf { m ->
                    abs(ChronoUnit.DAYS.between(c.last.plusMonths(m), t.date)) + if (m == 2L) 2 else 0
                }
                val usual = c.usual()
                val ratio = ratio(t.spendMinor, usual)
                // A bill that comes once a month on its day may vary a lot (electricity); others must match closely.
                val ok = if (rare) off <= 6 && (ratio <= 1.2 || off <= 4 && ratio <= 3.5 && !usualComesToo(t, usual)) else off <= 3 && ratio <= 1.05
                if (ok) c to off + ratio * 3 else null
            }.minByOrNull { it.second }?.first
            if (best != null) best.items += t else chains += Chain(t)
        }
        return chains.filter { c ->
            val amounts = c.items.map { it.spendMinor }
            val steady = amounts.max() <= amounts.min() * 11 / 10
            c.items.size >= (if (rare && steady) 3 else 4) && c.usual() >= (if (rare && steady) 1_500 else if (rare) 10_000 else 5_000)
        }
    }

    private fun toBill(c: Chain, asOf: LocalDate): RecurringBill {
        val gaps = c.items.zipWithNext { a, b -> ChronoUnit.DAYS.between(a.date, b.date) }
        val every = if (median(gaps) > 45) 2L else 1L
        val amounts = c.items.map { it.spendMinor }
        val day = median(c.items.takeLast(5).map { it.date.dayOfMonth.toLong() }).toInt()
        val next = c.last.plusMonths(every).let { n ->
            // Keep to the usual day when the last charge was a little early or late.
            val usualDay = n.withDayOfMonth(minOf(day, n.lengthOfMonth()))
            if (abs(ChronoUnit.DAYS.between(n, usualDay)) <= 6) usualDay else n
        }
        val latest = c.items.last()
        return RecurringBill(
            merchant = latest.tx.merchant!!.trim(),
            category = latest.category,
            amountMinor = median(amounts.takeLast(3)),
            nextDate = next,
            timesSeen = c.items.size,
            lastDate = c.last,
            lastMinor = latest.spendMinor,
            usualMinor = median(amounts.dropLast(1).takeLast(6)),
            transactionIds = c.items.map { it.tx.id }.toSet(),
            isActive = !asOf.isAfter(next.plusDays(12)),
        )
    }

    fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }
}
