package com.adcbtracker.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import android.os.Build
import com.adcbtracker.App
import com.adcbtracker.MainActivity
import com.adcbtracker.R
import com.adcbtracker.data.Cycles
import com.adcbtracker.data.HOME_CURRENCY
import com.adcbtracker.data.Prefs
import com.adcbtracker.data.UAE_ZONE
import com.adcbtracker.data.toUaeDate
import com.adcbtracker.parser.AdcbAlertParser
import com.adcbtracker.parser.ParsedTransaction
import com.adcbtracker.ui.components.formatMoney
import com.adcbtracker.ui.components.formatWhole
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDate

/** Home-screen widget: today's spend, cycle total and (if set) what's safe to spend per day. */
class SpendWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val app = context.applicationContext as? App ?: return
        val pending = goAsync()
        app.applicationScope.launch {
            try {
                SpendWidget.refresh(context)
            } finally {
                pending.finish()
            }
        }
    }
}

object SpendWidget {
    suspend fun refresh(context: Context) {
        val app = context.applicationContext as? App ?: return
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, SpendWidgetProvider::class.java))
        if (ids.isEmpty()) return

        val today = LocalDate.now(UAE_ZONE)
        val cycle = Cycles.cycleFor(today, Prefs.getCycleStartDay(context))
        val txs = app.repo.since(cycle.startMillis).first()
        val todayTotal = txs.filter { it.tx.tsEpochMillis.toUaeDate() == today }.sumOf { it.spendMinor }
        val cycleTotal = txs.sumOf { it.spendMinor }
        val budget = Prefs.getCycleBudgetMinor(context)
        val separate = app.plans.settings.value.separate
        val budgetSpent = txs.filter { it.category?.id !in separate }.sumOf { it.spendMinor }
        val plan = if (budget > 0) app.plans.current(today) else null
        val daysLeft = cycle.lengthDays - cycle.dayIndex(today)
        val footer = when {
            budget <= 0 -> "Day ${cycle.dayIndex(today) + 1} of ${cycle.lengthDays} · ${daysLeft - 1} days to statement"
            budgetSpent > budget -> "Over budget by ${formatMoney(budgetSpent - budget)}"
            else -> "Safe to spend ${formatMoney(plan?.safePerDayMinor ?: ((budget - budgetSpent) / daysLeft))}/day"
        }

        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val views = RemoteViews(context.packageName, R.layout.widget_spend).apply {
            setTextViewText(R.id.widget_today, formatMoney(todayTotal))
            setTextViewText(R.id.widget_cycle, "Cycle ${cycle.label(includeYear = false)}: ${formatMoney(cycleTotal)}")
            setTextViewText(R.id.widget_footer, footer)
            setOnClickPendingIntent(R.id.widget_root, open)
        }
        manager.updateAppWidget(ids, views)
    }
}

object LargeExpenseNotifier {
    private const val CHANNEL_ID = "large_expense"

    fun maybeNotify(context: Context, p: ParsedTransaction, rates: Map<String, Double>) {
        val threshold = Prefs.getLargeExpenseThresholdMinor(context)
        val rate = if (p.currency == HOME_CURRENCY) 1.0 else rates[p.currency] ?: 0.0
        val aedMinor = Math.round(p.amountMinor * rate * (1 + AdcbAlertParser.foreignFeePercent(p.raw) / 100))
        if (!Prefs.getLargeExpenseNotify(context) || aedMinor < threshold) return
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Large expenses", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            context, 1, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_spend)
            .setContentTitle(
                "Large expense: ${formatMoney(p.amountMinor, p.currency)}" +
                    if (p.currency == HOME_CURRENCY) "" else " (≈ ${formatMoney(aedMinor)})"
            )
            .setContentText(listOfNotNull(p.merchant, p.location).joinToString(" · ").ifBlank { "Card ${p.cardId ?: ""}" })
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(p.raw.hashCode(), n)
    }
}

/** Tells the user when the category they just spent in is running out, and what the plan did about it. */
object PlanNotifier {
    private const val CHANNEL_ID = "smart_plan"

    suspend fun maybeNotify(app: App) {
        if (!Prefs.getPlanNotify(app) || Prefs.getCycleBudgetMinor(app) <= 0) return
        val today = LocalDate.now(UAE_ZONE)
        val newest = app.repo.all().first().maxByOrNull { it.tx.id } ?: return
        val plan = app.plans.current(today) ?: return
        val c = plan.categories.firstOrNull { it.category?.id == newest.category?.id } ?: return
        val name = c.category?.name ?: "Uncategorized"
        val days = "${plan.daysLeft} day${if (plan.daysLeft == 1) "" else "s"}"
        val over = c.spentMinor + c.billsDueMinor - c.plannedMinor
        val (level, title, text) = when {
            over >= 2_000 -> Triple(
                "over", "$name is over plan by ${formatWhole(over)}",
                if (plan.uncoveredMinor > 0) "This cycle is heading over your budget." else "The plan moved money from other categories. Safe to spend: ${formatWhole(plan.safePerDayMinor)}/day.",
            )
            c.isAtRisk && c.spentMinor * 100 >= c.plannedMinor * 80 ->
                Triple("near", "$name: ${formatWhole(c.leftMinor.coerceAtLeast(0))} left for $days", "At this pace it won't last until the statement.")
            else -> return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!Prefs.claimPlanAlert(app, plan.cycle.start.toString(), "$level ${c.category?.id}")) return

        val nm = app.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Smart plan", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            app, 2, Intent(app, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_spend)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(app).notify("plan ${c.category?.id}".hashCode(), n)
    }
}
