package com.example.theoven

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application class: enables Firestore's offline cache before any
 * Firestore access happens. Registered in AndroidManifest.xml.
 */
class TheOvenApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        FirebaseHelper.configureOfflineCache()
        // Retry any orders that failed to sync earlier (e.g. placed while
        // offline). Only when signed in — orders are tied to the account.
        // Failures are silent here: the orders stay queued and the user sees
        // the pending state on the My Orders screen.
        if (FirebaseHelper.isSignedIn()) {
            appScope.launch {
                try {
                    FirestoreOrderRepository.retryPendingSync(applicationContext)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }
}
