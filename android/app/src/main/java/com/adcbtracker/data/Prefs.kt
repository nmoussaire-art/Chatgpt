package com.adcbtracker.data

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val DEFAULT_LARGE_EXPENSE_THRESHOLD_MINOR = 100_000L
    const val DEFAULT_CYCLE_START_DAY = 24

    private const val FILE_NAME = "adcb_tracker_prefs"
    private const val KEY_LARGE_EXPENSE_THRESHOLD_MINOR = "large_expense_threshold_minor"
    private const val KEY_LAST_CAPTURED_TX_EPOCH_MILLIS = "last_captured_tx_epoch_millis"
    private const val KEY_LAST_HEARTBEAT_EPOCH_MILLIS = "last_heartbeat_epoch_millis"
    private const val KEY_CYCLE_START_DAY = "cycle_start_day"
    private const val KEY_CYCLE_BUDGET_MINOR = "cycle_budget_minor"
    private const val KEY_MISSED_WORDING_IMPORTED = "missed_wording_imported"
    private const val KEY_RATE_PREFIX = "fx_rate_"
    private const val KEY_LARGE_EXPENSE_NOTIFY = "large_expense_notify"

    private const val KEY_PLAN_SETTINGS = "plan_settings"
    private const val KEY_PLAN_NOTIFY = "plan_notify"
    private const val KEY_PLAN_ALERTS = "plan_alerts"
    private const val KEY_CYCLE_BUDGET_PREFIX = "cycle_budget_of_"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun getLargeExpenseThresholdMinor(context: Context): Long =
        prefs(context).getLong(KEY_LARGE_EXPENSE_THRESHOLD_MINOR, DEFAULT_LARGE_EXPENSE_THRESHOLD_MINOR)

    fun setLargeExpenseThresholdMinor(context: Context, minor: Long) =
        prefs(context).edit().putLong(KEY_LARGE_EXPENSE_THRESHOLD_MINOR, minor).apply()

    fun getLastHeartbeat(context: Context): Long = prefs(context).getLong(KEY_LAST_HEARTBEAT_EPOCH_MILLIS, 0L)

    fun setLastHeartbeat(context: Context, epochMillis: Long) =
        prefs(context).edit().putLong(KEY_LAST_HEARTBEAT_EPOCH_MILLIS, epochMillis).apply()

    fun getLastCapturedTx(context: Context): Long = prefs(context).getLong(KEY_LAST_CAPTURED_TX_EPOCH_MILLIS, 0L)

    fun setLastCapturedTx(context: Context, epochMillis: Long) =
        prefs(context).edit().putLong(KEY_LAST_CAPTURED_TX_EPOCH_MILLIS, epochMillis).apply()

    /** Whether alerts skipped by versions before 2.6 have been picked up from the inbox. */
    fun isMissedWordingImported(context: Context): Boolean = prefs(context).getBoolean(KEY_MISSED_WORDING_IMPORTED, false)

    fun setMissedWordingImported(context: Context) =
        prefs(context).edit().putBoolean(KEY_MISSED_WORDING_IMPORTED, true).apply()

    /** Exchange rates (AED per unit) the user changed; everything else uses [Fx.DEFAULT_RATES]. */
    fun getCustomRates(context: Context): Map<String, Double> =
        prefs(context).all.mapNotNull { (key, value) ->
            val rate = (value as? String)?.toDoubleOrNull()
            if (key.startsWith(KEY_RATE_PREFIX) && rate != null) key.removePrefix(KEY_RATE_PREFIX) to rate else null
        }.toMap()

    /** A null [aedPerUnit] goes back to the built-in rate. */
    fun setCustomRate(context: Context, currency: String, aedPerUnit: Double?) =
        prefs(context).edit().putString(KEY_RATE_PREFIX + currency, aedPerUnit?.toString()).apply()

    /** Day of month (1-28) on which the card's billing cycle starts. */
    fun getCycleStartDay(context: Context): Int =
        prefs(context).getInt(KEY_CYCLE_START_DAY, DEFAULT_CYCLE_START_DAY).coerceIn(1, 28)

    fun setCycleStartDay(context: Context, day: Int) =
        prefs(context).edit().putInt(KEY_CYCLE_START_DAY, day.coerceIn(1, 28)).apply()

    /** Spending budget per billing cycle; 0 means no budget set. */
    fun getCycleBudgetMinor(context: Context): Long = prefs(context).getLong(KEY_CYCLE_BUDGET_MINOR, 0L)

    fun setCycleBudgetMinor(context: Context, minor: Long) =
        prefs(context).edit().putLong(KEY_CYCLE_BUDGET_MINOR, minor.coerceAtLeast(0)).apply()

    /** The budget each cycle had, keyed by the cycle's first day. */
    fun getCycleBudgets(context: Context): Map<String, Long> =
        prefs(context).all.mapNotNull { (key, value) ->
            if (key.startsWith(KEY_CYCLE_BUDGET_PREFIX) && value is Long) key.removePrefix(KEY_CYCLE_BUDGET_PREFIX) to value else null
        }.toMap()

    fun recordCycleBudget(context: Context, cycleStart: String, minor: Long) {
        val key = KEY_CYCLE_BUDGET_PREFIX + cycleStart
        if (prefs(context).getLong(key, 0L) != minor) prefs(context).edit().putLong(key, minor).apply()
    }

    /** What the user told the smart plan, as JSON; null until something is changed. */
    fun getPlanSettings(context: Context): String? = prefs(context).getString(KEY_PLAN_SETTINGS, null)

    fun setPlanSettings(context: Context, json: String) = prefs(context).edit().putString(KEY_PLAN_SETTINGS, json).apply()

    fun getPlanNotify(context: Context): Boolean = prefs(context).getBoolean(KEY_PLAN_NOTIFY, true)

    fun setPlanNotify(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_PLAN_NOTIFY, enabled).apply()

    /** True the first time [alert] is seen in the cycle starting on [cycleStart]. */
    fun claimPlanAlert(context: Context, cycleStart: String, alert: String): Boolean {
        val seen = prefs(context).getStringSet(KEY_PLAN_ALERTS, emptySet()).orEmpty().filter { it.startsWith("$cycleStart ") }.toSet()
        val id = "$cycleStart $alert"
        if (id in seen) return false
        prefs(context).edit().putStringSet(KEY_PLAN_ALERTS, seen + id).apply()
        return true
    }

    /** Post a phone notification when a captured transaction is at or above the large-expense threshold. */
    fun getLargeExpenseNotify(context: Context): Boolean = prefs(context).getBoolean(KEY_LARGE_EXPENSE_NOTIFY, true)

    fun setLargeExpenseNotify(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_LARGE_EXPENSE_NOTIFY, enabled).apply()
}
