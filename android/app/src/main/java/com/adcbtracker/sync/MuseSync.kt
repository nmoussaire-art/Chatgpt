package com.adcbtracker.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.adcbtracker.App
import com.adcbtracker.data.Category
import com.adcbtracker.data.PlanStore
import com.adcbtracker.data.Prefs
import com.adcbtracker.data.TransactionRepository
import com.adcbtracker.data.TransactionWithCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** What the settings screen shows about the online copy that Muse reads. */
data class MuseStatus(
    val connected: Boolean,
    val lastSyncedAt: Long = 0,
    /** When the current Muse key was created, or null if there is none. */
    val keyCreatedAt: String? = null,
    /** Browsers currently signed in to the Dot dashboard. */
    val dotSessions: Int = 0,
    /** Whether the dashboard may make changes. Off unless the user turns it on. */
    val dotCanWrite: Boolean = false,
    /** Latest changes made from the dashboard, newest first: what and its status. */
    val dotChanges: List<Pair<String, String>> = emptyList(),
    /** Latest things Muse did, newest first: time to request. */
    val activity: List<Pair<String, String>> = emptyList(),
    val error: String? = null,
)

/**
 * Optional online copy for the Muse agent (see /server). Off until the user pairs the phone.
 * The phone stays the source of truth: it uploads its purchases, then applies the changes Muse queued.
 * SMS texts, card numbers and the credit limit are never uploaded.
 */
class MuseSync(private val context: Context, private val repo: TransactionRepository) {
    // Not in the backup (see backup_rules.xml): the key belongs to this phone.
    private val prefs: SharedPreferences = context.getSharedPreferences("muse_sync", Context.MODE_PRIVATE)
    private val mutex = Mutex()

    private val _status = MutableStateFlow(
        MuseStatus(
            connected = prefs.contains(KEY_DEVICE),
            lastSyncedAt = prefs.getLong(KEY_LAST_SYNC, 0),
            keyCreatedAt = prefs.getString(KEY_MUSE_KEY_CREATED, null),
            // Remembered, so the permission switch never reads "off" just because the app was restarted.
            dotSessions = prefs.getInt(KEY_DOT_SESSIONS, 0),
            dotCanWrite = prefs.getBoolean(KEY_DOT_WRITE, false),
        )
    )
    val status: StateFlow<MuseStatus> = _status.asStateFlow()

    var baseUrl: String = SERVER_URL

    val isConnected: Boolean get() = prefs.contains(KEY_DEVICE)

    suspend fun pair(code: String) {
        val res = request("POST", "/device/pair", JSONObject().put("code", code.trim()), key = null)
        prefs.edit().putString(KEY_DEVICE, res.getString("device_key")).apply()
        _status.value = MuseStatus(connected = true)
        sync()
    }

    /** Uploads the current data and applies whatever Muse changed. */
    suspend fun sync() = mutex.withLock {
        if (!isConnected) return@withLock
        try {
            var state = upload(emptyList())
            val pending = state.getJSONArray("pending")
            if (pending.length() > 0) {
                val changes = (0 until pending.length()).map { pending.getJSONObject(it) }
                // Saved after every change, so none is applied twice if the app stops or the confirmation below is lost.
                val done = prefs.getStringSet(KEY_APPLIED, emptySet()).orEmpty().toMutableSet()
                val conflicts = JSONArray(prefs.getString(KEY_CONFLICTS, "[]"))
                changes.filter { it.getString("id") !in done }.forEach { change ->
                    val outcome = apply(change)
                    done += change.getString("id")
                    if (outcome.skipped > 0) {
                        conflicts.put(JSONObject().put("id", change.getString("id")).put("skipped", outcome.skipped).put("total", outcome.total))
                    }
                    prefs.edit().putStringSet(KEY_APPLIED, done.toSet()).putString(KEY_CONFLICTS, conflicts.toString()).commit()
                }
                state = upload(changes.map { it.getString("id") }, conflicts)
                prefs.edit().remove(KEY_APPLIED).remove(KEY_CONFLICTS).apply()
            }
            show(state)
        } catch (e: Exception) {
            _status.value = _status.value.copy(error = messageFor(e))
            throw e
        }
    }

    /** Creates a key for Muse, replacing any earlier one. It can't be shown again later. */
    suspend fun createMuseKey(): String {
        val key = request("POST", "/device/muse-key", JSONObject()).getString("key")
        sync()
        return key
    }

    suspend fun revokeMuseKey() = show(request("DELETE", "/device/muse-key"))

    /** A one-time code that signs a browser in to the view-only dashboard. Valid for 10 minutes. */
    suspend fun createDotCode(): String {
        sync()
        return request("POST", "/device/dot-code", JSONObject()).getString("code")
    }

    /** Signs every browser out of the dashboard and cancels any unused code. */
    suspend fun revokeDot() = show(request("DELETE", "/device/dot"))

    /** Allows or stops changes from the dashboard. Stopping also cancels changes not yet on the phone. */
    suspend fun setDotWrite(allow: Boolean) = show(request(if (allow) "POST" else "DELETE", "/device/dot-write", JSONObject().takeIf { allow }))

    /** Deletes the online copy and stops syncing. */
    suspend fun disconnect() = mutex.withLock {
        request("DELETE", "/device")
        forget()
    }

    /** Stops syncing on this phone only, for when the server no longer accepts it. */
    fun forget() {
        prefs.edit().clear().apply()
        WorkManager.getInstance(context).cancelAllWorkByTag(WORK_TAG)
        _status.value = MuseStatus(connected = false)
    }

    private suspend fun upload(applied: List<String>, conflicts: JSONArray = JSONArray()): JSONObject = request(
        "POST", "/device/sync",
        JSONObject().put("snapshot", snapshot()).put("applied", JSONArray(applied)).put("conflicts", conflicts),
    )

    private suspend fun snapshot(): JSONObject {
        val transactions = JSONArray()
        repo.all().first().forEach { transactions.put(toJson(it)) }
        val categories = JSONArray()
        repo.categories.first().forEach { categories.put(JSONObject().put("id", it.id).put("name", it.name).put("icon", it.icon)) }
        val settings = JSONObject()
            .put("budget_minor", Prefs.getCycleBudgetMinor(context))
            .put("cycle_start_day", Prefs.getCycleStartDay(context))
            .put("rates", JSONObject(repo.rates.value as Map<*, *>))
            .put("separate_category_ids", JSONArray(PlanStore.parse(Prefs.getPlanSettings(context)).separate.toList()))
        return JSONObject().put("transactions", transactions).put("categories", categories).put("settings", settings)
    }

    private fun toJson(item: TransactionWithCategory): JSONObject = JSONObject()
        .put("id", museId(item.tx.dedupeKey))
        .put("ts", item.tx.tsEpochMillis)
        .put("merchant", item.tx.merchant ?: JSONObject.NULL)
        .put("location", item.tx.location ?: JSONObject.NULL)
        .put("amount_minor", item.tx.amountMinor)
        .put("currency", item.tx.currency)
        .put("aed_minor", item.aed.minor)
        .put("category_id", item.category?.id ?: JSONObject.NULL)
        .put("source", if (item.tx.source == "manual") "manual" else "card")

    /** How many parts of a change were left alone because the phone's data had been edited in the meantime. */
    private class Outcome(val skipped: Int = 0, val total: Int = 1)

    private val applied = Outcome()
    private val skipped = Outcome(skipped = 1)

    private suspend fun apply(change: JSONObject): Outcome {
        val categories = repo.categories.first()
        val categoryIds = categories.map { it.id }.toSet()
        fun idOf(json: JSONObject, key: String = "category_id"): Long? = if (json.isNull(key)) null else json.getLong(key)
        // A category deleted on the phone in the meantime counts as none.
        fun categoryOf(json: JSONObject): Long? = idOf(json)?.takeIf { it in categoryIds }
        fun nameTaken(name: String, except: Long) = categories.any { it.id != except && it.name.equals(name, ignoreCase = true) }

        return when (change.getString("type")) {
            "add_transaction" -> {
                val tx = change.getJSONObject("tx")
                repo.addManualTransaction(
                    amountMinor = tx.getLong("amount_minor"),
                    currency = tx.getString("currency"),
                    merchant = tx.getString("merchant"),
                    categoryId = categoryOf(tx),
                    epochMillis = tx.getLong("ts"),
                    dedupeKey = "muse_${change.getString("id")}",
                )
                applied
            }
            "set_category" -> {
                val target = repo.all().first().firstOrNull { museId(it.tx.dedupeKey) == change.getString("tx_id") } ?: return skipped
                val merchant = target.tx.merchant
                if (change.optBoolean("apply_to_merchant") && merchant != null) repo.mapMerchantToCategory(merchant, categoryOf(change))
                else repo.updateTransactionCategory(target.tx.id, categoryOf(change))
                applied
            }
            "set_categories" -> setCategories(change, categoryIds)
            "create_category" -> {
                val json = change.getJSONObject("category")
                val id = json.getLong("id")
                val name = json.getString("name")
                when {
                    id in categoryIds -> applied
                    nameTaken(name, id) -> skipped
                    else -> {
                        repo.insertCategory(Category(id = id, name = name, icon = json.getString("icon"), colorHex = json.getString("color")))
                        applied
                    }
                }
            }
            "rename_category" -> {
                val id = change.getLong("category_id")
                val name = change.getString("name")
                val category = categories.firstOrNull { it.id == id }
                when {
                    category == null -> skipped
                    category.name == name -> applied
                    category.name != change.getString("from") || nameTaken(name, id) -> skipped
                    else -> {
                        repo.updateCategory(category.copy(name = name))
                        applied
                    }
                }
            }
            "set_budget" -> {
                val budget = change.getLong("budget_minor")
                val current = Prefs.getCycleBudgetMinor(context)
                // "from" is what the preview showed; a budget changed on the phone since then wins.
                if (change.has("from") && current != change.getLong("from") && current != budget) {
                    skipped
                } else {
                    Prefs.setCycleBudgetMinor(context, budget)
                    applied
                }
            }
            else -> skipped
        }
    }

    private suspend fun setCategories(change: JSONObject, categoryIds: Set<Long>): Outcome {
        val to = if (change.isNull("category_id")) null else change.getLong("category_id")
        val items = change.getJSONArray("items")
        val total = maxOf(items.length(), 1)
        if (to != null && to !in categoryIds) return Outcome(total, total)

        val rows = repo.all().first()
        val byId = rows.associateBy { museId(it.tx.dedupeKey) }
        var skippedItems = 0
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val row = byId[item.getString("tx_id")]
            val from = if (item.isNull("from")) null else item.getLong("from")
            when {
                row == null -> skippedItems++
                row.category?.id == to -> Unit
                row.category?.id != from -> skippedItems++
                else -> repo.updateTransactionCategory(row.tx.id, to)
            }
        }
        if (change.optBoolean("remember")) {
            val merchant = change.getString("merchant")
            repo.rememberMerchantCategory(merchant, to)
            // Purchases captured between the preview and now are "future" ones too.
            val norm = TransactionRepository.normalizeMerchant(merchant)
            rows.filter { it.tx.createdAtEpochMillis > change.getLong("at") && TransactionRepository.normalizeMerchant(it.tx.merchant) == norm }
                .forEach { repo.updateTransactionCategory(it.tx.id, to) }
        }
        return Outcome(skippedItems, total)
    }

    private fun show(state: JSONObject) {
        val now = System.currentTimeMillis()
        val created = state.optJSONObject("muse_key")?.getString("created_at")
        prefs.edit()
            .putLong(KEY_LAST_SYNC, now)
            .putString(KEY_MUSE_KEY_CREATED, created)
            .putInt(KEY_DOT_SESSIONS, state.optJSONObject("dot")?.optInt("sessions") ?: 0)
            .putBoolean(KEY_DOT_WRITE, state.optJSONObject("dot")?.optBoolean("write") == true)
            .apply()
        val log = state.getJSONArray("activity")
        val dot = state.optJSONObject("dot")
        val changes = dot?.optJSONArray("changes") ?: JSONArray()
        _status.value = MuseStatus(
            connected = true,
            lastSyncedAt = now,
            keyCreatedAt = created,
            dotSessions = dot?.optInt("sessions") ?: 0,
            dotCanWrite = dot?.optBoolean("write") == true,
            dotChanges = (0 until changes.length()).map { i -> changes.getJSONObject(i).let { it.getString("summary") to it.getString("status") } },
            activity = (0 until log.length()).map { i -> log.getJSONObject(i).let { it.getString("at") to it.getString("action") } },
        )
    }

    class ApiException(val status: Int, message: String) : IOException(message)

    private suspend fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        key: String? = prefs.getString(KEY_DEVICE, null),
    ): JSONObject = withContext(Dispatchers.IO) {
        val c = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.instanceFollowRedirects = false
            key?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val ok = c.responseCode in 200..299
            val text = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (!ok) {
                val message = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault("Server error ${c.responseCode}")
                throw ApiException(c.responseCode, message)
            }
            JSONObject(text)
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val SERVER_URL = "https://adcb-tracker-muse.vercel.app"
        const val DASHBOARD_URL = "$SERVER_URL/dashboard"
        const val WORK_TAG = "muse_sync"

        private const val KEY_DEVICE = "device_key"
        private const val KEY_LAST_SYNC = "last_sync"
        private const val KEY_MUSE_KEY_CREATED = "muse_key_created"
        private const val KEY_DOT_SESSIONS = "dot_sessions"
        private const val KEY_DOT_WRITE = "dot_write"
        private const val KEY_APPLIED = "applied_changes"
        private const val KEY_CONFLICTS = "change_conflicts"

        /** Stable across syncs and reinstalls, and reveals nothing about the row. The server uses the same formula. */
        fun museId(dedupeKey: String): String =
            "tx_" + MessageDigest.getInstance("SHA-256").digest(dedupeKey.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)

        fun messageFor(e: Exception): String = when (e) {
            is ApiException -> e.message.orEmpty()
            is IOException -> "No connection to the server. Check your internet and try again."
            else -> e.message ?: "Something went wrong."
        }

        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Syncs shortly after a change; several changes in a row become one sync. */
        fun requestSoon(context: Context) {
            if ((context.applicationContext as? App)?.muse?.isConnected != true) return
            WorkManager.getInstance(context).enqueueUniqueWork(
                "muse_sync_now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<MuseSyncWorker>().setConstraints(online).setInitialDelay(5, TimeUnit.SECONDS).addTag(WORK_TAG).build(),
            )
        }

        /** Picks up Muse's changes even if the app isn't opened. */
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "muse_sync_periodic", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<MuseSyncWorker>(1, TimeUnit.HOURS).setConstraints(online).addTag(WORK_TAG).build(),
            )
        }
    }
}

class MuseSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? App ?: return Result.failure()
        return try {
            app.muse.sync()
            Result.success()
        } catch (e: MuseSync.ApiException) {
            if (e.status == 429 || e.status >= 500) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Result.retry()
        }
    }
}
