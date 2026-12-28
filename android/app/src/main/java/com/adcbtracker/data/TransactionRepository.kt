package com.adcbtracker.data

import android.content.Context
import android.provider.Telephony
import android.util.Log
import com.adcbtracker.parser.AdcbAlertParser
import com.adcbtracker.parser.ParsedTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.Locale

class TransactionRepository(db: AppDb, customRates: Map<String, Double> = emptyMap()) {
    private val transactionDao = db.transactionDao()
    private val categoryDao = db.categoryDao()
    private val mappingDao = db.merchantCategoryMappingDao()

    val categories: Flow<List<Category>> = categoryDao.all()

    private val _rates = MutableStateFlow(Fx.DEFAULT_RATES + customRates)

    /** AED per unit of each foreign currency. */
    val rates: StateFlow<Map<String, Double>> = _rates.asStateFlow()

    fun setCustomRates(custom: Map<String, Double>) {
        _rates.value = Fx.DEFAULT_RATES + custom
    }

    /** Needs every transaction, not just the visible range: see [Fx.convertAll]. */
    private val aedAmounts: Flow<Map<Long, AedAmount>> =
        combine(transactionDao.all(), _rates) { txs, rates -> Fx.convertAll(txs, rates) }.flowOn(Dispatchers.Default)

    private fun withCategories(source: Flow<List<TransactionEntity>>): Flow<List<TransactionWithCategory>> =
        combine(source, categories, aedAmounts) { txs, cats, aed ->
            val byId = cats.associateBy { it.id }
            txs.map { TransactionWithCategory(it, it.categoryId?.let(byId::get), aed[it.id] ?: Fx.byRate(it, _rates.value)) }
        }

    fun all(): Flow<List<TransactionWithCategory>> = withCategories(transactionDao.all())

    fun since(fromMillis: Long): Flow<List<TransactionWithCategory>> = withCategories(transactionDao.since(fromMillis))

    fun inRange(start: Long, end: Long): Flow<List<TransactionWithCategory>> =
        withCategories(transactionDao.inRange(start, end))

    fun totalCount(): Flow<Int> = transactionDao.totalCount()

    fun byId(id: Long): Flow<TransactionWithCategory?> =
        withCategories(transactionDao.byId(id).map { listOfNotNull(it) }).map { it.firstOrNull() }

    fun merchantsWithCategories(): Flow<List<MerchantWithCategory>> = all().map { txs ->
        txs.filter { !it.tx.merchant.isNullOrBlank() }
            .groupBy { it.tx.merchant!!.trim().lowercase(Locale.ROOT) }
            .map { (_, list) ->
                val latest = list.first()
                MerchantWithCategory(
                    merchant = latest.tx.merchant!!,
                    transactionCount = list.size,
                    totalSpent = list.sumOf { it.spendMinor },
                    categoryId = latest.category?.id,
                    categoryName = latest.category?.name,
                    categoryIcon = latest.category?.icon,
                )
            }
            .sortedByDescending { it.transactionCount }
    }

    /**
     * Up to v2.5.1 a purchase in a currency the parser didn't know was stored with the available
     * limit as its amount, and order references were kept in merchant names. Re-reads the saved
     * alert text and corrects such rows, so a later import also recognises them as already stored.
     */
    suspend fun repairStoredTransactions(): Int {
        var repaired = 0
        transactionDao.allOnce().filter { it.source != "manual" }.forEach { tx ->
            val p = AdcbAlertParser.parse(tx.rawText) ?: return@forEach
            if (p.amountMinor == tx.amountMinor && p.currency == tx.currency && p.merchant == tx.merchant) return@forEach
            val updated = transactionDao.correct(tx.id, p.amountMinor, p.currency, p.merchant, dedupeKey(p))
            // The corrected transaction is already there (re-imported), so this row is a duplicate.
            if (updated == 0) transactionDao.delete(tx.id)
            repaired++
        }
        return repaired
    }

    private fun epochMillisOf(p: ParsedTransaction): Long = p.timestamp.atZone(UAE_ZONE).toInstant().toEpochMilli()

    private fun dedupeKey(p: ParsedTransaction): String =
        "${epochMillisOf(p)}_${p.amountMinor}_${normalizeMerchant(p.merchant)}"

    /** Returns true if the transaction was new. */
    suspend fun ingestParsed(source: String, p: ParsedTransaction): Boolean {
        val epochMillis = epochMillisOf(p)
        val merchantNorm = normalizeMerchant(p.merchant)
        val categoryId = if (merchantNorm.isNotEmpty()) mappingDao.categoryIdFor(merchantNorm) else null
        val entity = TransactionEntity(
            source = source,
            cardId = p.cardId,
            amountMinor = p.amountMinor,
            currency = p.currency,
            merchant = p.merchant,
            location = p.location,
            tsEpochMillis = epochMillis,
            avlCreditLimitMinor = p.avlCreditLimitMinor,
            rawText = p.raw,
            dedupeKey = dedupeKey(p),
            categoryId = categoryId,
        )
        return transactionDao.insertIgnore(entity) != -1L
    }

    suspend fun addManualTransaction(
        amountMinor: Long,
        currency: String,
        merchant: String,
        categoryId: Long?,
        epochMillis: Long,
        dedupeKey: String = "manual_${System.currentTimeMillis()}_$amountMinor",
    ) {
        transactionDao.insertIgnore(
            TransactionEntity(
                source = "manual",
                cardId = null,
                amountMinor = amountMinor,
                currency = currency,
                merchant = merchant.trim().ifBlank { null },
                location = null,
                tsEpochMillis = epochMillis,
                avlCreditLimitMinor = null,
                rawText = "Manual entry",
                dedupeKey = dedupeKey,
                categoryId = categoryId,
            )
        )
    }

    suspend fun deleteTransaction(id: Long) = transactionDao.delete(id)

    suspend fun deleteNonExpenseTransactions(): Int = transactionDao.deleteNonExpenses()

    suspend fun updateTransactionCategory(id: Long, categoryId: Long?) = transactionDao.updateCategory(id, categoryId)

    /** Remembers the category for this merchant and applies it to all its past transactions. */
    suspend fun mapMerchantToCategory(merchant: String, categoryId: Long?) {
        val norm = normalizeMerchant(merchant)
        if (categoryId == null) {
            mappingDao.deleteByMerchant(norm)
        } else {
            mappingDao.upsert(MerchantCategoryMapping(merchantOriginal = merchant, merchantNormalized = norm, categoryId = categoryId))
        }
        transactionDao.updateCategoryForMerchant(merchant, categoryId)
    }

    suspend fun addCategory(name: String, icon: String, colorHex: String): Long =
        categoryDao.insert(Category(name = name, icon = icon, colorHex = colorHex))

    suspend fun updateCategory(category: Category) = categoryDao.update(category)

    /** Adds a category with the id chosen elsewhere (the dashboard), ignoring it if already there. */
    suspend fun insertCategory(category: Category) {
        categoryDao.insert(category)
    }

    /** Sets the category future purchases of this merchant get, without touching existing ones. */
    suspend fun rememberMerchantCategory(merchant: String, categoryId: Long?) {
        val norm = normalizeMerchant(merchant)
        if (categoryId == null) mappingDao.deleteByMerchant(norm)
        else mappingDao.upsert(MerchantCategoryMapping(merchantOriginal = merchant, merchantNormalized = norm, categoryId = categoryId))
    }

    suspend fun deleteCategory(id: Long) = categoryDao.delete(id)

    suspend fun populateDefaultCategoriesIfNeeded() {
        if (categoryDao.count() == 0) categoryDao.insertAll(DefaultCategories.all)
    }

    suspend fun getAllForExport(): List<TransactionWithCategory> = all().first()

    data class ImportResult(
        val scanned: Int,
        val matched: Int,
        val imported: Int,
        /** Newest messages that read like card spending but couldn't be parsed. */
        val unrecognized: List<String> = emptyList(),
        val failed: Boolean = false,
    )

    /**
     * Scans the SMS inbox for ADCB alerts and stores any that are not already tracked. With
     * [onlyMissedByOldVersions], looks only at wordings that versions before 2.6 skipped, so an
     * automatic scan never brings back transactions the user deleted.
     */
    suspend fun importFromSmsInbox(context: Context, onlyMissedByOldVersions: Boolean = false): ImportResult = withContext(Dispatchers.IO) {
        var scanned = 0
        var matched = 0
        var imported = 0
        var failed = false
        val unrecognized = mutableListOf<String>()
        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI, arrayOf("address", "body"), null, null, "date DESC"
            )?.use { c ->
                val addrIdx = c.getColumnIndex("address")
                val bodyIdx = c.getColumnIndex("body")
                while (c.moveToNext()) {
                    scanned++
                    val address = if (addrIdx >= 0) c.getString(addrIdx).orEmpty() else ""
                    val body = if (bodyIdx >= 0) c.getString(bodyIdx).orEmpty() else ""
                    if (body.isBlank() || !AdcbAlertParser.looksLikeAdcbAlert(address, body)) continue
                    if (onlyMissedByOldVersions && OLD_WORDING.containsMatchIn(body)) continue
                    val parsed = AdcbAlertParser.parse(body)
                    if (parsed == null) {
                        if (unrecognized.size < 5 && AdcbAlertParser.isUnrecognizedSpending(body)) unrecognized += body
                        continue
                    }
                    matched++
                    if (ingestParsed("sms", parsed)) imported++
                }
            }
        } catch (e: Exception) {
            failed = true
            Log.e("SmsImporter", "SMS inbox scan failed", e)
        }
        ImportResult(scanned, matched, imported, unrecognized, failed)
    }

    companion object {
        private val OLD_WORDING = Regex("(?i)was\\s+used\\s+for|has\\s+been\\s+reversed")

        fun normalizeMerchant(merchant: String?): String =
            (merchant ?: "").lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()
    }
}
