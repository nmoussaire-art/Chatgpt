package com.adcbtracker

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.adcbtracker.data.AedAmount
import com.adcbtracker.data.AppDb
import com.adcbtracker.data.Fx
import com.adcbtracker.data.Stats
import com.adcbtracker.data.TransactionEntity
import com.adcbtracker.data.TransactionRepository
import com.adcbtracker.parser.AdcbAlertParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CurrencyTest {
    private fun sms(amount: String, time: String, merchant: String, limit: String) =
        "Credit Card XX1332 was used for $amount on 01/10/2026 $time at $merchant, X-US. Available limit AED$limit"

    private fun repo() = TransactionRepository(
        Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDb::class.java).build()
    )

    @Test
    fun unlistedCurrencyDoesNotPickUpTheAvailableLimit() {
        val p = AdcbAlertParser.parse(sms("TRY1,500.00", "10:00:00", "MIGROS", "51220.40"))!!
        assertEquals("TRY", p.currency)
        assertEquals(150_000L, p.amountMinor)
        assertEquals(5_122_040L, p.avlCreditLimitMinor)
        val reversal = AdcbAlertParser.parse("Your Cr.Card XX1332 txn of CHF20.00 on 01/10/2026 10:00:00 has been reversed by NOON, DUBAI-AE. Avl.Cr.limit is AED1,000.00")!!
        assertEquals("CHF" to -2000L, reversal.currency to reversal.amountMinor)
    }

    @Test
    fun parsesUsedForWordingWithForeignFee() {
        val p = AdcbAlertParser.parse(
            "Credit Card XXX1332 used for AED2355.00 (+2.99% foreign txn fee) on\n10/12/2026 16:53:35 at AIRBNB * HMSQQYT8MB,003-570-4465-GB. Avl. Cr.limit AED39008.97"
        )!!
        assertEquals("AIRBNB", p.merchant)
        assertEquals("GB", p.location)
        assertEquals("XXX1332", p.cardId)
        assertEquals(235_500L, p.amountMinor)
        assertEquals(3_900_897L, p.avlCreditLimitMinor)
        assertEquals(2.99, AdcbAlertParser.foreignFeePercent(p.raw), 0.0)
        // Real merchant names with a star stay as they are.
        assertEquals("Qlub*Batroun", AdcbAlertParser.parse(sms("AED1.00", "10:00:00", "Qlub*Batroun", "1.00"))!!.merchant)
        assertEquals("TAP*MEDG AE", AdcbAlertParser.parse(sms("AED1.00", "10:00:00", "TAP*MEDG AE", "1.00"))!!.merchant)
    }

    @Test
    fun readsForeignFeeInOtherPhrasings() {
        listOf("(+2.99% foreign txn fee)", "(+ 2.99 % foreign transaction fee)", "plus foreign fee of 2.99%", "(2.99% fees)")
            .forEach { fee ->
                assertEquals(fee, 2.99, AdcbAlertParser.foreignFeePercent("used for AED10.00 $fee on"), 0.0)
            }
        assertEquals(0.0, AdcbAlertParser.foreignFeePercent("used for AED10.00 on 01/10/2026 at 50% OFF STORE, DUBAI-AE."), 0.0)
    }

    @Test
    fun otherMessagesAreNotSpending() {
        val otp = "To complete your transaction at INFINITE SPORTS L.L.C on your ADCB Card XXX1332, please go to the app"
        val declined = "Credit Card XXX1332 used for AED20.00 on 10/12/2026 16:53:35 at NOON,DUBAI-AE. was declined. Avl. Cr.limit AED39008.97"
        listOf(otp, declined).forEach {
            assertNull(AdcbAlertParser.parse(it))
            assertFalse(AdcbAlertParser.isUnrecognizedSpending(it))
        }
        assertTrue(AdcbAlertParser.isUnrecognizedSpending("AED20.00 spent on your Credit Card XXX1332 at NOON"))
    }

    @Test
    fun totalsAreInAed() = runBlocking {
        val repo = repo()
        listOf(
            sms("AED100.00", "10:00:00", "MAX", "10000.00"),
            // The limit drops by 370.00, close to USD 100 at 3.6725: the real charge. The fee comes on top.
            sms("USD100.00 (+2.99% foreign txn fee)", "11:00:00", "OPENAI", "9630.00"),
            // The limit drop is far too big for CAD 10 (an alert was missed), so the rate is used.
            sms("CAD10.00", "12:00:00", "TIM HORTONS", "9000.00"),
        ).forEach { repo.ingestParsed("sms", AdcbAlertParser.parse(it)!!) }

        val byMerchant = repo.all().first().associateBy { it.tx.merchant }
        assertEquals(AedAmount(10_000L, AedAmount.Source.AED), byMerchant["MAX"]!!.aed)
        assertEquals(AedAmount(38_106L, AedAmount.Source.LIMIT, feeMinor = 1_106L), byMerchant["OPENAI"]!!.aed)
        assertEquals(AedAmount(Math.round(1000 * Fx.DEFAULT_RATES["CAD"]!!), AedAmount.Source.RATE), byMerchant["TIM HORTONS"]!!.aed)
        assertEquals(38_106L, repo.merchantsWithCategories().first().first { it.merchant == "OPENAI" }.totalSpent)

        repo.setCustomRates(mapOf("CAD" to 3.0))
        assertEquals(3000L, repo.all().first().first { it.tx.merchant == "TIM HORTONS" }.spendMinor)
    }

    @Test
    fun refundsAreSubtracted() = runBlocking {
        val repo = repo()
        val refund = AdcbAlertParser.parse(
            "An amount of AED25.00 has been reversed to your Credit Card XXX1332 on 10/12/2026 18:57:09 by MAX,DUBAI-AE."
        )!!
        assertEquals("MAX" to -2500L, refund.merchant to refund.amountMinor)
        val purchase = AdcbAlertParser.parse("Credit Card XX1332 was used for AED79.00 on 10/12/2026 15:00:00 at MAX, DUBAI-AE. Available limit AED37537.37")!!
        repo.ingestParsed("sms", purchase)
        repo.ingestParsed("sms", refund)
        assertEquals(5400L, Stats.groupByDay(repo.all().first()).single().totalMinor)
        assertEquals(5400L, repo.merchantsWithCategories().first().single().totalSpent)
    }

    @Test
    fun repairsRowsThatStoredTheLimitAsTheAmount() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDb::class.java).build()
        val raw = sms("EGP200.00", "10:00:00", "CAIRO CAFE", "51220.40")
        db.transactionDao().insertIgnore(
            TransactionEntity(
                source = "sms", cardId = "XX1332", amountMinor = 5_122_040L, currency = "AED", merchant = "CAIRO CAFE", location = "X-US",
                tsEpochMillis = 0, avlCreditLimitMinor = 5_122_040L, rawText = raw, dedupeKey = "old",
            )
        )
        val repo = TransactionRepository(db)
        assertEquals(1, repo.repairStoredTransactions())
        val tx = repo.all().first().single().tx
        assertEquals("EGP" to 20_000L, tx.currency to tx.amountMinor)
        assertEquals(0, repo.repairStoredTransactions())
    }
}
