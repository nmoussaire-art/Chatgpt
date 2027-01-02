package com.adcbtracker

import com.adcbtracker.data.BudgetPlan
import com.adcbtracker.data.Category
import com.adcbtracker.data.Cycles
import com.adcbtracker.data.PlanSettings
import com.adcbtracker.data.PlanStore
import com.adcbtracker.data.PlannedPayment
import com.adcbtracker.data.Recurring
import com.adcbtracker.data.SmartPlan
import com.adcbtracker.data.TransactionEntity
import com.adcbtracker.data.TransactionWithCategory
import com.adcbtracker.data.UAE_ZONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

/** Made-up spending: a year of groceries, restaurants, rent-like bills, and a school paid separately. */
@RunWith(RobolectricTestRunner::class)
class SmartPlanTest {
    private val dining = Category(1, "Dining", "", "")
    private val groceries = Category(5, "Groceries", "", "")
    private val subs = Category(9, "Subscriptions", "", "")
    private val travel = Category(8, "Travel", "", "")
    private val school = Category(11, "Education", "", "")
    private val cats = listOf(dining, groceries, subs, travel, school)
    private val today = LocalDate.of(2026, 10, 3) // day 10 of 24 Sep - 23 Oct
    private val schoolApart = PlanSettings(separate = setOf(11))

    private var id = 0L
    private fun tx(date: LocalDate, aed: Long, c: Category?, merchant: String) = TransactionWithCategory(
        TransactionEntity(
            id = ++id, source = "sms", cardId = null, amountMinor = aed * 100, currency = "AED", merchant = merchant,
            location = null, tsEpochMillis = date.atTime(12, 0).atZone(UAE_ZONE).toInstant().toEpochMilli(),
            avlCreditLimitMinor = null, rawText = "", dedupeKey = "k$id",
        ),
        c,
    )

    /** Per cycle: 3,000 groceries, 1,500 dining, one 200 bill on the 28th and a 2,000 flight. */
    private fun history(until: LocalDate = Cycles.cycleFor(today, 24).start) = buildList {
        for (ago in 1..10) {
            val c = Cycles.cycleAgo(today, 24, ago)
            for (i in 0 until 15) {
                add(tx(c.start.plusDays(i * 2L), 200, groceries, "Market ${'a' + ago}${'a' + i}"))
                add(tx(c.start.plusDays(i * 2L), 100, dining, "Cafe ${'a' + ago}${'a' + i}"))
            }
            add(tx(c.start.plusDays(4), 200, subs, "GYM REF${ago}77"))
            add(tx(c.start.plusDays(9), 2000, travel, "Airline ${'a' + ago}"))
            if (ago == 2) add(tx(c.start.plusDays(6), 20_000, school, "The School"))
        }
    }.filter { it.tx.tsEpochMillis < until.atStartOfDay(UAE_ZONE).toInstant().toEpochMilli() }

    private fun plan(budgetAed: Long, extra: List<TransactionWithCategory> = emptyList(), settings: PlanSettings = schoolApart, saved: Long = 0) =
        SmartPlan.build(history() + extra, cats, today, 24, budgetAed * 100, 100_000, settings, saved)!!

    private fun BudgetPlan.of(c: Category) = categories.first { it.category == c }
    private fun BudgetPlan.planned() = categories.sumOf { it.plannedMinor } + reserveMinor + freeMinor
    private fun BudgetPlan.limits() = categories.sumOf { it.limitMinor } + reserveMinor + freeMinor

    @Test
    fun alwaysAddsUpToTheBudgetWhateverItIs() {
        for (budget in listOf(500L, 2_000L, 4_000L, 5_500L, 6_500L, 7_000L, 25_000L)) {
            val p = plan(budget)
            assertEquals("budget $budget", budget * 100, p.planned())
            assertEquals("budget $budget", budget * 100, p.limits())
            assertTrue(p.categories.all { it.plannedMinor >= 0 })
        }
    }

    @Test
    fun learnsTheUsualNeedAndLeavesTheRestFree() {
        val p = plan(8_000)
        assertEquals(300_000.0, p.of(groceries).plannedMinor.toDouble(), 2_000.0)
        assertEquals(150_000.0, p.of(dining).plannedMinor.toDouble(), 2_000.0)
        assertEquals(20_000L, p.of(subs).plannedMinor)
        assertTrue(p.freeMinor > 100_000)
        assertTrue(!p.isTight)
    }

    @Test
    fun aSmallerBudgetCutsFlexibleCategoriesMoreAndKeepsBills() {
        val p = plan(5_800)
        val groceryCut = 1 - p.of(groceries).plannedMinor / 300_000.0
        val diningCut = 1 - p.of(dining).plannedMinor / 150_000.0
        assertTrue("$groceryCut < $diningCut", groceryCut > 0 && diningCut > groceryCut * 2)
        assertEquals(20_000L, p.of(subs).plannedMinor)
        assertTrue(plan(6_200).of(dining).plannedMinor > p.of(dining).plannedMinor)
        assertTrue(plan(3_000).isTight)
    }

    @Test
    fun schoolIsNotCountedAnywhere() {
        val fee = tx(today, 9_000, school, "The School")
        val with = plan(6_500, listOf(fee))
        val without = plan(6_500)
        assertEquals(without.spentMinor, with.spentMinor)
        assertEquals(900_000L, with.separateSpentMinor)
        assertEquals(without.categories.map { it.limitMinor }, with.categories.map { it.limitMinor })
        assertTrue(with.categories.none { it.category == school })
        assertTrue(with.suggestions.none { it.name == "The School" })
    }

    @Test
    fun overspendingIsTakenFromElsewhereNotFromTheBudget() {
        val before = plan(6_000)
        val after = plan(6_000, listOf(tx(today, 900, groceries, "Market x"), tx(today, 900, groceries, "Market y"), tx(today, 900, groceries, "Market z"), tx(today, 600, groceries, "Market w")))
        assertTrue(after.of(groceries).isOver)
        assertEquals(600_000L, after.limits())
        assertTrue(after.of(dining).limitMinor < before.of(dining).limitMinor)
        assertTrue(after.notes.any { "Groceries" in it })
        assertEquals(0L, after.uncoveredMinor)
    }

    @Test
    fun saysSoWhenTheBudgetCanNoLongerBeKept() {
        val p = plan(6_000, listOf(tx(today, 9_500, travel, "Airline z")))
        assertTrue(p.uncoveredMinor > 0)
        assertEquals(0L, p.safePerDayMinor)
    }

    @Test
    fun whatIsLeftAddsUpToTheRemainingBudget() {
        for (extra in listOf(emptyList(), listOf(tx(today, 2_700, travel, "Airline q"), tx(today, 400, subs, "Cinema club"), tx(today, 350, dining, "Cafe q")))) {
            val p = plan(7_500, extra)
            assertEquals(750_000L - extra.sumOf { it.spendMinor }, p.leftToSpendMinor)
            assertEquals(p.leftToSpendMinor, p.categories.sumOf { it.remainingMinor } + p.reserveLeftMinor + p.freeMinor)
            assertEquals(p.leftToSpendMinor / 21, p.safePerDayMinor)
        }
    }

    @Test
    fun fixedAmountsAreKept() {
        val p = plan(5_800, settings = schoolApart.copy(locked = mapOf(1L to 150_000L)))
        assertEquals(150_000L, p.of(dining).plannedMinor)
        assertEquals(580_000L, p.planned())
        val tooMuch = plan(5_800, settings = schoolApart.copy(locked = mapOf(1L to 700_000L)))
        assertTrue(tooMuch.uncoveredMinor >= 120_000L && tooMuch.notes.any { "fixed" in it })
    }

    @Test
    fun savesForAnAnnouncedPaymentAndUsesWhatWasLeftOver() {
        val insurance = PlannedPayment("i", "Insurance", 1_200_000, today.plusMonths(2))
        val settings = schoolApart.copy(planned = listOf(insurance))
        val cycles = 3
        assertTrue(plan(12_000, settings = settings).reserveMinor >= 1_200_000 / cycles)
        assertTrue(plan(12_000, settings = settings, saved = 300_000).reserveMinor < plan(12_000, settings = settings).reserveMinor)
    }

    @Test
    fun needsOneCompleteCycle() {
        val few = listOf(tx(today.minusDays(3), 50, dining, "Cafe"))
        assertNull(SmartPlan.build(few, cats, today, 24, 100_000, 100_000, schoolApart))
        assertNull(SmartPlan.build(emptyList(), cats, today, 24, 100_000, 100_000, schoolApart))
    }

    @Test
    fun findsMonthlyBillsDespiteChangingReferences() {
        val bills = Recurring.detect(history(), today)
        val gym = bills.single()
        assertEquals("gym", Recurring.key(gym.merchant))
        assertEquals(20_000L, gym.amountMinor)
        assertEquals(LocalDate.of(2026, 9, 28), gym.nextDate)
        assertTrue(gym.isActive)
        // Not paid yet, so it stays reserved; once paid it moves to next month.
        assertEquals(20_000L, plan(6_500).of(subs).billsDueMinor)
        val paid = plan(6_500, listOf(tx(LocalDate.of(2026, 9, 28), 200, subs, "GYM REF999")))
        assertEquals(0L, paid.of(subs).billsDueMinor)
        assertEquals(20_000L, paid.of(subs).spentMinor)
    }

    @Test
    fun suggestsLastYearsBigPaymentUntilAnswered() {
        val old = tx(today.minusYears(1).plusDays(20), 5_000, travel, "Car Insurance Co")
        val all = history() + old
        fun build(s: PlanSettings) = SmartPlan.build(all, cats, today, 24, 800_000, 100_000, s)!!.suggestions.filter { "Insurance" in it.name }
        val s = build(schoolApart).single()
        assertEquals(today.plusDays(20), s.date)
        assertTrue(build(schoolApart.copy(dismissed = setOf(s.id))).isEmpty())
        assertTrue(build(schoolApart.copy(planned = listOf(PlannedPayment(s.id, s.name, s.amountMinor, s.date)))).isEmpty())
    }

    @Test
    fun settingsSurviveARestart() {
        val s = PlanSettings(setOf(11, 3), mapOf(5L to 12_300L), listOf(PlannedPayment("a", "Car", 5_000, today)), setOf("x_1"))
        assertEquals(s, PlanStore.parse(PlanStore.toJson(s)))
        assertEquals(setOf(11L), PlanStore.parse(null).separate)
        assertNotNull(PlanStore.parse("broken"))
        assertTrue(PlanStore.parse(PlanStore.toJson(PlanSettings())).separate.isEmpty())
    }
}
