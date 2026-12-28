package com.adcbtracker

import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.adcbtracker.data.Prefs
import com.adcbtracker.parser.AdcbAlertParser
import com.adcbtracker.sync.MuseSync
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.HttpURLConnection
import java.net.URL

/** Phone and Muse against the real server code. Needs `node server/dev-server.js`; skipped if it isn't running. */
@RunWith(RobolectricTestRunner::class)
class MuseSyncTest {
    private val base = "http://127.0.0.1:8787"

    @Before
    fun serverRunning() {
        assumeTrue(runCatching { URL("$base/").openStream().close() }.isSuccess)
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext())
    }

    private fun muse(method: String, path: String, key: String, body: String? = null): Pair<Int, JSONObject> {
        val c = URL(base + path).openConnection() as HttpURLConnection
        // HttpURLConnection has no PATCH on the test JVM; the server only sees the method name.
        if (method == "PATCH") {
            val p = ProcessBuilder("curl", "-s", "-X", "PATCH", "-H", "Authorization: Bearer $key", "-d", body, base + path).start()
            return 200 to JSONObject(p.inputStream.bufferedReader().readText())
        }
        c.requestMethod = method
        c.setRequestProperty("Authorization", "Bearer $key")
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val text = (if (c.responseCode < 400) c.inputStream else c.errorStream).bufferedReader().readText()
        return c.responseCode to JSONObject(text)
    }

    @Test
    fun museSeesPurchasesAndItsChangesReachThePhone() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<App>()
        app.repo.populateDefaultCategoriesIfNeeded()
        listOf(
            "Credit Card XXX1332 used for AED2355.00 (+2.99% foreign txn fee) on 10/12/2026 16:53:35 at AIRBNB * HMSQQYT8MB,003-570-4465-GB. Avl. Cr.limit AED39008.97",
            "Credit Card XX1332 was used for USD10.00 on 11/12/2026 10:00:00 at OPENAI, X-US. Available limit AED30000.00",
        ).forEach { app.repo.ingestParsed("sms", AdcbAlertParser.parse(it)!!) }
        app.muse.baseUrl = base

        assertTrue(runCatching { app.muse.pair("WRONG") }.isFailure)
        assertFalse(app.muse.isConnected)
        app.muse.pair("test-code")
        val key = app.muse.createMuseKey()

        val rows = muse("GET", "/v1/transactions", key).second.getJSONArray("data")
        assertEquals(listOf("OPENAI", "AIRBNB"), (0 until rows.length()).map { rows.getJSONObject(it).getString("merchant") })
        assertEquals(2425.41, rows.getJSONObject(1).getDouble("amount_aed"), 0.0)
        assertEquals("2026-12-10T16:53:35+04:00", rows.getJSONObject(1).getString("date"))
        assertFalse(rows.toString().contains("1332"))

        val airbnb = rows.getJSONObject(1).getString("id")
        assertEquals("Travel", muse("PATCH", "/v1/transactions/$airbnb", key, """{"category_id": 8, "apply_to_merchant": true}""").second.getJSONObject("category").getString("name"))
        muse("PATCH", "/v1/budget", key, """{"budget": 15000}""")
        val added = muse("POST", "/v1/transactions", key, """{"amount": 40, "merchant": "Café Déjà", "category_id": 1, "date": "2026-12-12"}""")
        assertEquals(201, added.first)

        app.muse.sync()
        val byMerchant = app.repo.all().first().associateBy { it.tx.merchant }
        assertEquals("Travel", byMerchant["AIRBNB"]!!.category!!.name)
        assertEquals(4000L, byMerchant["Café Déjà"]!!.spendMinor)
        assertEquals(1_500_000L, Prefs.getCycleBudgetMinor(app))

        // Same id after the round trip, now confirmed, and syncing again changes nothing.
        val synced = muse("GET", "/v1/transactions/${added.second.getString("id")}", key).second
        assertEquals("synced", synced.getString("sync_status"))
        app.muse.sync()
        assertEquals(3, app.repo.all().first().size)
        assertTrue(app.muse.status.value.activity.isNotEmpty())

        // Dot: the phone makes a code, a browser signs in once, and the phone can revoke it.
        val code = app.muse.createDotCode()
        fun signIn(): Pair<Int, String?> {
            val c = URL("$base/dashboard/login").openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.doOutput = true
            c.outputStream.use { it.write("code=$code".toByteArray()) }
            return c.responseCode to c.getHeaderField("set-cookie")?.substringBefore(';')
        }
        val (status, cookie) = signIn()
        assertEquals(303, status)
        assertEquals(401, signIn().first)
        fun dashboard(): Int {
            val c = URL("$base/dashboard").openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.setRequestProperty("Cookie", cookie)
            return c.responseCode
        }
        assertEquals(200, dashboard())
        app.muse.sync()
        assertEquals(1, app.muse.status.value.dotSessions)
        app.muse.revokeDot()
        assertEquals(303, dashboard())
        assertEquals(0, app.muse.status.value.dotSessions)

        app.muse.revokeMuseKey()
        assertEquals(401, muse("GET", "/v1/me", key).first)
        app.muse.disconnect()
        assertFalse(app.muse.isConnected)
    }
}
