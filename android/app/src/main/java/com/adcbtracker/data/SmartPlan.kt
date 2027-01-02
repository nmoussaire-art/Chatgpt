package com.adcbtracker.data

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.pow

/** A big payment the user expects, so the plan saves for it ahead of time. */
data class PlannedPayment(val id: String, val name: String, val amountMinor: Long, val date: LocalDate)

data class PlanSettings(
    /** Paid from another budget: never counted here. */
    val separate: Set<Long> = emptySet(),
    /** Amounts the user fixed; the plan works around them. */
    val locked: Map<Long, Long> = emptyMap(),
    val planned: List<PlannedPayment> = emptyList(),
    /** Yearly suggestions the user said won't happen again. */
    val dismissed: Set<String> = emptySet(),
)

data class CategoryPlan(
    val category: Category?,
    /** Usual cost of a cycle, learned from history. */
    val usualMinor: Long,
    /** Share of the budget given at the start of the cycle. */
    val plannedMinor: Long,
    /** [plannedMinor] after money was moved between categories during the cycle. */
    val limitMinor: Long,
    val spentMinor: Long,
    /** Recurring bills of this category still to come this cycle. */
    val billsDueMinor: Long,
    val forecastMinor: Long,
    val isLocked: Boolean,
    /** Nothing but regular bills, like a monthly transfer. */
    val isBillOnly: Boolean,
) {
    /** Everything this category still has, bills to come included. */
    val remainingMinor: Long get() = (limitMinor - spentMinor).coerceAtLeast(0)
    val isUsedUp: Boolean get() = !isOver && remainingMinor < 1_000
    val leftMinor: Long get() = limitMinor - spentMinor - billsDueMinor
    val movedMinor: Long get() = limitMinor - plannedMinor
    val isOver: Boolean get() = spentMinor + billsDueMinor > plannedMinor + 1_000
    val isAtRisk: Boolean get() = !isOver && forecastMinor > limitMinor * 105 / 100 + 1_000
}

/** A big payment made about a year ago that may come back. */
data class YearlySuggestion(val id: String, val name: String, val amountMinor: Long, val date: LocalDate)

data class BusyPeriod(val cycle: Cycle, val percentAboveUsual: Int)

data class BudgetPlan(
    val cycle: Cycle,
    val budgetMinor: Long,
    val daysLeft: Int,
    /** Only what counts towards this budget. */
    val spentMinor: Long,
    val separateSpentMinor: Long,
    val separateCategories: List<Category>,
    val categories: List<CategoryPlan>,
    /** Set aside this cycle for big payments, and what such payments took so far. */
    val reserveMinor: Long,
    val bigSpentMinor: Long,
    /** Left unspent in earlier cycles; helps to cover big payments. */
    val savedBeforeMinor: Long,
    /** Budget nobody needs: can be saved. */
    val freeMinor: Long,
    /** What a usual cycle needs, big payments included. */
    val neededMinor: Long,
    val isTight: Boolean,
    val uncoveredMinor: Long,
    val billsDue: List<RecurringBill>,
    val bills: List<RecurringBill>,
    val suggestions: List<YearlySuggestion>,
    val busyPeriods: List<BusyPeriod>,
    /** What changed in the plan during this cycle. */
    val notes: List<String>,
    /** Bills that look late, higher than usual or paid twice. */
    val billNotes: List<String>,
    val learnedFromCycles: Int,
    val bigThresholdMinor: Long,
) {
    val reserveLeftMinor: Long get() = (reserveMinor - bigSpentMinor).coerceAtLeast(0)

    /** Simply what is left of the budget; the categories and the big-payments row add up to it. */
    val leftToSpendMinor: Long get() = (budgetMinor - spentMinor).coerceAtLeast(0)
    val safePerDayMinor: Long get() = leftToSpendMinor / daysLeft
}

/**
 * Shares the cycle budget between categories and keeps the shares up to date.
 *
 * Nothing is fixed: each category's need is learned from complete cycles (recent ones count more),
 * recurring bills are set aside first, and the rest is cut or left free so that the plan always
 * adds up to exactly the budget, whatever the budget is.
 */
object SmartPlan {
    private const val MAX_CYCLES = 12
    private const val DECAY = 0.8

    /** How much of a category's usual spending can be cut before it hurts. */
    private fun maxCut(c: Category?): Double {
        val n = c?.name?.lowercase().orEmpty()
        fun has(vararg words: String) = words.any { it in n }
        return when {
            has("grocer", "health", "medic", "utilit", "bill", "transport", "insurance", "rent", "educat", "school") -> 0.10
            has("deliver", "dining", "restaurant", "shopping", "entertain", "travel", "fun", "gift") -> 0.30
            else -> 0.20
        }
    }

    private val TransactionWithCategory.date: LocalDate get() = tx.tsEpochMillis.toUaeDate()

    /** What a cycle's spending is made of, once bills and big payments are told apart. */
    private class Split(txs: List<TransactionWithCategory>, billIds: Set<Long>, threshold: Long) {
        val big = txs.filter { abs(it.spendMinor) >= threshold && it.tx.id !in billIds }
        private val everyday = txs - big.toSet()
        val byCategory: Map<Long?, Long> = everyday.groupBy { it.category?.id }.mapValues { (_, l) -> l.sumOf { it.spendMinor } }
        val flexible: Map<Long?, Long> = everyday.filter { it.tx.id !in billIds }
            .groupBy { it.category?.id }.mapValues { (_, l) -> l.sumOf { it.spendMinor } }
        val flexibleTotal = flexible.values.sum()
        val bigTotal = big.sumOf { it.spendMinor }
    }

    fun build(
        all: List<TransactionWithCategory>,
        categories: List<Category>,
        today: LocalDate,
        cycleStartDay: Int,
        budgetMinor: Long,
        bigThresholdMinor: Long,
        settings: PlanSettings,
        savedBeforeMinor: Long = 0,
    ): BudgetPlan? {
        val cycle = Cycles.cycleFor(today, cycleStartDay)
        val threshold = bigThresholdMinor.coerceAtLeast(20_000)
        val counted = all.filter { it.category?.id !in settings.separate }
        val byStart = counted.groupBy { Cycles.cycleFor(it.date, cycleStartDay).start }
        val first = all.minOfOrNull { it.date } ?: return null

        // A cycle the app saw only partly would look cheap, so it isn't learned from.
        fun complete(c: Cycle) = !first.isAfter(c.start.plusDays(2))
        val pastCycles = (1..26).map { Cycles.cycleAgo(today, cycleStartDay, it) }.filter(::complete)
        if (pastCycles.isEmpty()) return null

        val before = counted.filter { it.date.isBefore(cycle.start) }
        val billsAtStart = Recurring.detect(before, cycle.start.minusDays(1))
        val billsNow = Recurring.detect(counted, today)
        // A bill that stopped is ordinary past spending and fades out like the rest.
        val pastBillIds = billsAtStart.filter { it.isActive }.flatMap { it.transactionIds }.toSet()
        val past = pastCycles.associateWith { Split(byStart[it.start].orEmpty(), pastBillIds, threshold) }
        val recent = pastCycles.take(MAX_CYCLES).map { past.getValue(it) }
        val now = Split(byStart[cycle.start].orEmpty(), pastBillIds + billsNow.filter { it.isActive }.flatMap { it.transactionIds }, threshold)

        // 1. Recurring bills expected in this cycle, per category. Fixed when the cycle starts.
        val expected = billsAtStart.filter { it.isActive && it.nextDate.isBefore(cycle.endExclusive) }
        val bills: Map<Long?, Long> = expected.groupBy { it.category?.id }.mapValues { (_, l) -> l.sumOf { it.amountMinor } }

        // 2. Everything else, learned from past cycles. What goes beyond double the average is not a habit: it
        // doesn't raise the category, but it does happen somewhere, so the same amount joins the reserve.
        val season = seasonFactor(cycle, past, cycleStartDay)
        fun average(values: List<Long>): Double {
            val weights = values.indices.map { DECAY.pow(it) }
            return values.zip(weights) { v, w -> v * w }.sum() / weights.sum()
        }
        var surprises = 0.0
        fun learned(id: Long?): Long {
            val values = recent.map { (it.flexible[id] ?: 0L).coerceAtLeast(0) }
            val mean = average(values)
            val habit = average(values.map { minOf(it, (mean * 2).toLong()) })
            surprises += mean - habit
            return (habit * season).toLong()
        }

        val ids = (recent.flatMap { it.byCategory.keys } + now.byCategory.keys + settings.locked.keys + bills.keys).toSet() - settings.separate
        val byId = categories.associateBy { it.id }
        val items = ids.filter { it == null || it in byId }.map { id ->
            Item(byId[id], bills[id] ?: 0, learned(id), settings.locked[id])
        }.filter { it.usual >= 2_000 || it.locked != null || (now.byCategory[it.category?.id] ?: 0) > 0 }

        // 3. Big payments: the usual amount per cycle (without the single largest, which is rarely typical),
        // or what the announced payments need, whichever is more.
        val bigPayments = recent.flatMap { it.big }.map { it.spendMinor }
        val largest = if (recent.size >= 6) bigPayments.maxOrNull() ?: 0 else 0
        val usualBig = ((bigPayments.sum() - largest) / recent.size).coerceAtLeast(0)
        var savings = savedBeforeMinor
        val plannedBig = settings.planned.filter { !it.date.isBefore(cycle.start) }.sortedBy { it.date }.sumOf { p ->
            val cyclesToGo = ChronoUnit.MONTHS.between(cycle.start, Cycles.cycleFor(p.date, cycleStartDay).start) + 1
            val help = minOf(savings, p.amountMinor)
            savings -= help
            (p.amountMinor - help) / cyclesToGo
        }
        val reserveNeed = maxOf(usualBig, plannedBig) + surprises.toLong()

        // 4. Make it add up to the budget.
        val needed = items.sumOf { it.usual } + reserveNeed
        val budget = if (budgetMinor > 0) budgetMinor else needed
        val share = share(items, reserveNeed, mustReserve = plannedBig, budget = budget)

        // 5. Where the cycle stands, and who pays when a category goes over.
        val daysLeft = (ChronoUnit.DAYS.between(today, cycle.endExclusive)).toInt().coerceAtLeast(1)
        val elapsed = (cycle.lengthDays - daysLeft + 1).coerceAtLeast(1)
        val paidIds = byStart[cycle.start].orEmpty().map { it.tx.id }.toSet()
        val due = billsNow.filter { it.isActive && it.nextDate.isBefore(cycle.endExclusive) && !it.nextDate.isBefore(cycle.start) }
            .filter { b -> b.lastDate.isBefore(cycle.start) || b.nextDate.isAfter(today) || b.transactionIds.none(paidIds::contains) }
        val dueBy = due.groupBy { it.category?.id }.mapValues { (_, l) -> l.sumOf { it.amountMinor } }
        val live = items.map { i ->
            val id = i.category?.id
            val spent = now.byCategory[id] ?: 0
            val usualRate = i.flexible.toDouble() / cycle.lengthDays
            // One larger purchase early on isn't a pace.
            val pace = ((now.flexible[id] ?: 0).coerceAtLeast(0).toDouble() / elapsed).coerceAtMost(usualRate * 2)
            val w = elapsed.toDouble() / cycle.lengthDays
            val rate = w * pace + (1 - w) * usualRate
            Live(i, share.amounts.getValue(i), spent, dueBy[id] ?: 0, (spent + (dueBy[id] ?: 0) + rate * (daysLeft - 1)).toLong())
        }
        val moves = rebalance(live, share, now.bigTotal, savedBeforeMinor)

        val plans = live.map { l ->
            CategoryPlan(l.item.category, l.item.usual, l.planned, l.limit, l.spent, l.due, l.forecast, l.item.locked != null, l.item.bills > 0 && l.item.flexible < l.item.usual / 10)
        }.sortedByDescending { it.plannedMinor }
        val inCycle = byStart[cycle.start].orEmpty()
        val separateSpent = all.filter { it.category?.id in settings.separate && cycle.contains(it.date) }.sumOf { it.spendMinor }

        return BudgetPlan(
            cycle = cycle,
            budgetMinor = budget,
            daysLeft = daysLeft,
            spentMinor = inCycle.sumOf { it.spendMinor },
            separateSpentMinor = separateSpent,
            separateCategories = categories.filter { it.id in settings.separate },
            categories = plans,
            reserveMinor = moves.reserve,
            bigSpentMinor = now.bigTotal.coerceAtLeast(0),
            savedBeforeMinor = savedBeforeMinor,
            freeMinor = moves.freeLeft,
            neededMinor = needed,
            isTight = share.isTight,
            uncoveredMinor = moves.uncovered,
            billsDue = due.sortedBy { it.nextDate },
            bills = billsNow.filter { it.isActive }.sortedByDescending { it.amountMinor },
            suggestions = yearly(counted, billsNow, today, maxOf(threshold, budget / 10), settings),
            busyPeriods = busyPeriods(cycle, byStart, pastCycles, cycleStartDay, leaveOut = largest),
            notes = moves.notes,
            billNotes = billNotes(billsNow, cycle, today),
            learnedFromCycles = recent.size,
            bigThresholdMinor = threshold,
        )
    }

    private class Item(val category: Category?, val bills: Long, val flexible: Long, val locked: Long?) {
        val usual get() = bills + flexible
        val maxCut = maxCut(category)
        val name get() = category?.name ?: "Uncategorized"
    }

    private class Share(val amounts: Map<Item, Long>, val reserve: Long, val free: Long, val isTight: Boolean, val fixedTooMuch: Long)

    private fun share(items: List<Item>, reserveNeed: Long, mustReserve: Long, budget: Long): Share {
        val open = items.filter { it.locked == null }
        val bills = open.sumOf { it.bills }
        val available = budget - items.sumOf { it.locked ?: 0 } - bills
        val flexible = open.sumOf { it.flexible }
        val short = flexible + reserveNeed - available

        val keep: (Item) -> Double
        val reserve: Long
        var tight = false
        if (short <= 0) {
            keep = { 1.0 }
            reserve = reserveNeed
        } else {
            // Everyone gives up a little, flexible categories more; announced payments are protected.
            val reserveCut = minOf(reserveNeed / 2, reserveNeed - mustReserve).coerceAtLeast(0)
            val room = open.sumOf { it.flexible * it.maxCut } + reserveCut
            if (short <= room) {
                val t = short / room
                keep = { 1 - it.maxCut * t }
                reserve = reserveNeed - (reserveCut * t).toLong()
            } else {
                // Not enough even so: the reserve goes first, then every category in proportion.
                tight = true
                val minimum = open.sumOf { it.flexible * (1 - it.maxCut) }
                reserve = (available - minimum).toLong().coerceIn(0, reserveNeed)
                val scale = if (minimum > 0) ((available - reserve) / minimum).coerceIn(0.0, 1.0) else 0.0
                keep = { (1 - it.maxCut) * scale }
            }
        }
        val billScale = if (bills > 0 && available < 0) ((bills + available).toDouble() / bills).coerceAtLeast(0.0) else 1.0
        // Whole dirhams read better; the rounding goes to the reserve or the free part.
        val amounts = items.associateWithTo(mutableMapOf()) { i ->
            i.locked ?: ((i.bills * billScale).toLong() + 999) / 1_000 * 1_000 + (i.flexible * keep(i)).toLong() / 1_000 * 1_000
        }
        // Rounding bills up can exceed a very small budget by a few dirhams.
        var excess = amounts.values.sum() - budget
        open.sortedByDescending { amounts.getValue(it) }.forEach { i ->
            val cut = excess.coerceIn(0, amounts.getValue(i))
            amounts[i] = amounts.getValue(i) - cut
            excess -= cut
        }
        val rest = (budget - amounts.values.sum()).coerceAtLeast(0)
        val set = if (short <= 0) minOf(reserve, rest) else rest
        return Share(amounts, set, rest - set, tight, excess.coerceAtLeast(0))
    }

    private class Live(val item: Item, val planned: Long, val spent: Long, val due: Long, val forecast: Long) {
        var limit = planned
        val left get() = (limit - spent - due).coerceAtLeast(0)
    }

    private class Moves(val notes: List<String>, val reserve: Long, val freeLeft: Long, val uncovered: Long)

    /** Money already spent can't be planned away: it is taken from where it is least needed. */
    private fun rebalance(live: List<Live>, share: Share, big: Long, savedBefore: Long): Moves {
        val over = live.associateWith { (it.spent + it.due - it.planned).coerceAtLeast(0) }.filterValues { it > 0 }
        val overBig = (big - share.reserve - savedBefore).coerceAtLeast(0)
        over.forEach { (l, amount) -> l.limit += amount }
        var need = over.values.sum() + overBig
        val from = mutableListOf<Pair<String, Long>>()

        val free = minOf(need, share.free)
        need -= free
        if (free > 0) from += "money that was free" to free

        fun take(sources: List<Live>, part: Double) {
            val room = sources.associateWith { (it.left * part).toLong() }.filterValues { it > 0 }
            val sum = room.values.sum()
            if (need <= 0 || sum <= 0) return
            val target = minOf(need, sum)
            room.forEach { (l, r) ->
                val amount = minOf(need, Math.ceil(r.toDouble() * target / sum / 1_000).toLong() * 1_000, r)
                l.limit -= amount
                need -= amount
                if (amount > 0) from += l.item.name to amount
            }
        }
        val open = live.filter { it.item.locked == null }
        take(open.filter { it.item.maxCut >= 0.2 }, 0.5)
        val reserveLeft = (share.reserve - big.coerceAtLeast(0)).coerceAtLeast(0)
        val reserve = minOf(need, reserveLeft)
        need -= reserve
        if (reserve > 0) from += "big payments" to reserve
        take(open, 1.0)

        val notes = mutableListOf<String>()
        val worthTelling = over.filterValues { it > 1_000 }
        if (worthTelling.isNotEmpty() || overBig > 1_000) {
            val who = (worthTelling.entries.sortedByDescending { it.value }.map { it.key.item.name } +
                listOfNotNull(if (overBig > 0) "big payments" else null))
            val wentOver = "${listed(who).replaceFirstChar(Char::uppercase)} went over"
            val sources = from.groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }.entries.sortedByDescending { it.value }
            notes += if (sources.isEmpty()) "$wentOver." else "$wentOver, so there is now less for ${listed(sources.take(3).map { it.key })}."
        }
        if (need > 100) {
            notes += "${aed(need)} can't be covered any more: this cycle will go over your budget."
        }
        if (share.fixedTooMuch > 0) notes += "The amounts you fixed are ${aed(share.fixedTooMuch)} more than the whole budget."
        return Moves(notes, share.reserve + overBig - reserve, share.free - free, need + share.fixedTooMuch)
    }

    private fun listed(items: List<String>) =
        if (items.size < 2) items.joinToString() else items.dropLast(1).joinToString(", ") + " and " + items.last()

    private fun aed(minor: Long) = "AED %,d".format(java.util.Locale.US, Math.round(minor / 100.0))

    /**
     * How much more the same period cost in earlier years than the cycles around it. One year is weak
     * evidence, so it moves the plan only a third of the way; each further year counts more.
     */
    private fun seasonFactor(cycle: Cycle, past: Map<Cycle, Split>, startDay: Int): Double {
        val list = past.entries.toList() // newest first, consecutive cycles
        val ratios = listOf(12, 24).mapNotNull { ago ->
            val i = list.indexOfFirst { it.key.start == Cycles.cycleAgo(cycle.start, startDay, ago).start }
            if (i < 0) return@mapNotNull null
            val around = (i - 3..i + 3).filter { it != i }.mapNotNull { list.getOrNull(it)?.value?.flexibleTotal }
            val mean = around.average()
            if (around.size < 4 || mean <= 0) null else list[i].value.flexibleTotal / mean
        }
        if (ratios.isEmpty()) return 1.0
        val trust = ratios.size / (ratios.size + 2.0)
        return (1 + trust * (ratios.average() - 1)).coerceIn(1.0, 1.3)
    }

    /** Coming cycles that were clearly more expensive last year. */
    private fun busyPeriods(current: Cycle, byStart: Map<LocalDate, List<TransactionWithCategory>>, past: List<Cycle>, startDay: Int, leaveOut: Long): List<BusyPeriod> {
        val totals = past.take(13).associate { c ->
            c.start to byStart[c.start].orEmpty().filter { leaveOut == 0L || it.spendMinor != leaveOut }.sumOf { it.spendMinor }
        }
        val usual = Recurring.median(totals.values.toList())
        if (totals.size < 6 || usual <= 0) return emptyList()
        return (0L..3L).mapNotNull { ahead ->
            val target = Cycles.cycleFor(current.start.plusMonths(ahead), startDay)
            val lastYear = totals[Cycles.cycleFor(target.start.minusYears(1), startDay).start] ?: return@mapNotNull null
            val percent = ((lastYear - usual) * 100 / usual).toInt()
            if (percent >= 15) BusyPeriod(target, percent) else null
        }
    }

    private fun yearly(
        txs: List<TransactionWithCategory>, bills: List<RecurringBill>, today: LocalDate, threshold: Long, settings: PlanSettings,
    ): List<YearlySuggestion> {
        val billIds = bills.flatMap { it.transactionIds }.toSet()
        val billKeys = bills.filter { it.isActive }.map { Recurring.key(it.merchant) }.toSet()
        return txs.asSequence()
            .filter { it.spendMinor >= threshold && it.tx.id !in billIds && Recurring.key(it.tx.merchant) !in billKeys + "" }
            // Nobody plans last year's hospital visit.
            .filter { c -> c.category?.name?.lowercase().orEmpty().let { "health" !in it && "medic" !in it } }
            .map { YearlySuggestion("${Recurring.key(it.tx.merchant)}_${it.date}", it.tx.merchant!!.trim(), it.spendMinor, it.date.plusYears(1)) }
            .filter { it.date in today..today.plusDays(100) && it.id !in settings.dismissed }
            .filter { s -> settings.planned.none { it.id == s.id } }
            .sortedByDescending { it.amountMinor }.take(3).sortedBy { it.date }.toList()
    }

    private fun billNotes(bills: List<RecurringBill>, cycle: Cycle, today: LocalDate): List<String> {
        val active = bills.filter { it.isActive }
        val high = active.filter { it.isLastUnusuallyHigh && !it.lastDate.isBefore(cycle.start.minusDays(7)) }
            .map { "${it.merchant} was ${aed(it.lastMinor)}, usually ${aed(it.usualMinor)}." }
        val late = active.filter { today.isAfter(it.nextDate.plusDays(3)) && it.amountMinor >= 5_000 }
            .map { "${it.merchant} (${aed(it.amountMinor)}) usually arrives by now but hasn't yet." }
        val twice = active.groupBy { Recurring.key(it.merchant) }.filterValues { l -> l.size > 1 && l.map { it.category?.id }.distinct().size == 1 }
            .values.filter { l -> l.maxOf { it.amountMinor } <= l.minOf { it.amountMinor } * 11 / 10 }
            .map { l -> "You pay ${l.first().merchant} ${l.size} times a month (${l.joinToString(" + ") { aed(it.amountMinor) }}). Is that intended?" }
        return high + late + twice
    }
}
