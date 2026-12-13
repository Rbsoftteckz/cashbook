package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ui.LedgerViewModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `verify hardened app lock, hashing, lockout, and screen shield`() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val prefs = application.getSharedPreferences("app_lock_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val viewModel = LedgerViewModel(application)

        // Initially, app lock is disabled and app is unlocked
        assertFalse(viewModel.isAppLockEnabled.value)
        assertTrue(viewModel.isAppUnlocked.value)
        assertFalse(viewModel.isScreenShieldEnabled.value)

        // Enable app lock
        val pin = "4321"
        val question = "What is your favorite city?"
        val answer = "Quetta"
        viewModel.enableAppLock(pin, question, answer)

        // Verify state after enabling & confirm no plaintext PIN or answer is stored
        assertTrue(viewModel.isAppLockEnabled.value)
        assertEquals(question, viewModel.securityQuestion.value)
        assertTrue(viewModel.isAppUnlocked.value)
        assertNull(prefs.getString("app_passcode", null))
        assertNull(prefs.getString("security_answer", null))
        assertFalse(prefs.getString("app_passcode_hash", "").isNullOrBlank())
        assertFalse(prefs.getString("security_answer_hash", "").isNullOrBlank())
        assertTrue(viewModel.verifyCurrentPin(pin))
        assertFalse(viewModel.verifyCurrentPin("0000"))

        // Lock app (e.g., startup or backgrounding)
        viewModel.lockApp()
        assertFalse(viewModel.isAppUnlocked.value)

        // Incorrect PIN fails
        assertFalse(viewModel.unlockApp("1111"))
        assertFalse(viewModel.isAppUnlocked.value)

        // Correct PIN unlocks and resets failure counter
        assertTrue(viewModel.unlockApp("4321"))
        assertTrue(viewModel.isAppUnlocked.value)
        assertEquals(0L, viewModel.pinLockoutRemainingSeconds.value)

        // Lock again and verify security answer recovery (case-insensitive)
        viewModel.lockApp()
        assertFalse(viewModel.isAppUnlocked.value)
        assertFalse(viewModel.resetPasscodeViaSecurityAnswer("WrongAnswer", "5555"))
        assertFalse(viewModel.isAppUnlocked.value)

        assertTrue(viewModel.resetPasscodeViaSecurityAnswer("quetta", "5555"))
        assertTrue(viewModel.isAppUnlocked.value)
        assertTrue(viewModel.verifyCurrentPin("5555"))

        // Attempting to disable app lock with wrong PIN must be rejected
        assertFalse(viewModel.disableAppLock(currentPin = "0000"))
        assertTrue(viewModel.isAppLockEnabled.value)

        // Trigger 5-attempt lockout
        viewModel.lockApp()
        repeat(5) {
            assertFalse(viewModel.unlockApp("9999"))
        }
        assertTrue(viewModel.pinLockoutRemainingSeconds.value > 0L)
        // Even the real PIN is blocked during cooldown
        assertFalse(viewModel.unlockApp("5555"))

        // Disabling with valid current PIN succeeds
        assertTrue(viewModel.disableAppLock(currentPin = "5555"))
        assertFalse(viewModel.isAppLockEnabled.value)
        assertTrue(viewModel.isAppUnlocked.value)

        // Screen Privacy Shield toggle persists cleanly
        viewModel.setScreenShieldEnabled(true)
        assertTrue(viewModel.isScreenShieldEnabled.value)
        viewModel.setScreenShieldEnabled(false)
        assertFalse(viewModel.isScreenShieldEnabled.value)
    }
}
