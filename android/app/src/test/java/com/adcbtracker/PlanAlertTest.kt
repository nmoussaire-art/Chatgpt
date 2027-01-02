package com.adcbtracker

import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.adcbtracker.data.Cycles
import com.adcbtracker.data.Prefs
import com.adcbtracker.data.UAE_ZONE
import com.adcbtracker.parser.ParsedTransaction
import com.adcbtracker.service.PlanNotifier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PlanAlertTest {
    private val app = ApplicationProvider.getApplicationContext<App>()
    private val today = LocalDate.now(UAE_ZONE)

    private suspend fun buy(aed: Long, merchant: String, categoryId: Long, date: LocalDate = today) {
        app.repo.ingestParsed("sms", ParsedTransaction("XX1", aed * 100, "AED", merchant, null, date.atTime(1, 0), null, "$merchant $date $aed"))
        app.repo.mapMerchantToCategory(merchant, categoryId)
    }

    private fun alerts() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
        .map { it.extras.getCharSequence("android.title").toString() }

    @Test
    fun tellsOnceWhenACategoryGoesOverAndNeverForSchool() = runBlocking {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { app.db.clearAllTables() }
        app.repo.populateDefaultCategoriesIfNeeded()
        Prefs.setCycleBudgetMinor(app, 200_000)
        val start = Cycles.cycleAgo(today, 24, 2).start
        for (i in 0 until 20) buy(50, "Shop ${'a' + i}", 3, start.plusDays(i * 2L))
        assertNotNull(app.plans.current(today))

        buy(20, "Shop small", 3)
        PlanNotifier.maybeNotify(app)
        assertEquals(emptyList<String>(), alerts())

        buy(900, "School", 11)
        PlanNotifier.maybeNotify(app)
        assertEquals(emptyList<String>(), alerts())

        buy(950, "Shop big", 3)
        PlanNotifier.maybeNotify(app)
        assertEquals(1, alerts().count { it.startsWith("Shopping is over plan") })
        shadowOf(app.getSystemService(NotificationManager::class.java)).let { app.getSystemService(NotificationManager::class.java).cancelAll() }
        buy(30, "Shop more", 3)
        PlanNotifier.maybeNotify(app)
        assertEquals(emptyList<String>(), alerts())
    }
}
