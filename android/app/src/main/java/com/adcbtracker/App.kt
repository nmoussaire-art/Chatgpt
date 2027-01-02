package com.adcbtracker

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.adcbtracker.data.AppDb
import com.adcbtracker.data.PlanStore
import com.adcbtracker.data.Prefs
import com.adcbtracker.data.TransactionRepository
import com.adcbtracker.sync.MuseSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class App : Application() {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var db: AppDb
        private set
    lateinit var repo: TransactionRepository
        private set
    lateinit var plans: PlanStore
        private set
    lateinit var muse: MuseSync
        private set

    /** Once after updating: adds purchases whose wording earlier versions didn't recognise. */
    private suspend fun importMissedAlerts() {
        if (Prefs.isMissedWordingImported(this) ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!repo.importFromSmsInbox(this, onlyMissedByOldVersions = true).failed) Prefs.setMissedWordingImported(this)
    }

    override fun onCreate() {
        super.onCreate()
        db = AppDb.get(this)
        repo = TransactionRepository(db, Prefs.getCustomRates(this))
        plans = PlanStore(this, repo)
        muse = MuseSync(this, repo)
        applicationScope.launch {
            repo.populateDefaultCategoriesIfNeeded()
            runCatching { repo.repairStoredTransactions() }
            runCatching { importMissedAlerts() }
            runCatching { com.adcbtracker.service.SpendWidget.refresh(this@App) }
            // Covers every change to the data; does nothing unless the user connected Muse.
            if (muse.isConnected) MuseSync.schedule(this@App)
            combine(repo.all(), repo.categories) { _, _ -> }.collect { MuseSync.requestSoon(this@App) }
        }
    }
}
