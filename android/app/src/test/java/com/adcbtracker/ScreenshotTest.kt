package com.adcbtracker

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.adcbtracker.data.UAE_ZONE
import com.adcbtracker.parser.ParsedTransaction
import com.github.takahirom.roborazzi.captureScreenRoboImage
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalTime
import kotlin.random.Random

/** Renders the real screens with sample data so the UI can be reviewed without a device. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val out = "build/screenshots"

    @Before
    fun seed() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<App>()
        app.repo.populateDefaultCategoriesIfNeeded()
        val merchants = listOf(
            "ADNOC SHAMS 310 BK" to "ABUDHABI-AE", "CARREFOUR MCC" to "ABU DHABI-AE", "TALABAT" to "DUBAI-AE",
            "MAX" to "DUBAI-AE", "UPCO MINIBOUNCE ALRE" to "ABU DHABI-AE", "STARBUCKS" to "ABU DHABI-AE",
            "AMAZON.AE" to "DUBAI-AE", "NOON" to "DUBAI-AE",
        )
        for (m in 0..2) for ((name, aed, back) in listOf(Triple("NETFLIX COM", 8_600L, 12L), Triple("CLASSPASS MONTHLY", 35_900L, 5L), Triple("HOME TRANSFER", 250_000L, 9L))) {
            app.repo.ingestParsed("sms", ParsedTransaction("XX1332", aed, "AED", name, null, LocalDate.now(UAE_ZONE).minusMonths(m.toLong()).minusDays(back).atTime(8, 0), null, "seed $name $m"))
        }
        app.repo.mapMerchantToCategory("NETFLIX COM", 9)
        app.repo.mapMerchantToCategory("CLASSPASS MONTHLY", 9)
        app.repo.mapMerchantToCategory("HOME TRANSFER", 7)
        val rnd = Random(7)
        val today = LocalDate.now(UAE_ZONE)
        for (d in 0..70) {
            val date = today.minusDays(d.toLong())
            repeat(rnd.nextInt(0, 5)) { i ->
                val (m, loc) = merchants[rnd.nextInt(merchants.size)]
                val amount = (rnd.nextInt(800, 45000)).toLong()
                app.repo.ingestParsed(
                    "sms",
                    ParsedTransaction("XX1332", amount, "AED", m, loc, date.atTime(LocalTime.of(9 + i * 3, rnd.nextInt(60))), 5_000_000L, "seed $d $i"),
                )
            }
        }
        app.repo.mapMerchantToCategory("ADNOC SHAMS 310 BK", 2)
        app.repo.mapMerchantToCategory("CARREFOUR MCC", 5)
        app.repo.mapMerchantToCategory("TALABAT", 1)
        app.repo.mapMerchantToCategory("STARBUCKS", 1)
        app.repo.mapMerchantToCategory("MAX", 3)
        app.repo.mapMerchantToCategory("AMAZON.AE", 3)
        val cycleStart = com.adcbtracker.data.Cycles.cycleFor(today, 24).start
        app.repo.ingestParsed(
            "sms",
            ParsedTransaction("XX1332", 348945L, "AED", "AIR CANADA", "TORONTO-CA", cycleStart.atTime(LocalTime.of(10, 5)), 4_800_000L, "seed oneoff"),
        )
        app.repo.ingestParsed("sms", ParsedTransaction("XX1332", 10_000L, "USD", "OPENAI", "SAN FRANCISCO-US", today.minusDays(1).atTime(20, 5), null, "seed usd"))
        app.repo.ingestParsed("sms", ParsedTransaction("XX1332", 4_250L, "CAD", "TIM HORTONS", "MONTREAL-CA", today.minusDays(1).atTime(21, 5), null, "seed cad"))
        app.repo.ingestParsed("sms", ParsedTransaction("XXX1332", -2_500L, "AED", "MAX", "DUBAI-AE", today.minusDays(1).atTime(18, 57), null, "seed refund"))
        app.repo.ingestParsed("sms", ParsedTransaction("XXX1332", 235_500L, "AED", "AIRBNB", "GB", today.minusDays(1).atTime(16, 53), null, "+2.99% foreign txn fee"))
        com.adcbtracker.data.Prefs.setCycleBudgetMinor(app, 1_500_000L)
    }

    private fun waitForHome() {
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Budget by category").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun scrollTo(text: String) { compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true)) }

    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(300)
        compose.waitForIdle()
        captureScreenRoboImage("$out/$name.png")
    }

    @Test
    fun icon() {
        val ctx = ApplicationProvider.getApplicationContext<App>()
        val d = ctx.getDrawable(R.mipmap.ic_launcher)!!
        val bmp = android.graphics.Bitmap.createBitmap(432, 432, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        d.setBounds(0, 0, 432, 432)
        d.draw(c)
        java.io.File(out).mkdirs()
        java.io.FileOutputStream("$out/0_icon.png").use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun sheets() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        waitForHome()
        scrollTo("need a category")
        // Pressed directly: cards above may still be growing, which moves it away from a screen position.
        compose.onNodeWithText("need a category", substring = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.waitUntil(5000) { compose.onAllNodesWithText("AIRBNB").fetchSemanticsNodes().isNotEmpty() }
        shot("7_uncategorized_sheet")
        compose.onAllNodesWithText("AIRBNB").onFirst().performClick()
        shot("8_transaction_sheet")
    }

    @Test
    fun homeAndDaySheet() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        waitForHome()
        shot("1_home")
        scrollTo("This week")
        compose.onAllNodesWithText("Yesterday").onFirst().performClick()
        shot("2_home_day_sheet")
        compose.onAllNodesWithText("AIRBNB").onFirst().performClick()
        shot("2b_foreign_transaction")
    }

    @Test
    fun plan() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        val app = ApplicationProvider.getApplicationContext<App>()
        waitForHome()
        // The screen was opened before the sample data was added.
        androidx.lifecycle.ViewModelProvider(compose.activity)[com.adcbtracker.ui.MainViewModel::class.java].setBudget(1_500_000L)
        compose.waitUntil(5000) { compose.onAllNodesWithText("What is left in each").fetchSemanticsNodes().isNotEmpty() }
        shot("10_home_plan")
        scrollTo("Budget by category")
        compose.onNodeWithText("Budget by category").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("a day", substring = true).fetchSemanticsNodes().isNotEmpty() }
        shot("10b_plan")
        compose.onNodeWithText("+").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("AED 15,500").fetchSemanticsNodes().isNotEmpty() }
        shot("10c_plan_trying_budget")
        org.junit.Assert.assertEquals(1_500_000L, com.adcbtracker.data.Prefs.getCycleBudgetMinor(app))
        compose.onNodeWithText("Use this").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(1_550_000L, com.adcbtracker.data.Prefs.getCycleBudgetMinor(app))
        scrollTo("Bills, big payments and options")
        shot("10d_plan_list")
        compose.onNodeWithText("Show").performClick()
        compose.waitForIdle()
        scrollTo("Regular bills")
        shot("10e_plan_bills")
        scrollTo("Plan alerts")
        shot("10g_plan_end")
    }

    @Test
    fun insights() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        waitForHome()
        compose.onAllNodesWithText("Insights").onFirst().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Spending calendar").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("PROJECTED AT STATEMENT").onFirst().performClick()
        shot("3_insights")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Daily pace"))
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("By day of week"))
        val hint = compose.onNodeWithText("Touch or drag", substring = true).fetchSemanticsNode().boundsInRoot
        // Day ~11 of the cycle: a third of the way across the chart, below the hint.
        compose.onRoot().performTouchInput {
            click(androidx.compose.ui.geometry.Offset(hint.left + (hint.width) * 0.34f, hint.bottom + 300f))
        }
        compose.onNode(androidx.compose.ui.test.hasText("Touch or drag", substring = true)).assertDoesNotExist()
        shot("3b_insights_charts")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Cycle history"))
        shot("3c_insights_history")
    }

    @Test
    fun otherTabs() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        waitForHome()
        compose.onAllNodesWithText("Expenses").onFirst().performClick()
        shot("4_transactions")
        compose.onAllNodesWithText("Categories").onFirst().performClick()
        shot("5_categories")
        compose.onAllNodesWithText("Settings").onFirst().performClick()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Import from SMS"))
        shot("6_settings")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Dot dashboard"))
        compose.onNode(hasScrollToNodeAction()).performTouchInput { swipeUp() }
        shot("9_muse_off")
        // With `node server/dev-server.js` running, also show it connected.
        if (runCatching { java.net.URL("http://127.0.0.1:8787/").openStream().close() }.isSuccess) {
            val app = ApplicationProvider.getApplicationContext<App>()
            androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(app)
            app.muse.baseUrl = "http://127.0.0.1:8787"
            runBlocking { app.muse.pair("TEST-CODE") }
            compose.waitForIdle()
            compose.onNodeWithText("Create Muse key").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Your Muse key").fetchSemanticsNodes().isNotEmpty() }
            shot("9b_muse_key")
            compose.onNodeWithText("Done").performClick()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Dot dashboard"))
            runBlocking { app.muse.setDotWrite(true) }
            compose.waitForIdle()
            shot("9d_dot_write")
            compose.onNodeWithText("Create sign-in code").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Sign-in code").fetchSemanticsNodes().isNotEmpty() }
            shot("9c_dot_code")
        }
    }
}
