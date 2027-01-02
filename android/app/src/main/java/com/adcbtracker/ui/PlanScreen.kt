package com.adcbtracker.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adcbtracker.data.BudgetPlan
import com.adcbtracker.data.CategoryPlan
import com.adcbtracker.data.PlannedPayment
import com.adcbtracker.data.Prefs
import com.adcbtracker.data.RecurringBill
import com.adcbtracker.data.UAE_ZONE
import com.adcbtracker.ui.components.AppCard
import com.adcbtracker.ui.components.CategoryBadge
import com.adcbtracker.ui.components.Pill
import com.adcbtracker.ui.components.ProgressBar
import com.adcbtracker.ui.components.SectionTitle
import com.adcbtracker.ui.components.formatWhole
import com.adcbtracker.ui.theme.Amber
import com.adcbtracker.ui.theme.Coral
import com.adcbtracker.ui.theme.Emerald
import com.adcbtracker.ui.theme.Ink2
import com.adcbtracker.ui.theme.TextMid
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val BUDGET_STEP_MINOR = 50_000L
private val dayMonth: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.US)
private val dayMonthYear: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)

/** Short version for Home: what is left and which categories need attention. */
@Composable
fun PlanCard(plan: BudgetPlan, hasBudget: Boolean, onClick: () -> Unit) {
    AppCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionTitle("Smart plan")
                Text(
                    if (hasBudget) "${formatWhole(plan.leftToSpendMinor)} free to spend, ${plan.daysLeft} day${if (plan.daysLeft == 1) "" else "s"} left"
                    else "You usually need about ${formatWhole(plan.neededMinor)}. Tap to set a budget.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMid,
                )
            }
            Text("›", style = MaterialTheme.typography.headlineMedium, color = Emerald)
        }
        val shown = (plan.categories.filter { it.isOver || it.isAtRisk } + plan.categories.filter { it.plannedMinor > 0 && it.leftMinor > 0 })
            .distinct().take(4)
        shown.forEach {
            Spacer(Modifier.height(12.dp))
            CategoryPlanRow(it, compact = true)
        }
    }
}

@Composable
private fun CategoryPlanRow(c: CategoryPlan, compact: Boolean = false, onClick: (() -> Unit)? = null) {
    val used = c.spentMinor + c.billsDueMinor
    val color = when {
        c.isOver -> Coral
        c.isAtRisk -> Amber
        else -> Emerald
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = if (compact) 0.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CategoryBadge(c.category, size = 34)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row {
                Text(
                    c.category?.name ?: "Uncategorized", style = MaterialTheme.typography.labelLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        c.isOver -> "${formatWhole(used - c.plannedMinor)} over"
                        c.leftMinor <= 0 -> "All used"
                        else -> "${formatWhole(c.leftMinor)} left"
                    },
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = color,
                )
            }
            Spacer(Modifier.height(6.dp))
            ProgressBar(if (c.limitMinor > 0) used.toFloat() / c.limitMinor else 1f, color)
            if (!compact) {
                Spacer(Modifier.height(4.dp))
                val details = listOfNotNull(
                    "${formatWhole(c.spentMinor)} of ${formatWhole(c.plannedMinor)}",
                    if (c.billsDueMinor > 0) "${formatWhole(c.billsDueMinor)} in bills to come" else null,
                    if (c.movedMinor <= -2_000) "${formatWhole(-c.movedMinor)} moved to other categories" else null,
                    if (c.isAtRisk) "may not last the cycle" else null,
                    if (c.isLocked) "fixed by you" else null,
                )
                Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = TextMid)
            }
        }
    }
}

@Composable
fun PlanScreen(vm: MainViewModel, onBack: () -> Unit) {
    val shown by vm.shownPlan.collectAsStateWithLifecycle()
    val budget by vm.budget.collectAsStateWithLifecycle()
    val tried by vm.tryBudget.collectAsStateWithLifecycle()
    val categories by vm.categories.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<CategoryPlan?>(null) }
    var addingPayment by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { vm.tryBudget(null) } }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                Text("Smart plan", style = MaterialTheme.typography.headlineMedium)
            }
        }
        val plan = shown ?: return@LazyColumn

        item { BudgetCard(vm, plan, budget, tried) }

        if (plan.notes.isNotEmpty()) item {
            AppCard {
                SectionTitle("Worth knowing")
                plan.notes.forEach {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        item {
            AppCard {
                SectionTitle("Categories", "Learned from your last ${plan.learnedFromCycles} cycle${if (plan.learnedFromCycles == 1) "" else "s"}. Tap one to change it.")
                Spacer(Modifier.height(8.dp))
                plan.categories.forEach { c -> CategoryPlanRow(c) { editing = c } }
            }
        }

        item { BigPaymentsCard(vm, plan) { addingPayment = true } }

        if (plan.bills.isNotEmpty()) item { BillsCard(plan) }

        if (plan.busyPeriods.isNotEmpty()) item {
            AppCard {
                SectionTitle("Expensive periods", "These cost more than usual last year")
                plan.busyPeriods.forEach {
                    Spacer(Modifier.height(8.dp))
                    LabelValue(it.cycle.label(includeYear = false), "+${it.percentAboveUsual}%", Amber)
                }
            }
        }

        item {
            SeparateCard(vm, plan, categories)
        }

        item { AlertsCard() }
    }

    editing?.let { CategoryPlanDialog(vm, it, shown) { editing = null } }
    if (addingPayment) PaymentDialog(onDismiss = { addingPayment = false }) { p ->
        vm.updatePlan { it.copy(planned = it.planned + p) }
        addingPayment = false
    }
}

@Composable
private fun BudgetCard(vm: MainViewModel, plan: BudgetPlan, budget: Long, tried: Long?) {
    val amount = tried ?: if (budget > 0) budget else plan.budgetMinor
    var typing by remember { mutableStateOf(false) }
    AppCard {
        Text("BUDGET FOR ${plan.cycle.label(includeYear = false).uppercase(Locale.US)}", style = MaterialTheme.typography.labelMedium, color = TextMid)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { vm.tryBudget((amount - BUDGET_STEP_MINOR).coerceAtLeast(BUDGET_STEP_MINOR)) }) { Text("−") }
            Text(
                formatWhole(amount),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { typing = true }.padding(vertical = 8.dp),
            )
            OutlinedButton(onClick = { vm.tryBudget(amount + BUDGET_STEP_MINOR) }) { Text("+") }
        }
        if (amount != budget) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Not saved yet", style = MaterialTheme.typography.bodySmall, color = Amber, modifier = Modifier.weight(1f))
                if (budget > 0) TextButton(onClick = { vm.tryBudget(null) }) { Text("Undo") }
                Button(onClick = { vm.setBudget(amount); vm.tryBudget(null) }) { Text("Use this") }
            }
        }
        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = Ink2)
        Spacer(Modifier.height(10.dp))
        LabelValue("Spent", formatWhole(plan.spentMinor))
        LabelValue("Bills to come", formatWhole(plan.categories.sumOf { it.billsDueMinor }))
        LabelValue("Set aside for big payments", formatWhole(plan.reserveLeftMinor))
        LabelValue("Free to spend", formatWhole(plan.leftToSpendMinor), Emerald)
        LabelValue("Per day, ${plan.daysLeft} day${if (plan.daysLeft == 1) "" else "s"} left", formatWhole(plan.safePerDayMinor), Emerald)
        Spacer(Modifier.height(8.dp))
        val gap = plan.neededMinor - plan.budgetMinor
        Text(
            when {
                plan.isTight -> "You usually need about ${formatWhole(plan.neededMinor)}. This budget is ${formatWhole(gap)} lower, so every category is cut hard. It will be difficult to keep."
                gap > 2_000 -> "You usually need about ${formatWhole(plan.neededMinor)}, so the plan saves ${formatWhole(gap)}, mostly on things you can cut back."
                else -> "You usually need about ${formatWhole(plan.neededMinor)}, so this budget fits." +
                    if (plan.freeMinor > 2_000) " ${formatWhole(plan.freeMinor)} isn't needed and can be saved." else ""
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (plan.isTight) Coral else TextMid,
        )
    }
    if (typing) AmountDialog("Budget per cycle", amount, onDismiss = { typing = false }) { if (it > 0) vm.tryBudget(it); typing = false }
}

@Composable
private fun LabelValue(label: String, value: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = TextMid, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = color)
    }
}

@Composable
private fun BigPaymentsCard(vm: MainViewModel, plan: BudgetPlan, onAdd: () -> Unit) {
    val settings by vm.planSettings.collectAsStateWithLifecycle()
    AppCard {
        SectionTitle("Big payments", "One-off payments of ${formatWhole(plan.bigThresholdMinor)} or more, like flights or insurance")
        Spacer(Modifier.height(8.dp))
        LabelValue("Set aside this cycle", formatWhole(plan.reserveMinor))
        LabelValue("Paid so far", formatWhole(plan.bigSpentMinor))
        if (plan.savedBeforeMinor > 0) LabelValue("Left over from earlier cycles", formatWhole(plan.savedBeforeMinor))
        settings.planned.filter { !it.date.isBefore(plan.cycle.start) }.sortedBy { it.date }.forEach { p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${formatWhole(p.amountMinor)} on ${p.date.format(dayMonthYear)}", style = MaterialTheme.typography.bodySmall, color = TextMid)
                }
                TextButton(onClick = { vm.updatePlan { s -> s.copy(planned = s.planned.filter { it.id != p.id }) } }) { Text("Remove") }
            }
        }
        plan.suggestions.forEach { s ->
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = Ink2)
            Spacer(Modifier.height(10.dp))
            Text("Last year you paid ${s.name} ${formatWhole(s.amountMinor)} around ${s.date.format(dayMonth)}. Will it come again?", style = MaterialTheme.typography.bodyMedium)
            Row {
                TextButton(onClick = {
                    vm.updatePlan { it.copy(planned = it.planned + PlannedPayment(s.id, s.name, s.amountMinor, s.date)) }
                }) { Text("Yes, save for it") }
                TextButton(onClick = { vm.updatePlan { it.copy(dismissed = it.dismissed + s.id) } }) { Text("No") }
            }
        }
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onAdd) { Text("Add a payment you expect") }
    }
}

@Composable
private fun BillsCard(plan: BudgetPlan) {
    AppCard {
        SectionTitle("Regular bills", "Found in your history. Money for them is kept aside.")
        val due = plan.billsDue.toSet()
        plan.bills.sortedBy { it.nextDate }.forEach { b -> BillRow(b, b in due) }
    }
}

@Composable
private fun BillRow(b: RecurringBill, isDue: Boolean) {
    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        CategoryBadge(b.category, size = 30)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(b.merchant, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Around ${b.nextDate.format(dayMonth)}", style = MaterialTheme.typography.bodySmall, color = TextMid)
        }
        if (isDue) {
            Pill("This cycle", Amber)
            Spacer(Modifier.width(8.dp))
        }
        Text(formatWhole(b.amountMinor), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeparateCard(vm: MainViewModel, plan: BudgetPlan, categories: List<com.adcbtracker.data.Category>) {
    AppCard {
        SectionTitle("Separate budgets", "Selected categories don't count in this budget or plan, like school paid from other money.")
        if (plan.separateSpentMinor != 0L) {
            Spacer(Modifier.height(6.dp))
            LabelValue("Spent there this cycle", formatWhole(plan.separateSpentMinor))
        }
        Spacer(Modifier.height(8.dp))
        val separate = plan.separateCategories.map { it.id }.toSet()
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            categories.sortedByDescending { it.id in separate }.forEach { c ->
                FilterChip(
                    selected = c.id in separate,
                    onClick = { vm.updatePlan { it.copy(separate = if (c.id in it.separate) it.separate - c.id else it.separate + c.id) } },
                    label = { Text("${c.icon} ${c.name}") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Emerald.copy(alpha = 0.25f), selectedLabelColor = Emerald,
                    ),
                )
            }
        }
    }
}

@Composable
private fun AlertsCard() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(Prefs.getPlanNotify(context)) }
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Plan alerts", style = MaterialTheme.typography.titleMedium)
                Text("Notify me when a category is running out or goes over", style = MaterialTheme.typography.bodySmall, color = TextMid)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = on, onCheckedChange = { on = it; Prefs.setPlanNotify(context, it) })
        }
    }
}

@Composable
private fun CategoryPlanDialog(vm: MainViewModel, c: CategoryPlan, plan: BudgetPlan?, onDismiss: () -> Unit) {
    val id = c.category?.id
    var text by remember { mutableStateOf((c.plannedMinor / 100).toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(c.category?.name ?: "Uncategorized") },
        text = {
            Column {
                Text("You usually spend about ${formatWhole(c.usualMinor)} per cycle.", style = MaterialTheme.typography.bodyMedium)
                if (id != null) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it.filter(Char::isDigit).take(7) },
                        label = { Text("Fixed amount (AED)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("The plan keeps this amount and adjusts the other categories around it.", style = MaterialTheme.typography.bodySmall, color = TextMid)
                    if (c.isLocked) TextButton(onClick = { vm.updatePlan { it.copy(locked = it.locked - id) }; onDismiss() }) { Text("Back to automatic") }
                }
                if (plan != null) TextButton(onClick = { onDismiss(); vm.openCategory(id, plan.cycle) }) { Text("See transactions") }
            }
        },
        confirmButton = {
            if (id != null) TextButton(
                enabled = text.isNotEmpty(),
                onClick = { vm.updatePlan { it.copy(locked = it.locked + (id to text.toLong() * 100)) }; onDismiss() },
            ) { Text("Fix amount") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun AmountDialog(title: String, initialMinor: Long, onDismiss: () -> Unit, onDone: (Long) -> Unit) {
    var text by remember { mutableStateOf((initialMinor / 100).toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter(Char::isDigit).take(7) },
                label = { Text("Amount (AED)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = { TextButton(enabled = text.isNotEmpty(), onClick = { onDone(text.toLong() * 100) }) { Text("Try it") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PaymentDialog(onDismiss: () -> Unit, onAdd: (PlannedPayment) -> Unit) {
    var name by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(LocalDate.now(UAE_ZONE).plusMonths(1)) }
    var picking by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Payment you expect") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it.take(60) }, label = { Text("What for") }, singleLine = true)
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it.filter(Char::isDigit).take(7) },
                    label = { Text("Amount (AED)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                OutlinedButton(onClick = { picking = true }) { Text("Due ${date.format(dayMonthYear)}") }
                Text("The plan saves a part of it every cycle until then.", style = MaterialTheme.typography.bodySmall, color = TextMid)
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && (amount.toLongOrNull() ?: 0) > 0,
                onClick = { onAdd(PlannedPayment("own_${System.currentTimeMillis()}", name.trim(), amount.toLong() * 100, date)) },
            ) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    if (picking) {
        // The picker works in UTC days.
        val state = rememberDatePickerState(initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { date = LocalDate.ofEpochDay(Math.floorDiv(it, 86_400_000L)) }
                    picking = false
                }) { Text("OK") }
            },
        ) { DatePicker(state) }
    }
}
