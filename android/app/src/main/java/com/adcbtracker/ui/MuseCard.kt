package com.adcbtracker.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adcbtracker.App
import com.adcbtracker.sync.MuseSync
import com.adcbtracker.ui.components.AppCard
import com.adcbtracker.ui.components.SectionTitle
import com.adcbtracker.ui.theme.Amber
import com.adcbtracker.ui.theme.Coral
import com.adcbtracker.ui.theme.Emerald
import com.adcbtracker.ui.theme.TextMid
import kotlinx.coroutines.launch

/** Sign-in codes for the view-only web dashboard used by Dot in ChatGPT. */
@Composable
fun DotCard() {
    val context = LocalContext.current
    val muse = (context.applicationContext as App).muse
    val status by muse.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf<String?>(null) }
    var confirmWrite by remember { mutableStateOf(false) }

    fun run(action: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                error = MuseSync.messageFor(e)
            }
            busy = false
        }
    }

    AppCard {
        SectionTitle("Dot dashboard", "A web page of your spending for Dot in ChatGPT. View-only unless you allow changes.")
        Spacer(Modifier.height(8.dp))
        if (!status.connected) {
            Text("Turn on Online copy above first.", style = MaterialTheme.typography.bodySmall, color = TextMid)
        } else {
            SelectionContainer { Text(MuseSync.DASHBOARD_URL, style = MaterialTheme.typography.bodySmall, color = Emerald) }
            Spacer(Modifier.height(6.dp))
            Text(
                if (status.dotSessions == 0) "No browser is signed in." else "Browsers signed in: ${status.dotSessions}",
                style = MaterialTheme.typography.bodySmall,
                color = TextMid,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Allow Dot to make changes", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (status.dotCanWrite) "On: categories, expenses and budget. No deleting." else "Off: view only.",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status.dotCanWrite) Amber else TextMid,
                    )
                }
                Switch(
                    checked = status.dotCanWrite,
                    enabled = !busy,
                    onCheckedChange = { on -> if (on) confirmWrite = true else run { muse.setDotWrite(false) } },
                )
            }
            if (status.dotChanges.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("Changes from the dashboard", style = MaterialTheme.typography.labelLarge)
                status.dotChanges.forEach { (summary, state) ->
                    Text("$summary · $state", style = MaterialTheme.typography.bodySmall, color = TextMid)
                }
            }
            Spacer(Modifier.height(10.dp))
            Button(enabled = !busy, onClick = { run { code = muse.createDotCode() } }, modifier = Modifier.fillMaxWidth()) {
                Text("Create sign-in code")
            }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(enabled = !busy, onClick = { run { muse.revokeDot() } }, modifier = Modifier.fillMaxWidth()) {
                Text("Sign out and revoke all access")
            }
        }
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text("⚠ $it", style = MaterialTheme.typography.bodyMedium, color = Amber)
        }
    }

    if (confirmWrite) {
        AlertDialog(
            onDismissRequest = { confirmWrite = false },
            title = { Text("Allow changes?") },
            text = {
                Text(
                    "Any browser signed in to the dashboard will be able to create and rename categories, move transactions, add expenses " +
                        "and set your budget. Each change shows a preview first. Nothing can be deleted. You can turn this off at any time."
                )
            },
            confirmButton = { TextButton(onClick = { confirmWrite = false; run { muse.setDotWrite(true) } }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { confirmWrite = false }) { Text("Cancel") } },
        )
    }

    code?.let { value ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Sign-in code") },
            text = {
                Column {
                    Text("Type this on the dashboard page in Dot's browser. It works once, for 10 minutes. Don't send it in a chat.")
                    Spacer(Modifier.height(12.dp))
                    SelectionContainer { Text(value, style = MaterialTheme.typography.headlineSmall, color = Emerald) }
                }
            },
            confirmButton = { TextButton(onClick = { code = null; run { muse.sync() } }) { Text("Done") } },
        )
    }
}

/** Turns the online copy on and off, and manages Muse's key. */
@Composable
fun MuseCard() {
    val context = LocalContext.current
    val muse = (context.applicationContext as App).muse
    val status by muse.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var newKey by remember { mutableStateOf<String?>(null) }
    var confirmOff by remember { mutableStateOf(false) }

    fun run(action: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                error = MuseSync.messageFor(e)
            }
            busy = false
        }
    }

    @Composable
    fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = TextMid)

    AppCard {
        SectionTitle("Online copy", "Optional. Needed for the Dot dashboard below, or for Muse.")
        Spacer(Modifier.height(8.dp))
        if (!status.connected) {
            Note(
                "Turning this on copies your purchases (date, merchant, city, amount, category), categories, budget, cycle day and exchange " +
                    "rates to your private server. An assistant you give access to (and its company) receives what it reads. SMS texts, your card number and credit limit are never sent."
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text("Pairing code") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            Button(
                enabled = !busy && code.isNotBlank(),
                onClick = {
                    run {
                        muse.pair(code)
                        code = ""
                        MuseSync.schedule(context)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (busy) "Connecting…" else "Turn on") }
        } else {
            Text(
                if (status.lastSyncedAt > 0) "✓ On · synced ${ago(status.lastSyncedAt)}" else "✓ On · not synced yet",
                style = MaterialTheme.typography.bodyMedium,
                color = Emerald,
            )
            Spacer(Modifier.height(6.dp))
            Note("Muse can read your spending, change categories, add expenses and set your budget. It can't delete anything.")
            Spacer(Modifier.height(6.dp))
            Note("Server: ${MuseSync.SERVER_URL}")
            Note(status.keyCreatedAt?.let { "Muse key created ${it.take(10)}" } ?: "Muse has no key yet, so it can't see anything.")
            Spacer(Modifier.height(10.dp))
            Button(enabled = !busy, onClick = { run { newKey = muse.createMuseKey() } }, modifier = Modifier.fillMaxWidth()) {
                Text(if (status.keyCreatedAt == null) "Create Muse key" else "Replace Muse key")
            }
            Spacer(Modifier.height(4.dp))
            Row {
                OutlinedButton(enabled = !busy, onClick = { run { muse.sync() } }, modifier = Modifier.weight(1f)) { Text("Sync now") }
                if (status.keyCreatedAt != null) {
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(enabled = !busy, onClick = { run { muse.revokeMuseKey() } }, modifier = Modifier.weight(1f)) { Text("Revoke key") }
                }
            }
            if (status.activity.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("Muse activity", style = MaterialTheme.typography.labelLarge)
                status.activity.take(5).forEach { (at, action) -> Note("${at.take(16).replace('T', ' ')}  $action") }
            }
            TextButton(enabled = !busy, onClick = { confirmOff = true }) { Text("Turn off and delete online copy", color = Coral) }
        }
        (error ?: status.error)?.let {
            Spacer(Modifier.height(8.dp))
            Text("⚠ $it", style = MaterialTheme.typography.bodyMedium, color = Amber)
        }
    }

    newKey?.let { key ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Your Muse key") },
            text = {
                Column {
                    Text("Copy it now and paste it only into the secure link Muse sends you. It won't be shown again.")
                    Spacer(Modifier.height(12.dp))
                    SelectionContainer { Text(key, style = MaterialTheme.typography.bodySmall, color = Emerald) }
                }
            },
            confirmButton = { TextButton(onClick = { copySecret(context, key) }) { Text("Copy") } },
            dismissButton = { TextButton(onClick = { newKey = null }) { Text("Done") } },
        )
    }

    if (confirmOff) {
        AlertDialog(
            onDismissRequest = { confirmOff = false },
            title = { Text("Turn off Muse?") },
            text = { Text("This deletes the online copy and Muse's key. Everything on your phone stays. Muse may keep what it already read.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmOff = false
                    run {
                        try {
                            muse.disconnect()
                        } catch (e: MuseSync.ApiException) {
                            // This phone's key is no longer valid (another phone was paired), so there is nothing to delete with it.
                            if (e.status == 401) muse.forget() else throw e
                        }
                    }
                }) { Text("Turn off", color = Coral) }
            },
            dismissButton = { TextButton(onClick = { confirmOff = false }) { Text("Cancel") } },
        )
    }
}

private fun copySecret(context: Context, text: String) {
    val clip = ClipData.newPlainText("Muse key", text)
    // Keeps the key out of the clipboard preview; the constant is API 33+, the string works everywhere.
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
