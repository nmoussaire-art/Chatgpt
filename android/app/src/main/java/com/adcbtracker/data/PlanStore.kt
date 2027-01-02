package com.adcbtracker.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Keeps what the user told the smart plan and builds the plan from the current data. */
class PlanStore(private val context: Context, private val repo: TransactionRepository) {
    private val _settings = MutableStateFlow(parse(Prefs.getPlanSettings(context)))
    val settings: StateFlow<PlanSettings> = _settings.asStateFlow()

    @Synchronized
    fun update(change: (PlanSettings) -> PlanSettings) {
        val new = change(_settings.value)
        Prefs.setPlanSettings(context, toJson(new))
        _settings.value = new
    }

    /** The plan as it stands now, for the widget and alerts. */
    suspend fun current(today: LocalDate): BudgetPlan? = withContext(Dispatchers.Default) {
        build(
            repo.all().first(), repo.categories.first(), today, Prefs.getCycleStartDay(context),
            Prefs.getCycleBudgetMinor(context), Prefs.getLargeExpenseThresholdMinor(context), settings.value,
        )
    }

    fun build(
        txs: List<TransactionWithCategory>, categories: List<Category>, today: LocalDate, startDay: Int,
        budgetMinor: Long, thresholdMinor: Long, settings: PlanSettings, isPreview: Boolean = false,
    ): BudgetPlan? {
        val cycle = Cycles.cycleFor(today, startDay)
        if (!isPreview && budgetMinor > 0) Prefs.recordCycleBudget(context, cycle.start.toString(), budgetMinor)
        return SmartPlan.build(txs, categories, today, startDay, budgetMinor, thresholdMinor, settings, saved(txs, cycle, startDay, settings))
    }

    /** What was left of the budget in the cycles since the plan was first used. */
    private fun saved(txs: List<TransactionWithCategory>, current: Cycle, startDay: Int, settings: PlanSettings): Long {
        val budgets = Prefs.getCycleBudgets(context).mapKeys { LocalDate.parse(it.key) }
            .filterKeys { it.isBefore(current.start) && Cycles.cycleFor(it, startDay).start == it }
        if (budgets.isEmpty()) return 0
        val spent = txs.filter { it.category?.id !in settings.separate }
            .groupBy { Cycles.cycleFor(it.tx.tsEpochMillis.toUaeDate(), startDay).start }
        return budgets.toSortedMap().entries.fold(0L) { sum, (start, budget) ->
            (sum + budget - spent[start].orEmpty().sumOf { it.spendMinor }).coerceAtLeast(0)
        }
    }

    companion object {
        /** School is usually paid from its own budget, so it starts out separate. */
        private const val EDUCATION_ID = 11L

        fun toJson(s: PlanSettings): String = JSONObject()
            .put("separate", JSONArray(s.separate.toList()))
            .put("locked", JSONObject(s.locked.mapKeys { it.key.toString() }))
            .put("planned", JSONArray(s.planned.map {
                JSONObject().put("id", it.id).put("name", it.name).put("amount_minor", it.amountMinor).put("date", it.date.toString())
            }))
            .put("dismissed", JSONArray(s.dismissed.toList()))
            .toString()

        fun parse(json: String?): PlanSettings {
            if (json == null) return PlanSettings(separate = setOf(EDUCATION_ID))
            return runCatching {
                val o = JSONObject(json)
                val separate = o.getJSONArray("separate")
                val locked = o.getJSONObject("locked")
                val planned = o.getJSONArray("planned")
                val dismissed = o.getJSONArray("dismissed")
                PlanSettings(
                    separate = (0 until separate.length()).map { separate.getLong(it) }.toSet(),
                    locked = locked.keys().asSequence().associate { it.toLong() to locked.getLong(it) },
                    planned = (0 until planned.length()).map { planned.getJSONObject(it) }.map {
                        PlannedPayment(it.getString("id"), it.getString("name"), it.getLong("amount_minor"), LocalDate.parse(it.getString("date")))
                    },
                    dismissed = (0 until dismissed.length()).map { dismissed.getString(it) }.toSet(),
                )
            }.getOrDefault(PlanSettings(separate = setOf(EDUCATION_ID)))
        }
    }
}
