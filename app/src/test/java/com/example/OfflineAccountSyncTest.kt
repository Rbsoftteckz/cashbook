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

    @Test
    fun `restoreDatabase deduplicates repeated identical businesses and skips empty Main Business stubs`() {
        val db = com.example.data.LedgerDatabase.getDatabase(context)
        val dao = db.ledgerDao()
        kotlinx.coroutines.runBlocking {
            dao.getAllTransactionsList().forEach { dao.deleteTransaction(it) }
            dao.getAllBooksList().forEach { dao.deleteBook(it) }
            dao.getAllBusinessesList().forEach { dao.deleteBusiness(it) }

            val backupJson = """
                {
                  "account_info": { "user_email": "rasool@example.com" },
                  "businesses": [
                    { "id": 1, "name": "Rasool Bakhsh's Business", "userEmail": "rasool@example.com", "createdAt": 1000 },
                    { "id": 2, "name": "Rasool Bakhsh's Business", "userEmail": "rasool@example.com", "createdAt": 2000 },
                    { "id": 3, "name": "Rasool Bakhsh's Business", "userEmail": "rasool@example.com", "createdAt": 3000 },
                    { "id": 4, "name": "Main Business", "userEmail": "rasool@example.com", "createdAt": 4000 }
                  ],
                  "books": [
                    { "id": 10, "businessId": 1, "name": "Daily Cash", "phone": "", "createdAt": 1500 }
                  ]
                }
            """.trimIndent()

            syncManager.registerUserOffline("Rasool Bakhsh", "rasool@example.com", "rasool", "Pass@1234")
            val restored = syncManager.restoreDatabase(backupJson, dao)
            assertTrue(restored)

            val businesses = dao.getAllBusinessesList()
            assertEquals(1, businesses.size)
            assertEquals("Rasool Bakhsh's Business", businesses.first().name)
            val books = dao.getAllBooksList()
            assertEquals(1, books.size)
            assertEquals(businesses.first().id, books.first().businessId)
        }
    }

    @Test
    fun `super admin master password can be claimed and reset after verification`() {
        val (claimed, _) = syncManager.claimSuperAdminMasterPassword("OldAdmin#123")
        assertTrue(claimed)
        assertTrue(syncManager.loginSuperAdminWithPassword("OldAdmin#123"))

        assertTrue(syncManager.setSuperAdminMasterPassword("NewAdmin#456"))
        assertFalse(syncManager.loginSuperAdminWithPassword("OldAdmin#123"))
        assertTrue(syncManager.loginSuperAdminWithPassword("NewAdmin#456"))
    }

    @Test
    fun `trusted device and security question survive logout and allow verified password reset`() {
        kotlinx.coroutines.runBlocking {
            val (ok, _) = syncManager.registerUserOffline(
                name = "Rasool Bakhsh",
                email = "rbmengal@live.com",
                username = "rbmengal",
                pass = "OldPass#123"
            )
            assertTrue(ok)

            val (savedRec, _) = syncManager.saveUserRecoveryOptionsCloud(
                securityQuestion = "What was your first business name?",
                securityAnswer = "Mengal Traders",
                recoveryGoogleEmail = "rbmengal.backup@gmail.com"
            )
            assertTrue(savedRec)

            // User logs out, yet this phone remains a trusted recovery device
            syncManager.logoutUser()
            assertFalse(syncManager.isUserSignedIn())

            val profile = syncManager.getRecoveryProfileForAccount("rbmengal@live.com")
            assertTrue(profile != null)
            assertTrue(profile!!.isTrustedDevice)
            assertEquals("What was your first business name?", profile.securityQuestion)
            assertEquals("rbmengal.backup@gmail.com", profile.recoveryGoogleEmail)

            assertFalse(syncManager.verifySecurityAnswerForRecovery("Wrong Answer", profile.securityAnswerHash))
            assertTrue(syncManager.verifySecurityAnswerForRecovery("mengal traders", profile.securityAnswerHash))

            val (resetOk, _) = syncManager.completeVerifiedPasswordResetCloud(
                emailOrUser = "rbmengal@live.com",
                newPass = "NewPass#999",
                verifiedBy = "Security Question"
            )
            assertTrue(resetOk)
            assertTrue(syncManager.isUserSignedIn())

            syncManager.logoutUser()
            assertFalse(syncManager.loginUser("rbmengal@live.com", "OldPass#123"))
            assertTrue(syncManager.loginUser("rbmengal@live.com", "NewPass#999"))
        }
    }

    @Test
    fun `trusted device in-app auto code issues, verifies, rejects untrusted devices, and clears on reset`() {
        kotlinx.coroutines.runBlocking {
            val (ok, _) = syncManager.registerUserOffline(
                name = "Rasool Bakhsh",
                email = "rbmengal@live.com",
                username = "rbmengal",
                pass = "InitPass#123"
            )
            assertTrue(ok)
            syncManager.logoutUser()

            // Untrusted account must NOT receive an auto code
            val untrustedCode = syncManager.issueTrustedDeviceAutoCode("stranger@example.com")
            assertEquals(null, untrustedCode)

            // Trusted device receives a 6-digit auto code in-app
            val autoCode = syncManager.issueTrustedDeviceAutoCode("rbmengal@live.com")
            assertTrue(autoCode != null && autoCode.length == 6 && autoCode.all { it.isDigit() })
            assertFalse(syncManager.verifyTrustedDeviceAutoCode("rbmengal@live.com", "000000"))
            assertTrue(syncManager.verifyTrustedDeviceAutoCode("rbmengal@live.com", autoCode!!))

            val (resetOk, _) = syncManager.completeVerifiedPasswordResetCloud(
                emailOrUser = "rbmengal@live.com",
                newPass = "FreshPass#777",
                verifiedBy = "Trusted Device Auto Code"
            )
            assertTrue(resetOk)
            // One-time auto code is cleared immediately after reset
            assertFalse(syncManager.verifyTrustedDeviceAutoCode("rbmengal@live.com", autoCode))
        }
    }

    @Test
    fun `super admin one-time 6-digit recovery code works and clears after password reset`() {
        kotlinx.coroutines.runBlocking {
            val (ok, _) = syncManager.registerUserOffline(
                name = "Ali Raza",
                email = "ali@business.com",
                username = "aliraza",
                pass = "Before#123"
            )
            assertTrue(ok)
            syncManager.logoutUser()

            // Unauthorized call while logged out must fail
            val (unauthOk, _) = syncManager.generateOneTimeRecoveryCodeCloud("ali@business.com")
            assertFalse(unauthOk)

            // Super Admin generates a 6-digit one-time recovery code
            val (claimed, _) = syncManager.claimSuperAdminMasterPassword("Master#999")
            assertTrue(claimed)
            assertTrue(syncManager.loginSuperAdminWithPassword("Master#999"))

            val (genOk, code) = syncManager.generateOneTimeRecoveryCodeCloud("ali@business.com")
            assertTrue(genOk)
            assertTrue(code.length == 6 && code.all { it.isDigit() })

            val profile = syncManager.getRecoveryProfileForAccount("ali@business.com")
            assertTrue(profile != null)
            assertFalse(syncManager.verifyOneTimeRecoveryCode("111111", profile!!))
            assertTrue(syncManager.verifyOneTimeRecoveryCode(code, profile))

            val (resetOk, _) = syncManager.completeVerifiedPasswordResetCloud(
                emailOrUser = "ali@business.com",
                newPass = "AfterReset#456",
                verifiedBy = "One-Time Recovery Code"
            )
            assertTrue(resetOk)

            val refreshedProfile = syncManager.getRecoveryProfileForAccount("ali@business.com")
            assertTrue(refreshedProfile != null)
            assertFalse(syncManager.verifyOneTimeRecoveryCode(code, refreshedProfile!!))
        }
    }

    @Test
    fun `super admin add update and delete user stay accurate without hijacking active session`() {
        kotlinx.coroutines.runBlocking {
            val (claimed, _) = syncManager.claimSuperAdminMasterPassword("AdminMaster#1")
            assertTrue(claimed)
            assertTrue(syncManager.loginSuperAdminWithPassword("AdminMaster#1"))
            assertEquals("admin@cashbook.com", syncManager.getEmail())

            val tag = System.currentTimeMillis().toString()
            val email1 = "teststaff_$tag@cashbook.pk"
            val user1 = "teststaff_$tag"
            val email2 = "teststaff_renamed_$tag@cashbook.pk"
            val user2 = "teststaff_renamed_$tag"

            try {
                // Clean any leftover from prior test runs
                syncManager.deleteUserCloudDetailed("staff1@cashbook.pk", "staff1")

                val (addOk, addMsg) = syncManager.addUserCloudDetailed(
                    name = "Staff One",
                    email = email1,
                    username = user1,
                    pass = "StaffPass#1"
                )
                assertTrue(addMsg, addOk)
                // Adding a user must NOT hijack the current Super Admin session
                assertEquals("admin@cashbook.com", syncManager.getEmail())
                assertTrue(syncManager.isSuperAdminLoggedIn())

                // Duplicate user must be rejected cleanly
                val (dupOk, _) = syncManager.addUserCloudDetailed(
                    name = "Staff Dup",
                    email = email1,
                    username = user1,
                    pass = "OtherPass#2"
                )
                assertFalse(dupOk)

                // Rename email -> no ghost duplicate
                val (updOk, updMsg) = syncManager.updateUserCloudDetailed(
                    oldEmail = email1,
                    oldUsername = user1,
                    newName = "Staff Renamed",
                    newEmail = email2,
                    newUsername = user2,
                    newPass = ""
                )
                assertTrue(updMsg, updOk)
                val afterUpdate = syncManager.getGlobalAccounts()
                assertFalse(afterUpdate.any { it.email.equals(email1, true) })
                assertTrue(afterUpdate.any { it.email.equals(email2, true) })

                // Delete user -> actually removed from global accounts
                val (delOk, delMsg) = syncManager.deleteUserCloudDetailed(email2, user2)
                assertTrue(delMsg, delOk)
                val afterDelete = syncManager.getGlobalAccounts()
                assertFalse(afterDelete.any { it.email.equals(email2, true) })

                // Deleting Super Admin is blocked
                val (adminDelOk, _) = syncManager.deleteUserCloudDetailed("admin@cashbook.com", "admin")
                assertFalse(adminDelOk)

                // Non-admin user cannot perform Super Admin add
                syncManager.registerUser("Owner Active", "owner@cashbook.pk", "ownerpk", "OwnerPass#1")
                assertFalse(syncManager.isSuperAdminLoggedIn())
                val (unauthAddOk, _) = syncManager.addUserCloudDetailed("Hacker", "x@y.com", "xy", "Pass#123")
                assertFalse(unauthAddOk)
            } finally {
                if (!syncManager.isSuperAdminLoggedIn()) {
                    syncManager.loginSuperAdminWithPassword("AdminMaster#1")
                }
                syncManager.deleteUserCloudDetailed(email1, user1)
                syncManager.deleteUserCloudDetailed(email2, user2)
            }
        }
    }
}
