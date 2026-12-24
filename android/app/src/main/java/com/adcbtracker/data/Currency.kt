package com.adcbtracker.data

import com.adcbtracker.parser.AdcbAlertParser

const val HOME_CURRENCY = "AED"

/** A transaction's value in AED and where that value came from. */
data class AedAmount(
    /** Total, including [feeMinor]. */
    val minor: Long,
    val source: Source,
    /** ADCB's foreign transaction fee, announced in the alert as "+2.99%". */
    val feeMinor: Long = 0L,
) {
    enum class Source {
        /** The transaction was already in AED. */
        AED,

        /** Read from the drop in the card's available limit, i.e. what ADCB really charged before its fee. */
        LIMIT,

        /** Estimated with an exchange rate. */
        RATE,

        /** No rate is known for the currency, so it counts as zero until one is set. */
        UNKNOWN,
    }
}

object Fx {
    /** AED per 1 unit, 24 Dec 2026. The app has no internet access; these are editable in Settings. */
    val DEFAULT_RATES: Map<String, Double> = mapOf(
        "USD" to 3.6725, "CAD" to 2.556, "EUR" to 3.922, "GBP" to 4.683,
        "SAR" to 0.9793, "QAR" to 1.009, "KWD" to 11.78, "BHD" to 9.767,
        "OMR" to 9.551, "JOD" to 5.18, "EGP" to 0.06814, "LBP" to 4.103e-05,
        "TRY" to 0.0712, "INR" to 0.03953, "PKR" to 0.01327, "PHP" to 0.05717,
        "LKR" to 0.01102, "BDT" to 0.02935, "NPR" to 0.0247, "CHF" to 4.242,
        "AUD" to 2.387, "NZD" to 1.974, "JPY" to 0.0227, "CNY" to 0.5472,
        "HKD" to 0.4687, "SGD" to 2.822, "KRW" to 0.002744, "THB" to 0.1078,
        "MYR" to 0.8807, "IDR" to 0.0001992, "VND" to 0.000141, "SEK" to 0.3493,
        "NOK" to 0.3691, "DKK" to 0.5246, "PLN" to 0.8847, "CZK" to 0.1603,
        "HUF" to 0.0107, "RON" to 0.7333, "GEL" to 1.421, "AMD" to 0.01028,
        "AZN" to 2.159, "KZT" to 0.00797, "UZS" to 0.0003054, "RUB" to 0.04448,
        "UAH" to 0.08145, "ILS" to 1.111, "MAD" to 0.3562, "TND" to 1.18,
        "DZD" to 0.0262, "ZAR" to 0.2064, "KES" to 0.02821, "NGN" to 0.002625,
        "GHS" to 0.3049, "ETB" to 0.02273, "BRL" to 0.6497, "MXN" to 0.1842,
        "MVR" to 0.2376, "MUR" to 0.07741, "TWD" to 0.111,
    )

    /** How far the limit drop may be from the rate estimate (rates move) and still be trusted. */
    private const val MIN_VS_ESTIMATE = 0.93
    private const val MAX_VS_ESTIMATE = 1.10

    fun byRate(tx: TransactionEntity, rates: Map<String, Double> = DEFAULT_RATES): AedAmount {
        return base(tx, rates).withFee(tx)
    }

    private fun AedAmount.withFee(tx: TransactionEntity): AedAmount {
        val fee = Math.round(minor * AdcbAlertParser.foreignFeePercent(tx.rawText) / 100)
        return copy(minor = minor + fee, feeMinor = fee)
    }

    private fun base(tx: TransactionEntity, rates: Map<String, Double>): AedAmount {
        if (tx.currency == HOME_CURRENCY) return AedAmount(tx.amountMinor, AedAmount.Source.AED)
        val rate = rates[tx.currency] ?: return AedAmount(0L, AedAmount.Source.UNKNOWN)
        return AedAmount(Math.round(tx.amountMinor * rate), AedAmount.Source.RATE)
    }

    /**
     * AED value of every transaction, by id. ADCB reports the available limit in AED after each
     * purchase, so for a foreign purchase the drop since the card's previous alert is the
     * charge (without the foreign fee, which ADCB does not deduct at that point). It is only used when close to the rate estimate: a missed alert, a card payment or a
     * refund in between would make the drop meaningless.
     */
    fun convertAll(all: List<TransactionEntity>, rates: Map<String, Double>): Map<Long, AedAmount> {
        val out = HashMap<Long, AedAmount>(all.size * 2)
        // Alerts mask the same card as XX1332 or XXX1332.
        all.groupBy { it.cardId?.takeLast(4) }.forEach { (cardId, list) ->
            var before: Long? = null
            list.sortedWith(compareBy({ it.tsEpochMillis }, { it.id })).forEach { tx ->
                val estimate = base(tx, rates)
                val limitBefore = before
                val after = tx.avlCreditLimitMinor
                val amount = if (
                    estimate.source == AedAmount.Source.RATE && estimate.minor > 0 &&
                    cardId != null && limitBefore != null && after != null &&
                    (limitBefore - after) / estimate.minor.toDouble() in MIN_VS_ESTIMATE..MAX_VS_ESTIMATE
                ) AedAmount(limitBefore - after, AedAmount.Source.LIMIT) else estimate
                out[tx.id] = amount.withFee(tx)
                // Refund alerts carry no limit, and ADCB does not raise it right away.
                if (after != null) before = after
            }
        }
        return out
    }
}
