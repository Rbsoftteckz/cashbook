package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.GoogleDriveSyncManager
import com.example.data.SecurityHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OfflineAccountSyncTest {

    private lateinit var context: Context
    private lateinit var syncManager: GoogleDriveSyncManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        syncManager = GoogleDriveSyncManager(context)
        syncManager.logoutUser()
    }

    @Test
    fun `offline signup preserves user email and marks pending cloud sync`() {
        val (ok, msg) = syncManager.registerUserOffline(
            name = "Tariq Mengal",
            email = "tariq@almadina.pk",
            username = "tariq",
            pass = "Secure123"
        )

        assertTrue(ok)
        assertEquals("OFFLINE_SAVED_PENDING_CLOUD", msg)
        assertEquals("tariq@almadina.pk", syncManager.getEmail())
        assertEquals("Tariq Mengal", syncManager.getName())
        assertTrue(syncManager.isUserSignedIn())
        assertTrue(syncManager.isRealCloudAccount())
        assertTrue(syncManager.hasPendingCloudAccountSync("tariq@almadina.pk"))
        assertEquals("PENDING_CREATE", syncManager.getPendingCloudAccountStatus())

        val storedAcc = syncManager.getGlobalAccounts().firstOrNull {
            it.email.equals("tariq@almadina.pk", ignoreCase = true)
        }
        assertTrue(storedAcc != null)
        assertTrue(SecurityHelper.isHashedSecret(storedAcc!!.pass))
        assertTrue(SecurityHelper.verifySecret("Secure123", storedAcc.pass))
    }

    @Test
    fun `offline signup rejects dummy local emails and short passwords`() {
        val (badLocalOk, _) = syncManager.registerUserOffline(
            name = "Offline User",
            email = "offline@cashbook.local",
            username = "offline",
            pass = "StrongPass1"
        )
        assertFalse(badLocalOk)

        val (shortPassOk, _) = syncManager.registerUserOffline(
            name = "Ali Khan",
            email = "ali@example.com",
            username = "ali",
            pass = "123"
        )
        assertFalse(shortPassOk)
    }

    @Test
    fun `offline user can sign in locally and logout clears pending staging`() {
        val (ok, _) = syncManager.registerUserOffline(
            name = "Sana Traders",
            email = "sana@traders.com",
            username = "sana",
            pass = "Pass@987"
        )
        assertTrue(ok)
        assertTrue(syncManager.hasPendingCloudAccountSync())

        syncManager.logoutUser()
        assertFalse(syncManager.isUserSignedIn())
        assertFalse(syncManager.hasPendingCloudAccountSync())
        assertEquals("", syncManager.getPendingCloudAccountStatus())

        assertTrue(syncManager.loginUser("sana@traders.com", "Pass@987"))
        assertTrue(syncManager.isUserSignedIn())
        assertEquals("sana@traders.com", syncManager.getEmail())
    }

    @Test
    fun `hasRegisteredAccount ignores offline_user and local stub accounts`() {
        syncManager.registerCustomUser("Offline User", "offline@cashbook.local", "offline_user", "")
        assertFalse(syncManager.hasRegisteredAccount())

        syncManager.logoutUser()
        assertFalse(syncManager.hasRegisteredAccount())

        val (ok, _) = syncManager.registerUserOffline(
            name = "Bilal Traders",
            email = "bilal@traders.pk",
            username = "bilal",
            pass = "Secure456"
        )
        assertTrue(ok)
        assertTrue(syncManager.hasRegisteredAccount())
    }
}
