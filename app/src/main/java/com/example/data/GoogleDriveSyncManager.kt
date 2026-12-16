package com.example.data

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class RegisteredAccount(
    val name: String,
    val email: String,
    val username: String,
    val pass: String
)

data class TeamInviteRecord(
    val inviteCode: String,
    val ownerEmail: String,
    val ownerDocId: String,
    val businessName: String,
    val businessCreatedAt: Long,
    val invitedEmail: String,
    val invitedName: String,
    val role: String,
    val status: String = "PENDING",
    val createdAt: Long = System.currentTimeMillis(),
    val allowedBookNames: String = "",
    val hideBalance: Boolean = false,
    val lockPastEntries: Boolean = false
)

data class SharedWorkspaceRef(
    val ownerDocId: String,
    val ownerEmail: String,
    val businessName: String,
    val businessCreatedAt: Long,
    val role: String,
    val inviteCode: String,
    val allowedBookNames: String = "",
    val hideBalance: Boolean = false,
    val lockPastEntries: Boolean = false
)

data class RecoveryProfile(
    val resolvedEmail: String,
    val accountName: String,
    val username: String,
    val isTrustedDevice: Boolean,
    val securityQuestion: String,
    val securityAnswerHash: String,
    val recoveryGoogleEmail: String,
    val driveEmail: String,
    val hasAppLockPin: Boolean,
    val recoveryCodeHash: String = "",
    val recoveryCodeExpiry: Long = 0L
)

data class CloudRegistryStatus(
    val cloudFetchSucceeded: Boolean = false,
    val lastSyncedAtMillis: Long = 0L,
    val cloudSyncedKeys: Set<String> = emptySet(),
    val errorMessage: String = ""
)

class GoogleDriveSyncManager(private val context: Context) {

    private val syncMutex = Mutex()
    private val prefs = context.getSharedPreferences("google_drive_sync_prefs", Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private var detectedClientId: String = DEFAULT_CLIENT_ID
    private var detectedRedirectUri: String = "https://localhost"
    private var firebaseProjectId: String = "cashbook-8d579"
    private var firebaseApiKey: String = "AIzaSyAWFiu5dp-5yFykugONMOmN9IgfgKq6mow"

    init {
        try {
            val jsonString = context.assets.open("firebase-applet-config.json").bufferedReader().use { it.readText() }
            val obj = JSONObject(jsonString)
            val oAuthClientId = obj.optString("oAuthClientId", "")
            if (oAuthClientId.isNotBlank()) {
                detectedClientId = oAuthClientId
            }
            val projectId = obj.optString("projectId", "")
            if (projectId.isNotBlank()) {
                firebaseProjectId = projectId
                detectedRedirectUri = "https://$projectId.firebaseapp.com/__/auth/handler"
            } else {
                detectedRedirectUri = "https://localhost"
            }
            val apiKey = obj.optString("apiKey", "")
            if (apiKey.isNotBlank()) {
                firebaseApiKey = apiKey
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Failed to load firebase-applet-config.json from assets", e)
            detectedRedirectUri = "https://localhost"
        }

        // Migration/Overriding old default project ID or invalid/legacy API keys if present in SharedPreferences
        val savedProjId = prefs.getString("custom_firebase_project_id", "")
        if (savedProjId == "gen-lang-client-0052637237" || savedProjId.isNullOrBlank()) {
            saveFirebaseProjectId("cashbook-8d579")
        }
        val savedApiKey = getSecretPref("custom_firebase_api_key")
        if (savedApiKey == "AIzaSyDDLCoD8_9lyN1wJVR5sOTNHbKgCdLqZDs" ||
            savedApiKey.startsWith("BCJ_") ||
            savedApiKey.isBlank()
        ) {
            saveFirebaseApiKey("AIzaSyAWFiu5dp-5yFykugONMOmN9IgfgKq6mow")
        }

        val savedUri = prefs.getString("custom_redirect_uri", "")
        if (savedUri == "https://localhost/oauth2redirect" || savedUri == "https://localhost" || savedUri?.contains("asia-east1.run.app") == true) {
            prefs.edit().remove("custom_redirect_uri").apply()
        }
    }

    private fun putSecretPref(key: String, value: String, commit: Boolean = false) {
        val cleaned = value.trim()
        val editor = prefs.edit()
        if (cleaned.isEmpty()) {
            editor.remove(key)
        } else {
            editor.putString(key, SecurityHelper.encryptString(cleaned))
        }
        if (commit) editor.commit() else editor.apply()
    }

    private fun getSecretPref(key: String): String {
        val raw = prefs.getString(key, null) ?: return ""
        if (raw.isBlank()) return ""
        val decrypted = SecurityHelper.decryptString(raw)
        if (decrypted.isNotBlank() && !SecurityHelper.isEncrypted(raw)) {
            val encrypted = SecurityHelper.encryptString(decrypted)
            if (SecurityHelper.isEncrypted(encrypted)) {
                prefs.edit().putString(key, encrypted).apply()
            }
        }
        return decrypted
    }

    companion object {
        // Default Client ID for AI Studio Demo (users can also supply their own client ID in settings)
        val DEFAULT_CLIENT_ID: String = if (com.example.BuildConfig.OAUTH_CLIENT_ID.isNotBlank() && !com.example.BuildConfig.OAUTH_CLIENT_ID.startsWith("MY_")) {
            com.example.BuildConfig.OAUTH_CLIENT_ID
        } else {
            "755700558600-jl4pipc2klikiac22ivk8s3qvn0pjtc7.apps.googleusercontent.com"
        }
        const val REDIRECT_URI = "https://localhost/oauth2redirect"
        val DRIVE_SCOPES: List<Scope> = listOf(
            Scope("https://www.googleapis.com/auth/drive.appdata"),
            Scope("https://www.googleapis.com/auth/userinfo.email"),
            Scope("https://www.googleapis.com/auth/userinfo.profile")
        )
        val RECOVERY_GOOGLE_SCOPES: List<Scope> = listOf(
            Scope("https://www.googleapis.com/auth/userinfo.email"),
            Scope("https://www.googleapis.com/auth/userinfo.profile")
        )
    }

    fun getClientId(): String {
        val saved = prefs.getString("custom_client_id", "")
        return if (!saved.isNullOrBlank()) saved else detectedClientId
    }

    fun saveClientId(clientId: String) {
        prefs.edit().putString("custom_client_id", clientId.trim()).apply()
    }

    fun getRedirectUri(): String {
        val saved = prefs.getString("custom_redirect_uri", "")
        return if (!saved.isNullOrBlank() && saved != "https://localhost/oauth2redirect" && saved != "https://localhost" && SecurityHelper.isSafeHttpsUrl(saved)) {
            saved
        } else {
            detectedRedirectUri
        }
    }

    fun saveRedirectUri(uri: String) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove("custom_redirect_uri").apply()
        } else if (SecurityHelper.isSafeHttpsUrl(trimmed)) {
            prefs.edit().putString("custom_redirect_uri", trimmed).apply()
        }
    }

    fun getApkDownloadUrl(): String {
        val saved = prefs.getString("custom_apk_download_url", "")?.trim() ?: ""
        return if (SecurityHelper.isSafeHttpsUrl(saved)) saved else ""
    }

    fun saveApkDownloadUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove("custom_apk_download_url").apply()
        } else if (SecurityHelper.isSafeHttpsUrl(trimmed)) {
            prefs.edit().putString("custom_apk_download_url", trimmed).apply()
        }
    }

    fun getFirebaseProjectId(): String {
        val custom = prefs.getString("custom_firebase_project_id", "")
        return if (!custom.isNullOrBlank()) custom else firebaseProjectId
    }

    fun saveFirebaseProjectId(projectId: String) {
        prefs.edit().putString("custom_firebase_project_id", projectId.trim()).apply()
    }

    fun getFirebaseApiKey(): String {
        val custom = getSecretPref("custom_firebase_api_key")
        return if (custom.isNotBlank()) custom else firebaseApiKey
    }

    fun getIdentityToolkitApiKey(): String {
        val activeKey = getFirebaseApiKey().trim()
        if (activeKey.startsWith("AIza")) {
            return activeKey
        }
        return "AIzaSyAWFiu5dp-5yFykugONMOmN9IgfgKq6mow"
    }

    fun saveFirebaseApiKey(apiKey: String) {
        putSecretPref("custom_firebase_api_key", apiKey)
    }

    // --- SharedPreferences Auth Storage ---

    fun saveAccessToken(token: String, email: String = "", name: String = "", avatarUrl: String = "") {
        val encToken = SecurityHelper.encryptString(token)
        val editor = prefs.edit()
            .putString("drive_access_token", encToken)
            .putLong("drive_token_saved_time", System.currentTimeMillis())
            .putBoolean("drive_linked", true)
            .putBoolean("drive_needs_reauth", false)
            .putString("access_token", encToken)
            .putLong("token_saved_time", System.currentTimeMillis())
        if (!prefs.contains("drive_auto_backup_enabled")) {
            editor.putBoolean("drive_auto_backup_enabled", true)
        }
        if (email.isNotBlank()) {
            editor.putString("drive_account_email", email)
            editor.putString("google_email", email)
        }
        if (name.isNotBlank()) {
            editor.putString("drive_account_name", name)
            editor.putString("google_name", name)
        }
        if (avatarUrl.isNotBlank()) {
            editor.putString("drive_account_avatar", avatarUrl)
            editor.putString("google_avatar_url", avatarUrl)
        }
        editor.apply()
    }

    fun getAccessToken(): String? {
        val token = getSecretPref("drive_access_token").ifBlank { getSecretPref("access_token") }
        if (token.isBlank()) return null
        val savedTime = prefs.getLong("drive_token_saved_time", prefs.getLong("token_saved_time", 0L))
        // Google OAuth access tokens expire after ~1 hour; refresh proactively at 55 minutes without wiping account metadata
        if (System.currentTimeMillis() - savedTime > 3300000L) {
            return null
        }
        return token
    }

    suspend fun trySilentRefreshDriveToken(): String? = suspendCancellableCoroutine { cont ->
        try {
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(DRIVE_SCOPES)
                .build()
            Identity.getAuthorizationClient(context)
                .authorize(request)
                .addOnSuccessListener { result ->
                    if (!result.hasResolution() && !result.accessToken.isNullOrBlank()) {
                        val freshToken = result.accessToken!!
                        saveAccessToken(freshToken)
                        if (cont.isActive) cont.resume(freshToken)
                    } else {
                        if (cont.isActive) cont.resume(null)
                    }
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Silent Drive token refresh failed", e)
            if (cont.isActive) cont.resume(null)
        }
    }

    fun hasGoogleDriveToken(): Boolean = getAccessToken() != null
    fun isGoogleDriveConnected(): Boolean = isDriveLinked()
    fun isDriveLinked(): Boolean =
        prefs.getBoolean("drive_linked", false) ||
            hasGoogleDriveToken() ||
            !prefs.getString("drive_account_email", "").isNullOrBlank()

    fun isDriveAutoBackupEnabled(): Boolean = prefs.getBoolean("drive_auto_backup_enabled", true)

    fun setDriveAutoBackupEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("drive_auto_backup_enabled", enabled).apply()
    }

    fun getDriveAccountEmail(): String =
        prefs.getString("drive_account_email", null)?.takeIf { it.isNotBlank() }
            ?: prefs.getString("google_email", "")
            ?: ""

    fun getDriveAccountName(): String =
        prefs.getString("drive_account_name", null)?.takeIf { it.isNotBlank() }
            ?: prefs.getString("google_name", "")
            ?: ""

    fun getDriveLastBackupTs(): Long = prefs.getLong("drive_last_backup_ts", 0L)
    fun getDriveBackupSizeBytes(): Long = prefs.getLong("drive_backup_size_bytes", 0L)
    fun getDriveLastStatus(): String = prefs.getString("drive_last_status", "") ?: ""
    fun isDriveNeedsReauth(): Boolean = prefs.getBoolean("drive_needs_reauth", false)

    fun getGoogleEmail(): String = if (isDriveLinked()) getDriveAccountEmail() else ""
    fun getGoogleName(): String = if (isDriveLinked()) getDriveAccountName() else ""

    fun getEmail(): String {
        // Primary CashBook / Firebase account ALWAYS takes precedence so connecting Google Drive never switches workspaces
        val userEmail = prefs.getString("user_email", "") ?: ""
        if (userEmail.isNotBlank()) return userEmail
        val oldEmail = prefs.getString("email", "") ?: ""
        if (oldEmail.isNotBlank()) return oldEmail
        val googleEmail = getGoogleEmail()
        if (googleEmail.isNotBlank()) return googleEmail
        return ""
    }

    fun getName(): String {
        val userName = prefs.getString("user_name", "") ?: ""
        if (userName.isNotBlank()) return userName
        val oldName = prefs.getString("name", "") ?: ""
        if (oldName.isNotBlank()) return oldName
        val googleName = getGoogleName()
        if (googleName.isNotBlank()) return googleName
        return ""
    }

    fun getAvatarUrl(): String =
        prefs.getString("drive_account_avatar", null)?.takeIf { it.isNotBlank() }
            ?: prefs.getString("google_avatar_url", "")
            ?: ""

    fun getDeviceId(): String {
        var id = prefs.getString("device_id", "")
        if (id.isNullOrBlank()) {
            id = java.util.UUID.randomUUID().toString()
            prefs.edit().putString("device_id", id).apply()
        }
        return id
    }

    fun clearGoogleAuth() {
        prefs.edit()
            .remove("drive_access_token")
            .remove("drive_token_saved_time")
            .remove("drive_linked")
            .remove("drive_needs_reauth")
            .remove("drive_account_email")
            .remove("drive_account_name")
            .remove("drive_account_avatar")
            .remove("drive_last_backup_ts")
            .remove("drive_backup_size_bytes")
            .remove("drive_last_status")
            .remove("drive_backup_file_id")
            .remove("access_token")
            .remove("google_email")
            .remove("google_name")
            .remove("google_avatar_url")
            .remove("token_saved_time")
            .apply()
    }

    fun disconnectGoogleDrive() {
        clearGoogleAuth()
    }

    fun clearAuth() {
        clearGoogleAuth()
    }

    fun isRealCloudAccount(): Boolean {
        val email = getEmail().trim().lowercase()
        if (email.isBlank() || email == "offline@cashbook.local" || email.contains("offline.local")) {
            return false
        }
        return isUserSignedIn()
    }

    fun isUserSignedIn(): Boolean = isUserLoggedIn() || hasGoogleDriveToken()

    fun getPendingCloudAccountStatus(): String =
        (prefs.getString("pending_cloud_account_status", "") ?: "").trim()

    fun getPendingCloudAccountEmail(): String =
        (prefs.getString("pending_cloud_account_email", "") ?: "").trim().lowercase()

    fun hasPendingCloudAccountSync(email: String = getEmail()): Boolean {
        val cleanEmail = email.trim().lowercase()
        val pendingEmail = getPendingCloudAccountEmail()
        val status = getPendingCloudAccountStatus()
        return cleanEmail.isNotBlank() &&
            !cleanEmail.endsWith(".local") &&
            pendingEmail == cleanEmail &&
            status.isNotBlank()
    }

    fun markPendingCloudAccountSync(
        email: String,
        name: String,
        username: String,
        plainPass: String,
        status: String = "PENDING_CREATE"
    ) {
        val cleanEmail = email.trim().lowercase()
        if (cleanEmail.isBlank() || cleanEmail.endsWith(".local")) return
        prefs.edit()
            .putString("pending_cloud_account_email", cleanEmail)
            .putString("pending_cloud_account_name", name.trim())
            .putString("pending_cloud_account_username", username.trim().lowercase())
            .putString("pending_cloud_account_status", status)
            .commit()
        if (plainPass.trim().isNotBlank() && status == "PENDING_CREATE") {
            putSecretPref("pending_cloud_account_pass", plainPass.trim(), commit = true)
        } else {
            putSecretPref("pending_cloud_account_pass", "", commit = true)
        }
    }

    fun clearPendingCloudAccountSync() {
        prefs.edit()
            .remove("pending_cloud_account_email")
            .remove("pending_cloud_account_name")
            .remove("pending_cloud_account_username")
            .remove("pending_cloud_account_status")
            .remove("pending_cloud_account_pass")
            .commit()
    }

    // --- Firestore REST Helper Methods ---

    private fun buildFirestoreFields(vararg pairs: Pair<String, Any>): JSONObject {
        val fields = JSONObject()
        for ((key, value) in pairs) {
            val valObj = JSONObject()
            when (value) {
                is String -> valObj.put("stringValue", value)
                is Long -> valObj.put("integerValue", value.toString())
                is Int -> valObj.put("integerValue", value.toString())
                is Boolean -> valObj.put("booleanValue", value)
                else -> valObj.put("stringValue", value.toString())
            }
            fields.put(key, valObj)
        }
        val root = JSONObject()
        root.put("fields", fields)
        return root
    }

    private fun parseFirestoreUser(docObj: JSONObject): RegisteredAccount {
        val fields = docObj.optJSONObject("fields") ?: JSONObject()
        val name = fields.optJSONObject("name")?.optString("stringValue", "") ?: ""
        val email = fields.optJSONObject("email")?.optString("stringValue", "") ?: ""
        val username = fields.optJSONObject("username")?.optString("stringValue", "") ?: ""
        val pass = fields.optJSONObject("pass")?.optString("stringValue", "") ?: ""
        return RegisteredAccount(name, email, username, pass)
    }

    private fun sanitizedAccountKey(emailOrUser: String): String =
        emailOrUser.trim().lowercase().replace(Regex("[^a-zA-Z0-9_]"), "_")

    private fun markEmailTrustedOnThisDevice(identifier: String) {
        val clean = identifier.trim().lowercase()
        if (clean.isBlank() || clean.endsWith(".local") || clean == "admin" || clean == "superadmin" || clean == "admin@cashbook.com") return
        val existing = (prefs.getString("trusted_device_emails", "") ?: "")
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .toMutableSet()
        if (existing.add(clean)) {
            prefs.edit().putString("trusted_device_emails", existing.joinToString(",")).apply()
        }
    }

    private fun isEmailTrustedLocally(vararg identifiers: String): Boolean {
        val trustedSet = (prefs.getString("trusted_device_emails", "") ?: "")
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .toSet()
        val driveEmail = getDriveAccountEmail().trim().lowercase()
        val savedUser = (prefs.getString("username", "") ?: "").trim().lowercase()
        val savedEmail = (prefs.getString("user_email", "") ?: "").trim().lowercase()
        return identifiers.any { raw ->
            val id = raw.trim().lowercase()
            id.isNotBlank() && (
                id in trustedSet ||
                    (driveEmail.isNotBlank() && id == driveEmail) ||
                    (savedEmail.isNotBlank() && id == savedEmail) ||
                    (savedUser.isNotBlank() && id == savedUser)
                )
        }
    }

    private fun setPassResetMethodLocal(identifier: String, method: String, ts: Long = System.currentTimeMillis()) {
        val key = sanitizedAccountKey(identifier)
        if (key.isBlank()) return
        val editor = prefs.edit()
        if (method.isBlank()) {
            editor.remove("pass_reset_method_$key")
            editor.remove("pass_updated_at_$key")
            editor.remove("pw_reset_ts_$key")
        } else {
            editor.putString("pass_reset_method_$key", method)
            editor.putLong("pass_updated_at_$key", ts)
            editor.putLong("pw_reset_ts_$key", ts)
        }
        editor.commit()
    }

    private fun getPassResetMethodLocal(identifier: String): String {
        val key = sanitizedAccountKey(identifier)
        if (key.isBlank()) return ""
        return (prefs.getString("pass_reset_method_$key", "") ?: "").trim()
    }

    private fun saveLocalRecoveryMetadata(
        identifier: String,
        question: String? = null,
        answerHash: String? = null,
        recoveryGoogleEmail: String? = null
    ) {
        val key = sanitizedAccountKey(identifier)
        if (key.isBlank()) return
        val editor = prefs.edit()
        if (question != null) editor.putString("sec_q_$key", question.trim())
        if (recoveryGoogleEmail != null) editor.putString("rec_google_$key", recoveryGoogleEmail.trim().lowercase())
        editor.apply()
        if (answerHash != null) {
            putSecretPref("sec_a_$key", answerHash.trim(), commit = true)
        }
    }

    private fun saveLocalOneTimeRecoveryCode(identifier: String, codeHash: String, expiryMs: Long) {
        val key = sanitizedAccountKey(identifier)
        if (key.isBlank()) return
        if (codeHash.isBlank() || expiryMs <= 0L) {
            prefs.edit().remove("rec_code_exp_$key").commit()
            putSecretPref("rec_code_hash_$key", "", commit = true)
        } else {
            prefs.edit().putLong("rec_code_exp_$key", expiryMs).commit()
            putSecretPref("rec_code_hash_$key", codeHash, commit = true)
        }
    }

    private fun getLocalOneTimeRecoveryCode(identifier: String): Pair<String, Long> {
        val key = sanitizedAccountKey(identifier)
        if (key.isBlank()) return Pair("", 0L)
        val hash = getSecretPref("rec_code_hash_$key").trim()
        val exp = prefs.getLong("rec_code_exp_$key", 0L)
        return Pair(hash, exp)
    }

    private fun getLocalRecoveryMetadata(identifier: String): Triple<String, String, String> {
        val key = sanitizedAccountKey(identifier)
        if (key.isBlank()) return Triple("", "", "")
        val q = (prefs.getString("sec_q_$key", "") ?: "").trim()
        val aHash = getSecretPref("sec_a_$key").trim()
        val recGoogle = (prefs.getString("rec_google_$key", "") ?: "").trim().lowercase()
        return Triple(q, aHash, recGoogle)
    }

    private fun syncUserToMasterCloud(acc: RegisteredAccount): Boolean {
        return try {
            val cleanEmail = acc.email.trim().lowercase()
            val cleanUser = acc.username.trim().lowercase()
            if (cleanEmail.isBlank() && cleanUser.isBlank()) return false

            val targetKey = cleanEmail.ifBlank { cleanUser }
            val docId = "user_" + targetKey.replace(Regex("[^a-zA-Z0-9_]"), "_")
            val hashedPass = if (acc.pass.isBlank()) "" else SecurityHelper.hashSecret(acc.pass)
            val (secQ, secAHash, recGoogle) = getLocalRecoveryMetadata(targetKey)
            val (recCodeHash, recCodeExp) = getLocalOneTimeRecoveryCode(targetKey)
            val resetMethod = getPassResetMethodLocal(targetKey)
            val passUpdatedTs = prefs.getLong("pass_updated_at_${sanitizedAccountKey(targetKey)}", 0L)
            val pairs = mutableListOf<Pair<String, Any>>(
                "name" to acc.name.trim(),
                "email" to cleanEmail,
                "username" to cleanUser,
                "pass" to hashedPass,
                "updatedAt" to System.currentTimeMillis()
            )
            val isRealNonAdmin = !cleanEmail.endsWith(".local") &&
                cleanEmail != "admin@cashbook.com" &&
                cleanUser != "admin" &&
                cleanUser != "superadmin"
            if (isRealNonAdmin && isEmailTrustedLocally(cleanEmail, cleanUser)) {
                pairs.add("trustedDeviceId" to getDeviceId())
            }
            if (secQ.isNotBlank() && secAHash.isNotBlank()) {
                pairs.add("securityQuestion" to secQ)
                pairs.add("securityAnswerHash" to secAHash)
            }
            if (recGoogle.isNotBlank()) {
                pairs.add("recoveryGoogleEmail" to recGoogle)
            }
            if (recCodeHash.isNotBlank() && recCodeExp > System.currentTimeMillis()) {
                pairs.add("recoveryCodeHash" to recCodeHash)
                pairs.add("recoveryCodeExpiry" to recCodeExp)
            } else {
                pairs.add("recoveryCodeHash" to "")
                pairs.add("recoveryCodeExpiry" to 0L)
            }
            if (resetMethod.isNotBlank()) {
                pairs.add("passResetMethod" to resetMethod)
                if (passUpdatedTs > 0L) pairs.add("passUpdatedAt" to passUpdatedTs)
            } else {
                pairs.add("passResetMethod" to "")
            }

            val payload = buildFirestoreFields(*pairs.toTypedArray())
            val idToken = getFirebaseAuthToken()
            val usersOk = patchOrPostFirestoreDoc("users", docId, payload, idToken)
            // Mirror inside cashbooks collection so direct lookup works even if /users collection rules differ
            val mirrorId = "useraccount_" + targetKey.replace(Regex("[^a-zA-Z0-9_]"), "_")
            val mirrorOk = patchOrPostFirestoreDoc("cashbooks", mirrorId, payload, idToken)
            usersOk || mirrorOk
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error syncing user to Firestore", e)
            false
        }
    }

    private fun extractAccountWithTimestampFromCashbookFields(fields: JSONObject, targetClean: String): Pair<RegisteredAccount, Long>? {
        val dataJson = fields.optJSONObject("dataJson")?.optString("stringValue", "") ?: ""
        if (dataJson.isBlank()) return null
        return try {
            val root = JSONObject(dataJson)
            val docTs = root.optLong("timestamp", 0L).coerceAtLeast(
                fields.optJSONObject("updatedAt")?.optString("integerValue", "0")?.toLongOrNull() ?: 0L
            )
            val info = root.optJSONObject("account_info")
            if (info != null) {
                val e = info.optString("user_email", "").trim()
                val u = info.optString("username", "").trim()
                val n = info.optString("user_name", "").trim()
                val p = info.optString("user_password", "").trim()
                if (e.equals(targetClean, true) || u.equals(targetClean, true) ||
                    (e.contains("@") && e.substringBefore("@").equals(targetClean, true))) {
                    return Pair(RegisteredAccount(n, e, u, p), docTs)
                }
            }
            val globalArr = root.optJSONArray("global_accounts")
            if (globalArr != null) {
                for (i in 0 until globalArr.length()) {
                    val obj = globalArr.getJSONObject(i)
                    val e = obj.optString("email", "").trim()
                    val u = obj.optString("username", "").trim()
                    val n = obj.optString("name", "").trim()
                    val p = obj.optString("pass", "").trim()
                    if (e.equals(targetClean, true) || u.equals(targetClean, true) ||
                        (e.contains("@") && e.substringBefore("@").equals(targetClean, true))) {
                        return Pair(RegisteredAccount(n, e, u, p), docTs)
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractAccountFromCashbookFields(fields: JSONObject, targetClean: String): RegisteredAccount? {
        return extractAccountWithTimestampFromCashbookFields(fields, targetClean)?.first
    }

    private fun findUserAccountDirectlyCloud(input: String): RegisteredAccount? {
        val cleanInput = input.trim().lowercase()
        if (cleanInput.isBlank()) return null
        val idToken = getFirebaseAuthToken()

        val keyVariants = mutableListOf(cleanInput.replace(Regex("[^a-zA-Z0-9_]"), "_"))
        if (cleanInput.contains("@")) {
            val prefixSanitized = cleanInput.substringBefore("@").replace(Regex("[^a-zA-Z0-9_]"), "_")
            if (!keyVariants.contains(prefixSanitized)) keyVariants.add(prefixSanitized)
        }

        val candidates = mutableListOf<Pair<RegisteredAccount, Long>>()

        for (sanitized in keyVariants) {
            // 1. Direct GET /users/user_<sanitized>
            fetchFirestoreFields("users", "user_$sanitized", idToken)?.let { f ->
                val e = f.optJSONObject("email")?.optString("stringValue", "")?.trim() ?: ""
                val u = f.optJSONObject("username")?.optString("stringValue", "")?.trim() ?: ""
                val n = f.optJSONObject("name")?.optString("stringValue", "")?.trim() ?: ""
                val p = f.optJSONObject("pass")?.optString("stringValue", "")?.trim() ?: ""
                val ts = f.optJSONObject("updatedAt")?.optString("integerValue", "0")?.toLongOrNull() ?: 0L
                if (e.isNotBlank() || u.isNotBlank()) {
                    candidates.add(Pair(RegisteredAccount(n, e, u, p), ts))
                }
            }
            // 2. Direct GET /cashbooks/useraccount_<sanitized>
            fetchFirestoreFields("cashbooks", "useraccount_$sanitized", idToken)?.let { f ->
                val e = f.optJSONObject("email")?.optString("stringValue", "")?.trim() ?: ""
                val u = f.optJSONObject("username")?.optString("stringValue", "")?.trim() ?: ""
                val n = f.optJSONObject("name")?.optString("stringValue", "")?.trim() ?: ""
                val p = f.optJSONObject("pass")?.optString("stringValue", "")?.trim() ?: ""
                val ts = f.optJSONObject("updatedAt")?.optString("integerValue", "0")?.toLongOrNull() ?: 0L
                if (e.isNotBlank() || u.isNotBlank()) {
                    candidates.add(Pair(RegisteredAccount(n, e, u, p), ts))
                }
            }
            // 3. Direct GET /cashbooks/cashbook_<sanitized> -> parse account_info / global_accounts inside dataJson
            fetchFirestoreFields("cashbooks", "cashbook_$sanitized", idToken)?.let { f ->
                extractAccountWithTimestampFromCashbookFields(f, cleanInput)?.let { found ->
                    candidates.add(found)
                }
            }
        }

        if (candidates.isEmpty()) return null
        return candidates
            .sortedWith(compareByDescending<Pair<RegisteredAccount, Long>> { it.second }.thenByDescending { it.first.pass.isNotBlank() })
            .first()
            .first
    }

    private fun getDeletedAccountTombstones(): Set<String> {
        return prefs.getStringSet("deleted_cloud_accounts", emptySet())
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?: emptySet()
    }

    private fun markAccountDeletedLocally(vararg identifiers: String) {
        val updated = getDeletedAccountTombstones().toMutableSet()
        identifiers.forEach { raw ->
            val clean = raw.trim().lowercase()
            if (clean.isNotBlank()) updated.add(clean)
        }
        prefs.edit().putStringSet("deleted_cloud_accounts", updated).commit()
    }

    private fun clearDeletedAccountTombstone(vararg identifiers: String) {
        val updated = getDeletedAccountTombstones().toMutableSet()
        var changed = false
        identifiers.forEach { raw ->
            val clean = raw.trim().lowercase()
            if (clean.isNotBlank() && updated.remove(clean)) changed = true
        }
        if (changed) {
            prefs.edit().putStringSet("deleted_cloud_accounts", updated).commit()
        }
    }

    fun getCloudRegistryStatus(): CloudRegistryStatus {
        val succeeded = prefs.getBoolean("cloud_registry_fetch_ok", false)
        val lastSync = prefs.getLong("cloud_registry_last_sync_ms", 0L)
        val keys = prefs.getStringSet("cloud_registry_synced_keys", emptySet())
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?: emptySet()
        val err = prefs.getString("cloud_registry_last_error", "") ?: ""
        return CloudRegistryStatus(succeeded, lastSync, keys, err)
    }

    private fun saveCloudRegistryStatus(status: CloudRegistryStatus) {
        prefs.edit()
            .putBoolean("cloud_registry_fetch_ok", status.cloudFetchSucceeded)
            .putLong("cloud_registry_last_sync_ms", status.lastSyncedAtMillis)
            .putStringSet("cloud_registry_synced_keys", status.cloudSyncedKeys)
            .putString("cloud_registry_last_error", status.errorMessage)
            .commit()
    }

    private fun deleteFirestoreAccountDocs(vararg identifiers: String): Boolean {
        val projId = SecurityHelper.urlEncode(getFirebaseProjectId())
        val apiKey = SecurityHelper.urlEncode(getFirebaseApiKey())
        val idToken = getFirebaseAuthToken()
        val variants = identifiers.map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .flatMap { raw ->
                listOfNotNull(
                    raw.replace(Regex("[^a-zA-Z0-9_]"), "_"),
                    if (raw.contains("@")) raw.substringBefore("@").replace(Regex("[^a-zA-Z0-9_]"), "_") else null
                )
            }
            .distinct()
        if (variants.isEmpty()) return false
        var allSucceeded = true
        for (sanitized in variants) {
            val urls = listOf(
                "https://firestore.googleapis.com/v1/projects/$projId/databases/(default)/documents/users/${SecurityHelper.urlEncode("user_$sanitized")}?key=$apiKey",
                "https://firestore.googleapis.com/v1/projects/$projId/databases/(default)/documents/cashbooks/${SecurityHelper.urlEncode("useraccount_$sanitized")}?key=$apiKey"
            )
            for (url in urls) {
                try {
                    val reqBuilder = Request.Builder().url(url).delete()
                    idToken?.let { token -> reqBuilder.addHeader("Authorization", "Bearer $token") }
                    client.newCall(reqBuilder.build()).execute().use { res ->
                        if (!res.isSuccessful && res.code != 404) {
                            allSucceeded = false
                        }
                    }
                } catch (_: Exception) {
                    allSucceeded = false
                }
            }
        }
        return allSucceeded
    }

    suspend fun addUserCloudDetailed(name: String, email: String, username: String, pass: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!isSuperAdminLoggedIn()) return@withContext Pair(false, "Super Admin sign-in required.")
        val cleanName = name.trim()
        val cleanEmail = email.trim().lowercase()
        val cleanPass = pass.trim()
        val cleanUser = username.trim().lowercase().ifBlank {
            if (cleanEmail.contains("@")) cleanEmail.substringBefore("@") else ""
        }

        if (cleanEmail.isBlank() && cleanUser.isBlank()) {
            return@withContext Pair(false, "Email address or username is required.")
        }
        if (cleanEmail.isNotBlank() && (cleanEmail.endsWith(".local") || !android.util.Patterns.EMAIL_ADDRESS.matcher(cleanEmail).matches())) {
            return@withContext Pair(false, "Please enter a valid email address.")
        }
        if (cleanPass.length < 6) {
            return@withContext Pair(false, "Password must be at least 6 characters.")
        }

        val existingCloud = fetchFirebaseAccountsCloud()
        val duplicate = existingCloud.any { acc ->
            (cleanEmail.isNotBlank() && acc.email.equals(cleanEmail, ignoreCase = true)) ||
                (cleanUser.isNotBlank() && acc.username.equals(cleanUser, ignoreCase = true))
        }
        if (duplicate) {
            return@withContext Pair(false, "An account with this email or username already exists.")
        }

        clearDeletedAccountTombstone(cleanEmail, cleanUser)
        val hashedPass = SecurityHelper.hashSecret(cleanPass)
        val newAcc = RegisteredAccount(
            name = cleanName.ifBlank { cleanUser.ifBlank { cleanEmail.substringBefore("@") } },
            email = cleanEmail,
            username = cleanUser,
            pass = hashedPass
        )

        val currentList = getGlobalAccounts().toMutableList()
        currentList.add(newAcc)
        replaceGlobalAccounts(currentList)

        val activeApiKey = getIdentityToolkitApiKey()
        if (cleanEmail.contains("@") && activeApiKey.startsWith("AIza")) {
            try {
                val url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${SecurityHelper.urlEncode(activeApiKey)}"
                val payload = JSONObject().apply {
                    put("email", cleanEmail)
                    put("password", cleanPass)
                    put("returnSecureToken", false)
                }.toString().toRequestBody("application/json".toMediaType())
                client.newCall(Request.Builder().url(url).post(payload).build()).execute().close()
            } catch (_: Exception) { }
        }

        val cloudSaved = syncUserToMasterCloud(newAcc)
        val prevStatus = getCloudRegistryStatus()
        val updatedKeys = prevStatus.cloudSyncedKeys.toMutableSet()
        if (cloudSaved) {
            if (cleanEmail.isNotBlank()) updatedKeys.add(cleanEmail)
            if (cleanUser.isNotBlank()) updatedKeys.add(cleanUser)
        }
        saveCloudRegistryStatus(
            prevStatus.copy(
                cloudFetchSucceeded = cloudSaved || prevStatus.cloudFetchSucceeded,
                lastSyncedAtMillis = if (cloudSaved) System.currentTimeMillis() else prevStatus.lastSyncedAtMillis,
                cloudSyncedKeys = updatedKeys
            )
        )
        Pair(
            true,
            if (cloudSaved) "User added and synced to Cloud!" else "User saved on this device (pending Cloud sync)."
        )
    }

    suspend fun addUserCloud(name: String, email: String, username: String, pass: String): Boolean =
        addUserCloudDetailed(name, email, username, pass).first

    suspend fun updateUserCloudDetailed(
        oldEmail: String,
        oldUsername: String = "",
        newName: String,
        newEmail: String,
        newUsername: String,
        newPass: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!isSuperAdminLoggedIn()) return@withContext Pair(false, "Super Admin sign-in required.")
        try {
            val cleanOldEmail = oldEmail.trim().lowercase()
            val cleanOldUser = oldUsername.trim().lowercase()
            val cleanNewEmail = newEmail.trim().lowercase()
            val cleanNewUser = newUsername.trim().lowercase()
            val cleanNewName = newName.trim()
            val trimmedPass = newPass.trim()

            if (cleanNewEmail.isBlank() && cleanNewUser.isBlank()) {
                return@withContext Pair(false, "Email or username cannot be empty.")
            }
            if (cleanNewEmail.isNotBlank() && (cleanNewEmail.endsWith(".local") || !android.util.Patterns.EMAIL_ADDRESS.matcher(cleanNewEmail).matches())) {
                return@withContext Pair(false, "Please enter a valid email address.")
            }
            if (trimmedPass.isNotBlank() && trimmedPass.length < 6) {
                return@withContext Pair(false, "New password must be at least 6 characters.")
            }

            val globalAccs = getGlobalAccounts().toMutableList()
            val idx = globalAccs.indexOfFirst { acc ->
                (cleanOldEmail.isNotBlank() && acc.email.trim().lowercase() == cleanOldEmail) ||
                    (cleanOldUser.isNotBlank() && acc.username.trim().lowercase() == cleanOldUser) ||
                    (cleanOldEmail.isNotBlank() && acc.username.trim().lowercase() == cleanOldEmail)
            }

            val conflict = globalAccs.withIndex().any { (i, acc) ->
                i != idx && (
                    (cleanNewEmail.isNotBlank() && acc.email.trim().lowercase() == cleanNewEmail) ||
                        (cleanNewUser.isNotBlank() && acc.username.trim().lowercase() == cleanNewUser)
                    )
            }
            if (conflict) {
                return@withContext Pair(false, "Another account already uses that email or username.")
            }

            val resolvedPass = when {
                trimmedPass.isNotBlank() -> SecurityHelper.hashSecret(trimmedPass)
                idx >= 0 -> globalAccs[idx].pass
                else -> ""
            }
            val updatedAcc = RegisteredAccount(
                name = cleanNewName.ifBlank { cleanNewUser.ifBlank { cleanNewEmail.substringBefore("@") } },
                email = cleanNewEmail,
                username = cleanNewUser,
                pass = resolvedPass
            )

            clearDeletedAccountTombstone(cleanNewEmail, cleanNewUser)
            if (idx >= 0) {
                globalAccs[idx] = updatedAcc
            } else {
                globalAccs.add(updatedAcc)
            }
            replaceGlobalAccounts(globalAccs)

            // If email/username key changed, remove old Firestore docs to prevent ghost duplicates
            if ((cleanOldEmail.isNotBlank() && cleanOldEmail != cleanNewEmail) ||
                (cleanOldUser.isNotBlank() && cleanOldUser != cleanNewUser && cleanOldEmail.isBlank())
            ) {
                deleteFirestoreAccountDocs(cleanOldEmail, cleanOldUser)
                markAccountDeletedLocally(cleanOldEmail)
            }

            if (trimmedPass.isNotBlank()) {
                val resetKey = cleanNewEmail.ifBlank { cleanNewUser }
                setPassResetMethodLocal(resetKey, "in_app_reset")
                if (cleanOldEmail.isNotBlank() && cleanOldEmail != resetKey) {
                    setPassResetMethodLocal(cleanOldEmail, "in_app_reset")
                }
            }

            val cloudSaved = syncUserToMasterCloud(updatedAcc)
            val prevStatus = getCloudRegistryStatus()
            val updatedKeys = prevStatus.cloudSyncedKeys.toMutableSet()
            if (cloudSaved) {
                if (cleanOldEmail.isNotBlank() && cleanOldEmail != cleanNewEmail) updatedKeys.remove(cleanOldEmail)
                if (cleanNewEmail.isNotBlank()) updatedKeys.add(cleanNewEmail)
                if (cleanNewUser.isNotBlank()) updatedKeys.add(cleanNewUser)
            }
            saveCloudRegistryStatus(
                prevStatus.copy(
                    cloudFetchSucceeded = cloudSaved || prevStatus.cloudFetchSucceeded,
                    lastSyncedAtMillis = if (cloudSaved) System.currentTimeMillis() else prevStatus.lastSyncedAtMillis,
                    cloudSyncedKeys = updatedKeys
                )
            )
            Pair(
                true,
                if (cloudSaved) "User updated in Cloud!" else "User updated locally (Cloud offline)."
            )
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error updating user in Firestore", e)
            Pair(false, "Unable to update user: ${e.localizedMessage ?: "Error"}")
        }
    }

    suspend fun updateUserCloud(oldEmail: String, newName: String, newEmail: String, newUsername: String, newPass: String): Boolean =
        updateUserCloudDetailed(oldEmail, "", newName, newEmail, newUsername, newPass).first

    suspend fun deleteUserCloudDetailed(emailOrUsername: String, extraUsername: String = ""): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!isSuperAdminLoggedIn()) return@withContext Pair(false, "Super Admin sign-in required.")
        try {
            val cleanTarget = emailOrUsername.trim().lowercase()
            val cleanExtra = extraUsername.trim().lowercase()
            if (cleanTarget.isBlank() && cleanExtra.isBlank()) {
                return@withContext Pair(false, "Invalid account identifier.")
            }
            if (cleanTarget == "admin@cashbook.com" || cleanTarget == "admin" || cleanTarget == "superadmin" ||
                cleanExtra == "admin" || cleanExtra == "superadmin"
            ) {
                return@withContext Pair(false, "Cannot delete the Super Admin account.")
            }

            val existing = getGlobalAccounts().firstOrNull { acc ->
                (cleanTarget.isNotBlank() && (acc.email.equals(cleanTarget, true) || acc.username.equals(cleanTarget, true))) ||
                    (cleanExtra.isNotBlank() && acc.username.equals(cleanExtra, true))
            }
            val identifiers = listOfNotNull(
                cleanTarget.takeIf { it.isNotBlank() },
                cleanExtra.takeIf { it.isNotBlank() },
                existing?.email?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
                existing?.username?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ).distinct()

            val globalAccs = getGlobalAccounts().filterNot { acc ->
                val ae = acc.email.trim().lowercase()
                val au = acc.username.trim().lowercase()
                ae in identifiers || au in identifiers
            }
            replaceGlobalAccounts(globalAccs)
            markAccountDeletedLocally(*identifiers.toTypedArray())

            val cloudDeleted = deleteFirestoreAccountDocs(*identifiers.toTypedArray())
            val prevStatus = getCloudRegistryStatus()
            val updatedKeys = prevStatus.cloudSyncedKeys.toMutableSet().apply {
                removeAll(identifiers.toSet())
            }
            saveCloudRegistryStatus(
                prevStatus.copy(
                    lastSyncedAtMillis = if (cloudDeleted) System.currentTimeMillis() else prevStatus.lastSyncedAtMillis,
                    cloudSyncedKeys = updatedKeys
                )
            )
            Pair(
                true,
                if (cloudDeleted) "User deleted from Cloud and device!" else "User removed locally (Cloud deletion will retry when online)."
            )
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error deleting user from Firestore", e)
            Pair(false, "Failed to delete user: ${e.localizedMessage ?: "Network error"}")
        }
    }

    suspend fun deleteUserCloud(emailToDelete: String): Boolean =
        deleteUserCloudDetailed(emailToDelete).first

    suspend fun fetchFirebaseAccountsCloud(): List<RegisteredAccount> = withContext(Dispatchers.IO) {
        val list = mutableListOf<RegisteredAccount>()
        val confirmedCloudKeys = mutableSetOf<String>()
        val tombstones = getDeletedAccountTombstones()
        var firestoreFetchSucceeded = false
        var fetchError = ""

        // 1. Fetch from Firestore users collection with pagination so >20 accounts are never truncated
        try {
            val projId = SecurityHelper.urlEncode(getFirebaseProjectId())
            val apiKey = SecurityHelper.urlEncode(getFirebaseApiKey())
            var nextPageToken: String? = null
            var pagesFetched = 0
            do {
                val tokenParam = if (!nextPageToken.isNullOrBlank()) "&pageToken=${SecurityHelper.urlEncode(nextPageToken!!)}" else ""
                val firestoreUsersUrl = "https://firestore.googleapis.com/v1/projects/$projId/databases/(default)/documents/users?pageSize=300$tokenParam&key=$apiKey"
                val reqBuilder = Request.Builder().url(firestoreUsersUrl).get()
                getFirebaseAuthToken()?.let { token -> reqBuilder.addHeader("Authorization", "Bearer $token") }
                val req = reqBuilder.build()
                var newPageToken: String? = null
                client.newCall(req).execute().use { response ->
                    if (response.isSuccessful) {
                        firestoreFetchSucceeded = true
                        val bodyStr = response.body?.string() ?: ""
                        if (bodyStr.isNotBlank()) {
                            val root = JSONObject(bodyStr)
                            newPageToken = root.optString("nextPageToken", "").ifBlank { null }
                            val docs = root.optJSONArray("documents")
                            if (docs != null) {
                                for (i in 0 until docs.length()) {
                                    val doc = docs.getJSONObject(i)
                                    val fields = doc.optJSONObject("fields") ?: continue
                                    val n = fields.optJSONObject("name")?.optString("stringValue", "")?.trim() ?: ""
                                    val e = fields.optJSONObject("email")?.optString("stringValue", "")?.trim() ?: ""
                                    val un = fields.optJSONObject("username")?.optString("stringValue", "")?.trim() ?: ""
                                    val p = fields.optJSONObject("pass")?.optString("stringValue", "")?.trim() ?: ""
                                    val cleanE = e.lowercase()
                                    val cleanUn = un.lowercase()
                                    val isStub = cleanE.endsWith(".local") || cleanUn == "offline_user"
                                    val isTombstoned = (cleanE.isNotBlank() && cleanE in tombstones) ||
                                        (cleanUn.isNotBlank() && cleanUn in tombstones)
                                    if (!isStub && !isTombstoned && (cleanE.isNotBlank() || cleanUn.isNotBlank())) {
                                        val alreadyAdded = list.any {
                                            (cleanE.isNotBlank() && it.email.equals(cleanE, true)) ||
                                                (cleanUn.isNotBlank() && it.username.equals(cleanUn, true))
                                        }
                                        if (!alreadyAdded) {
                                            list.add(RegisteredAccount(n, e, un, p))
                                            if (cleanE.isNotBlank()) confirmedCloudKeys.add(cleanE)
                                            if (cleanUn.isNotBlank()) confirmedCloudKeys.add(cleanUn)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        fetchError = "Cloud HTTP ${response.code}"
                    }
                }
                nextPageToken = newPageToken
                pagesFetched++
            } while (!nextPageToken.isNullOrBlank() && pagesFetched < 5)
        } catch (e: Exception) {
            fetchError = "Offline or Cloud unreachable"
            Log.e("GoogleDriveSyncManager", "Error fetching cloud accounts from Firestore /users", e)
        }

        // 2. Merge local accounts carefully:
        //    - If Firestore succeeded, do NOT resurrect accounts deleted in Cloud unless they are actively pending upload or Super Admin.
        //    - If Firestore was offline/unreachable, preserve cached local accounts so Super Admin still sees them offline.
        val localAccs = getGlobalAccounts()
        for (acc in localAccs) {
            val cleanLocalEmail = acc.email.trim().lowercase()
            val cleanLocalUser = acc.username.trim().lowercase()
            if (cleanLocalEmail.endsWith(".local") || cleanLocalUser == "offline_user") continue
            if (cleanLocalEmail in tombstones || (cleanLocalUser.isNotBlank() && cleanLocalUser in tombstones)) continue

            val existingIdx = list.indexOfFirst {
                (cleanLocalEmail.isNotBlank() && it.email.equals(cleanLocalEmail, ignoreCase = true)) ||
                    (cleanLocalUser.isNotBlank() && it.username.equals(cleanLocalUser, ignoreCase = true))
            }
            val isSuperAdminEntry = cleanLocalEmail == "admin@cashbook.com" || cleanLocalUser == "admin"
            val isPendingCreate = cleanLocalEmail.isNotBlank() && hasPendingCloudAccountSync(cleanLocalEmail)

            if (existingIdx < 0) {
                if (!firestoreFetchSucceeded || isPendingCreate || isSuperAdminEntry) {
                    if (cleanLocalEmail.isNotBlank() || cleanLocalUser.isNotBlank()) {
                        list.add(acc)
                        if (firestoreFetchSucceeded && (isPendingCreate || isSuperAdminEntry)) {
                            if (syncUserToMasterCloud(acc)) {
                                if (cleanLocalEmail.isNotBlank()) confirmedCloudKeys.add(cleanLocalEmail)
                                if (cleanLocalUser.isNotBlank()) confirmedCloudKeys.add(cleanLocalUser)
                            }
                        }
                    }
                }
            } else {
                val resetKey = "pw_reset_ts_" + (cleanLocalEmail.ifBlank { cleanLocalUser }).replace(Regex("[^a-zA-Z0-9_]"), "_")
                val localResetTs = prefs.getLong(resetKey, 0L)
                if (localResetTs > 0L && acc.pass.isNotBlank() && list[existingIdx].pass != acc.pass) {
                    list[existingIdx] = acc
                    try { syncUserToMasterCloud(acc) } catch (_: Exception) {}
                }
            }
        }

        if (firestoreFetchSucceeded) {
            replaceGlobalAccounts(list)
        } else if (list.isNotEmpty()) {
            saveGlobalAccounts(list)
        }

        val prevStatus = getCloudRegistryStatus()
        saveCloudRegistryStatus(
            CloudRegistryStatus(
                cloudFetchSucceeded = firestoreFetchSucceeded,
                lastSyncedAtMillis = if (firestoreFetchSucceeded) System.currentTimeMillis() else prevStatus.lastSyncedAtMillis,
                cloudSyncedKeys = if (firestoreFetchSucceeded) confirmedCloudKeys else prevStatus.cloudSyncedKeys,
                errorMessage = if (firestoreFetchSucceeded) "" else fetchError.ifBlank { "Offline — showing cached accounts" }
            )
        )
        return@withContext getGlobalAccounts()
    }

    suspend fun checkEmailExistsCloud(input: String): Boolean = withContext(Dispatchers.IO) {
        val cleanInput = input.trim().lowercase()
        if (cleanInput.isBlank()) return@withContext false

        // 1. Check local memory/prefs
        if (checkEmailExists(cleanInput)) return@withContext true

        // 2. Direct lookup in Firestore (/users/user_<email> and /cashbooks/cashbook_<email>)
        findUserAccountDirectlyCloud(cleanInput)?.let { found ->
            saveGlobalAccounts(listOf(found))
            return@withContext true
        }

        // 3. Fetch accounts from Firestore directory first (avoids burning Firebase Identity Toolkit quota on createAuthUri)
        val cloudAccounts = fetchFirebaseAccountsCloud()
        val foundInFirestore = cloudAccounts.any { acc ->
            val accEmail = acc.email.trim().lowercase()
            val accUser = acc.username.trim().lowercase()
            val accName = acc.name.trim().lowercase()
            cleanInput == accEmail ||
            cleanInput == accUser ||
            cleanInput == accName ||
            (accEmail.contains("@") && cleanInput == accEmail.substringBefore("@"))
        }
        if (foundInFirestore) return@withContext true

        // 4. Only query Firebase Auth createAuthUri for full email inputs not found in Firestore directory
        val activeApiKey = getIdentityToolkitApiKey()
        if (cleanInput.contains("@") && activeApiKey.startsWith("AIza")) {
            try {
                val url = "https://identitytoolkit.googleapis.com/v1/accounts:createAuthUri?key=${SecurityHelper.urlEncode(activeApiKey)}"
                val payload = JSONObject().apply {
                    put("identifier", cleanInput)
                    put("continueUri", "https://localhost")
                }.toString().toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url(url).post(payload).build()
                client.newCall(req).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    if (response.isSuccessful && bodyStr.isNotBlank()) {
                        val json = JSONObject(bodyStr)
                        if (json.optBoolean("registered", false)) {
                            return@withContext true
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("GoogleDriveSyncManager", "Error checking Firebase createAuthUri", e)
            }
        }

        false
    }

    private suspend fun resolveEmailForAccountInput(input: String): String = withContext(Dispatchers.IO) {
        val cleanInput = input.trim().lowercase()
        if (cleanInput.isBlank()) return@withContext ""
        if (cleanInput.contains("@") && android.util.Patterns.EMAIL_ADDRESS.matcher(cleanInput).matches()) {
            return@withContext cleanInput
        }
        val localMatch = getGlobalAccounts().firstOrNull { acc ->
            val accEmail = acc.email.trim().lowercase()
            val accUser = acc.username.trim().lowercase()
            val accName = acc.name.trim().lowercase()
            accEmail.contains("@") && (cleanInput == accUser || cleanInput == accName || cleanInput == accEmail.substringBefore("@"))
        }
        if (localMatch != null && android.util.Patterns.EMAIL_ADDRESS.matcher(localMatch.email.trim()).matches()) {
            return@withContext localMatch.email.trim().lowercase()
        }
        val directMatch = findUserAccountDirectlyCloud(cleanInput)
        if (directMatch != null && android.util.Patterns.EMAIL_ADDRESS.matcher(directMatch.email.trim()).matches()) {
            return@withContext directMatch.email.trim().lowercase()
        }
        val cloudMatch = fetchFirebaseAccountsCloud().firstOrNull { acc ->
            val accEmail = acc.email.trim().lowercase()
            val accUser = acc.username.trim().lowercase()
            val accName = acc.name.trim().lowercase()
            accEmail.contains("@") && (cleanInput == accUser || cleanInput == accName || cleanInput == accEmail.substringBefore("@"))
        }
        return@withContext cloudMatch?.email?.trim()?.lowercase()?.takeIf {
            android.util.Patterns.EMAIL_ADDRESS.matcher(it).matches()
        } ?: ""
    }

    private fun provisionFirebaseAuthForEmail(email: String, password: String, apiKey: String): String {
        if (!apiKey.startsWith("AIza") || email.isBlank() || password.length < 6) return "ERROR:INVALID_ARGS"
        return try {
            val signUpUrl = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${SecurityHelper.urlEncode(apiKey)}"
            val payload = JSONObject().apply {
                put("email", email)
                put("password", password)
                put("returnSecureToken", true)
            }.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(signUpUrl).post(payload).build()
            client.newCall(req).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                when {
                    response.isSuccessful -> "CREATED"
                    bodyStr.contains("EMAIL_EXISTS") -> "EMAIL_EXISTS"
                    bodyStr.contains("OPERATION_NOT_ALLOWED") -> "OPERATION_NOT_ALLOWED"
                    bodyStr.contains("TOO_MANY_ATTEMPTS") -> "RATE_LIMITED"
                    else -> {
                        val errMsg = try {
                            JSONObject(bodyStr).optJSONObject("error")?.optString("message", "") ?: ""
                        } catch (_: Exception) { "" }
                        Log.w("GoogleDriveSyncManager", "Firebase signUp status HTTP ${response.code} ($errMsg)")
                        "ERROR:$errMsg"
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Firebase signUp exception", e)
            "ERROR:NETWORK"
        }
    }

    private fun isEmailRegisteredInFirebaseAuth(email: String, apiKey: String): Boolean {
        if (!apiKey.startsWith("AIza") || email.isBlank()) return false
        return try {
            val url = "https://identitytoolkit.googleapis.com/v1/accounts:createAuthUri?key=${SecurityHelper.urlEncode(apiKey)}"
            val payload = JSONObject().apply {
                put("identifier", email)
                put("continueUri", "https://localhost")
            }.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(url).post(payload).build()
            client.newCall(req).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (response.isSuccessful && bodyStr.isNotBlank()) {
                    JSONObject(bodyStr).optBoolean("registered", false)
                } else {
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun sendAutomaticPasswordResetEmail(emailOrUsername: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val rawInput = emailOrUsername.trim().lowercase()
        if (rawInput.isBlank()) {
            return@withContext Pair("INVALID_EMAIL", "")
        }

        val resolvedEmail = resolveEmailForAccountInput(rawInput)
        val lookupTarget = resolvedEmail.ifBlank { rawInput }
        val exists = checkEmailExistsCloud(lookupTarget)
        if (!exists) {
            return@withContext Pair("EMAIL_NOT_FOUND", "")
        }

        if (resolvedEmail.isBlank() || !android.util.Patterns.EMAIL_ADDRESS.matcher(resolvedEmail).matches()) {
            return@withContext Pair("NO_VALID_EMAIL", "")
        }

        val activeApiKey = getIdentityToolkitApiKey()
        if (!activeApiKey.startsWith("AIza")) {
            return@withContext Pair("EMAIL_SERVICE_ERROR", resolvedEmail)
        }

        // Only call signUp if not yet registered in Firebase Auth so we don't trigger Firebase rate limits unnecessarily.
        val alreadyRegisteredInAuth = isEmailRegisteredInFirebaseAuth(resolvedEmail, activeApiKey)
        if (!alreadyRegisteredInAuth) {
            val provisionStatus = provisionFirebaseAuthForEmail(
                email = resolvedEmail,
                password = SecurityHelper.generateEphemeralPassword(),
                apiKey = activeApiKey
            )
            if (provisionStatus == "OPERATION_NOT_ALLOWED") {
                return@withContext Pair("EMAIL_AUTH_DISABLED", resolvedEmail)
            }
        }

        fun dispatchSendOob(): Pair<Boolean, String> {
            val url = "https://identitytoolkit.googleapis.com/v1/accounts:sendOobCode?key=${SecurityHelper.urlEncode(activeApiKey)}"
            val payload = JSONObject().apply {
                put("requestType", "PASSWORD_RESET")
                put("email", resolvedEmail)
            }.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url(url).post(payload).build()
            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                return Pair(response.isSuccessful, bodyStr)
            }
        }

        try {
            val (ok, bodyStr) = dispatchSendOob()
            if (ok) {
                return@withContext Pair("SENT_EMAIL", resolvedEmail)
            }

            Log.w("GoogleDriveSyncManager", "sendOobCode did not succeed")
            val code = when {
                bodyStr.contains("OPERATION_NOT_ALLOWED") -> "EMAIL_AUTH_DISABLED"
                bodyStr.contains("TOO_MANY_ATTEMPTS") || bodyStr.contains("RESET_PASSWORD_EXCEED_LIMIT") -> "RATE_LIMITED"
                bodyStr.contains("EMAIL_NOT_FOUND") -> "EMAIL_NOT_FOUND"
                else -> "EMAIL_SERVICE_ERROR"
            }
            return@withContext Pair(code, resolvedEmail)
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error sending password reset email", e)
            return@withContext Pair("ERROR", resolvedEmail)
        }
    }

    suspend fun sendFirebasePasswordResetEmail(email: String): String {
        return sendAutomaticPasswordResetEmail(email).first
    }

    private fun hasInAppResetAuthorityCloud(emailOrUser: String): Boolean {
        val clean = emailOrUser.trim().lowercase()
        if (clean.isBlank()) return false
        if (getPassResetMethodLocal(clean) == "in_app_reset") return true
        val key = sanitizedAccountKey(clean)
        if (prefs.getLong("pw_reset_ts_$key", 0L) > 0L) return true
        val idToken = getFirebaseAuthToken()
        val variants = listOfNotNull(
            key.takeIf { it.isNotBlank() },
            if (clean.contains("@")) sanitizedAccountKey(clean.substringBefore("@")) else null
        ).distinct()
        for (v in variants) {
            fetchFirestoreFields("users", "user_$v", idToken)?.let { f ->
                val method = f.optJSONObject("passResetMethod")?.optString("stringValue", "") ?: ""
                if (method == "in_app_reset") return true
            }
            fetchFirestoreFields("cashbooks", "useraccount_$v", idToken)?.let { f ->
                val method = f.optJSONObject("passResetMethod")?.optString("stringValue", "") ?: ""
                if (method == "in_app_reset") return true
            }
        }
        return false
    }

    suspend fun getRecoveryProfileForAccount(emailOrUsername: String): RecoveryProfile? = withContext(Dispatchers.IO) {
        val rawInput = emailOrUsername.trim().lowercase()
        if (rawInput.isBlank()) return@withContext null

        val resolvedEmail = resolveEmailForAccountInput(rawInput)
        val lookupTarget = resolvedEmail.ifBlank { rawInput }
        val directAcc = findUserAccountDirectlyCloud(lookupTarget)
        val cloudAcc = directAcc ?: fetchFirebaseAccountsCloud().firstOrNull { acc ->
            val e = acc.email.trim().lowercase()
            val u = acc.username.trim().lowercase()
            e == lookupTarget || u == rawInput || (e.contains("@") && e.substringBefore("@") == rawInput)
        }
        val localAcc = getGlobalAccounts().firstOrNull { acc ->
            val e = acc.email.trim().lowercase()
            val u = acc.username.trim().lowercase()
            e == lookupTarget || u == rawInput || (e.contains("@") && e.substringBefore("@") == rawInput)
        }
        val acc = cloudAcc ?: localAcc ?: return@withContext null
        val targetEmail = acc.email.trim().lowercase().ifBlank { resolvedEmail }
        val targetUser = acc.username.trim().lowercase()
        val keyTarget = targetEmail.ifBlank { targetUser.ifBlank { rawInput } }

        val (localQ, localAHash, localRecGoogle) = getLocalRecoveryMetadata(keyTarget)
        val (localRecCodeHash, localRecCodeExp) = getLocalOneTimeRecoveryCode(keyTarget)
        var remoteTrustedDeviceId = ""
        var remoteQ = ""
        var remoteAHash = ""
        var remoteRecGoogle = ""
        var remoteRecCodeHash = ""
        var remoteRecCodeExp = 0L

        val idToken = getFirebaseAuthToken()
        val keyVariants = listOfNotNull(
            sanitizedAccountKey(keyTarget).takeIf { it.isNotBlank() },
            sanitizedAccountKey(rawInput).takeIf { it.isNotBlank() }
        ).distinct()
        for (v in keyVariants) {
            val fields = fetchFirestoreFields("users", "user_$v", idToken)
                ?: fetchFirestoreFields("cashbooks", "useraccount_$v", idToken)
            if (fields != null) {
                if (remoteTrustedDeviceId.isBlank()) {
                    remoteTrustedDeviceId = fields.optJSONObject("trustedDeviceId")?.optString("stringValue", "")?.trim() ?: ""
                }
                if (remoteQ.isBlank()) {
                    remoteQ = fields.optJSONObject("securityQuestion")?.optString("stringValue", "")?.trim() ?: ""
                }
                if (remoteAHash.isBlank()) {
                    remoteAHash = fields.optJSONObject("securityAnswerHash")?.optString("stringValue", "")?.trim() ?: ""
                }
                if (remoteRecGoogle.isBlank()) {
                    remoteRecGoogle = fields.optJSONObject("recoveryGoogleEmail")?.optString("stringValue", "")?.trim()?.lowercase() ?: ""
                }
                if (remoteRecCodeHash.isBlank()) {
                    val h = fields.optJSONObject("recoveryCodeHash")?.optString("stringValue", "")?.trim() ?: ""
                    val exp = fields.optJSONObject("recoveryCodeExpiry")?.optString("integerValue", "0")?.toLongOrNull() ?: 0L
                    if (h.isNotBlank() && exp > System.currentTimeMillis()) {
                        remoteRecCodeHash = h
                        remoteRecCodeExp = exp
                    }
                }
            }
        }

        val appLockPrefs = context.getSharedPreferences("app_lock_prefs", Context.MODE_PRIVATE)
        val hasAppLockPin = appLockPrefs.getBoolean("is_lock_enabled", false)
        val trustedByDeviceId = remoteTrustedDeviceId.isNotBlank() && remoteTrustedDeviceId == getDeviceId()
        val trustedByLocalPref = isEmailTrustedLocally(targetEmail, targetUser, rawInput)

        val resolvedQ = remoteQ.ifBlank { localQ }
        val resolvedAHash = remoteAHash.ifBlank { localAHash }
        val resolvedRecGoogle = remoteRecGoogle.ifBlank { localRecGoogle }
        val resolvedRecCodeHash = if (remoteRecCodeHash.isNotBlank()) remoteRecCodeHash else localRecCodeHash
        val resolvedRecCodeExp = if (remoteRecCodeHash.isNotBlank()) remoteRecCodeExp else localRecCodeExp
        if (resolvedQ.isNotBlank() || resolvedAHash.isNotBlank() || resolvedRecGoogle.isNotBlank()) {
            saveLocalRecoveryMetadata(
                identifier = keyTarget,
                question = resolvedQ.takeIf { it.isNotBlank() },
                answerHash = resolvedAHash.takeIf { it.isNotBlank() },
                recoveryGoogleEmail = resolvedRecGoogle.takeIf { it.isNotBlank() }
            )
        }

        RecoveryProfile(
            resolvedEmail = targetEmail,
            accountName = acc.name.ifBlank { targetUser },
            username = targetUser,
            isTrustedDevice = trustedByDeviceId || trustedByLocalPref,
            securityQuestion = resolvedQ,
            securityAnswerHash = resolvedAHash,
            recoveryGoogleEmail = resolvedRecGoogle,
            driveEmail = getDriveAccountEmail().trim().lowercase(),
            hasAppLockPin = hasAppLockPin,
            recoveryCodeHash = resolvedRecCodeHash,
            recoveryCodeExpiry = resolvedRecCodeExp
        )
    }

    suspend fun verifyGoogleAccountMatchForRecovery(
        targetEmailOrUser: String,
        googleAccessToken: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (googleAccessToken.isBlank()) {
            return@withContext Pair(false, "Google sign-in token was empty.")
        }
        return@withContext try {
            val req = Request.Builder()
                .url("https://www.googleapis.com/oauth2/v3/userinfo")
                .addHeader("Authorization", "Bearer $googleAccessToken")
                .get()
                .build()
            var verifiedGoogleEmail = ""
            client.newCall(req).execute().use { res ->
                if (res.isSuccessful) {
                    val body = res.body?.string() ?: ""
                    if (body.isNotBlank()) {
                        verifiedGoogleEmail = JSONObject(body).optString("email", "").trim().lowercase()
                    }
                }
            }
            if (verifiedGoogleEmail.isBlank()) {
                return@withContext Pair(false, "Could not read Google account email. Please try again.")
            }
            val profile = getRecoveryProfileForAccount(targetEmailOrUser)
                ?: return@withContext Pair(false, "Account '$targetEmailOrUser' not found.")
            val allowedEmails = listOf(
                profile.resolvedEmail.trim().lowercase(),
                profile.recoveryGoogleEmail.trim().lowercase(),
                profile.driveEmail.trim().lowercase()
            ).filter { it.contains("@") }
            if (verifiedGoogleEmail in allowedEmails) {
                Pair(true, verifiedGoogleEmail)
            } else {
                Pair(
                    false,
                    "Signed in with '$verifiedGoogleEmail', which does not match '${profile.resolvedEmail}'. Choose the matching Google account or use Fingerprint / Security Question below."
                )
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Google recovery verification error", e)
            Pair(false, "Unable to verify Google account (${e.localizedMessage ?: "Network error"}).")
        }
    }

    fun verifySecurityAnswerForRecovery(answer: String, storedHash: String): Boolean {
        return SecurityHelper.verifySecurityAnswer(answer, storedHash)
    }

    suspend fun issueTrustedDeviceAutoCode(emailOrUser: String): String? = withContext(Dispatchers.IO) {
        val profile = getRecoveryProfileForAccount(emailOrUser) ?: return@withContext null
        if (!profile.isTrustedDevice) return@withContext null
        val key = sanitizedAccountKey(profile.resolvedEmail.ifBlank { profile.username.ifBlank { emailOrUser } })
        if (key.isBlank()) return@withContext null
        val randomCode = (100000 + java.security.SecureRandom().nextInt(900000)).toString()
        val expiryMs = System.currentTimeMillis() + 10 * 60 * 1000L
        prefs.edit().putLong("dev_auto_exp_$key", expiryMs).commit()
        putSecretPref("dev_auto_hash_$key", SecurityHelper.hashSecret(randomCode), commit = true)
        randomCode
    }

    fun verifyTrustedDeviceAutoCode(emailOrUser: String, codeInput: String): Boolean {
        val cleanCode = codeInput.trim()
        if (cleanCode.length != 6 || !cleanCode.all { it.isDigit() }) return false
        val cleanInput = emailOrUser.trim().lowercase()
        val candidates = listOfNotNull(
            sanitizedAccountKey(cleanInput).takeIf { it.isNotBlank() },
            if (cleanInput.contains("@")) sanitizedAccountKey(cleanInput.substringBefore("@")) else null
        ).distinct()
        val now = System.currentTimeMillis()
        for (key in candidates) {
            val exp = prefs.getLong("dev_auto_exp_$key", 0L)
            val hash = getSecretPref("dev_auto_hash_$key").trim()
            if (hash.isNotBlank() && exp > now && SecurityHelper.verifySecret(cleanCode, hash)) {
                return true
            }
        }
        return false
    }

    suspend fun generateOneTimeRecoveryCodeCloud(targetEmailOrUser: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanInput = targetEmailOrUser.trim().lowercase()
        if (cleanInput.isBlank()) return@withContext Pair(false, "Invalid account")
        val activeEmail = getEmail().trim().lowercase()
        val isAuthorized = isSuperAdminLoggedIn() ||
            (isUserLoggedIn() && (activeEmail == cleanInput || (activeEmail.contains("@") && activeEmail.substringBefore("@") == cleanInput)))
        if (!isAuthorized) return@withContext Pair(false, "Sign in as Super Admin or account owner first.")

        val resolvedEmail = resolveEmailForAccountInput(cleanInput).ifBlank { cleanInput }
        val acc = findUserAccountDirectlyCloud(resolvedEmail)
            ?: getGlobalAccounts().firstOrNull {
                it.email.equals(resolvedEmail, true) || it.username.equals(cleanInput, true) ||
                    (it.email.contains("@") && it.email.substringBefore("@").equals(cleanInput, true))
            }
            ?: return@withContext Pair(false, "Account not found")

        val code = (100000 + java.security.SecureRandom().nextInt(900000)).toString()
        val expiryMs = System.currentTimeMillis() + 30 * 60 * 1000L
        val targetKey = acc.email.trim().lowercase().ifBlank { acc.username.trim().lowercase() }
        saveLocalOneTimeRecoveryCode(targetKey, SecurityHelper.hashSecret(code), expiryMs)
        syncUserToMasterCloud(acc)
        Pair(true, code)
    }

    fun verifyOneTimeRecoveryCode(codeInput: String, profile: RecoveryProfile): Boolean {
        val clean = codeInput.trim()
        if (clean.length != 6 || !clean.all { it.isDigit() }) return false
        if (profile.recoveryCodeHash.isBlank() || profile.recoveryCodeExpiry <= System.currentTimeMillis()) return false
        return SecurityHelper.verifySecret(clean, profile.recoveryCodeHash)
    }

    suspend fun completeVerifiedPasswordResetCloud(
        emailOrUser: String,
        newPass: String,
        verifiedBy: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanInput = emailOrUser.trim().lowercase()
        val trimmedNewPass = newPass.trim()
        if (cleanInput.isBlank() || trimmedNewPass.length < 6) {
            return@withContext Pair(false, "Password must be at least 6 characters.")
        }
        if (cleanInput == "admin" || cleanInput == "superadmin" || cleanInput == "admin@cashbook.com") {
            return@withContext Pair(false, "Use Super Admin Access to reset the Master Password.")
        }

        val resolvedEmail = resolveEmailForAccountInput(cleanInput).ifBlank { cleanInput }
        val directAcc = findUserAccountDirectlyCloud(resolvedEmail)
        val existingAcc = directAcc
            ?: fetchFirebaseAccountsCloud().firstOrNull {
                it.email.equals(resolvedEmail, true) || it.username.equals(cleanInput, true) ||
                    (it.email.contains("@") && it.email.substringBefore("@").equals(cleanInput, true))
            }
            ?: getGlobalAccounts().firstOrNull {
                it.email.equals(resolvedEmail, true) || it.username.equals(cleanInput, true) ||
                    (it.email.contains("@") && it.email.substringBefore("@").equals(cleanInput, true))
            }
            ?: return@withContext Pair(false, "Account '$emailOrUser' not found.")

        val hashedPass = SecurityHelper.hashSecret(trimmedNewPass)
        val updatedAcc = existingAcc.copy(pass = hashedPass)
        val targetKey = updatedAcc.email.trim().lowercase().ifBlank { updatedAcc.username.trim().lowercase() }

        // Clear one-time codes immediately upon successful password reset
        saveLocalOneTimeRecoveryCode(targetKey, "", 0L)
        val keySan = sanitizedAccountKey(targetKey)
        if (keySan.isNotBlank()) {
            prefs.edit().remove("dev_auto_exp_$keySan").commit()
            putSecretPref("dev_auto_hash_$keySan", "", commit = true)
        }

        setPassResetMethodLocal(targetKey, "in_app_reset")
        registerUser(updatedAcc.name, updatedAcc.email, updatedAcc.username, hashedPass)
        val cloudSaved = syncUserToMasterCloud(updatedAcc)
        val msg = if (cloudSaved) {
            "Password reset via $verifiedBy and synced to Cloud!"
        } else {
            "Password reset via $verifiedBy! Cloud will sync automatically when connected."
        }
        Pair(true, msg)
    }

    fun getCurrentUserRecoveryOptions(): Triple<String, Boolean, String> {
        val email = getEmail().trim().lowercase()
        val user = (prefs.getString("username", "") ?: "").trim().lowercase()
        val key = email.ifBlank { user }
        if (key.isBlank() || key.endsWith(".local")) return Triple("", false, "")
        val (q, aHash, recGoogle) = getLocalRecoveryMetadata(key)
        return Triple(q, aHash.isNotBlank(), recGoogle)
    }

    suspend fun saveUserRecoveryOptionsCloud(
        securityQuestion: String,
        securityAnswer: String,
        recoveryGoogleEmail: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!isUserLoggedIn()) return@withContext Pair(false, "Please sign in first.")
        val email = getEmail().trim().lowercase()
        val username = (prefs.getString("username", "") ?: "").trim().lowercase()
        val key = email.ifBlank { username }
        if (key.isBlank() || key.endsWith(".local")) {
            return@withContext Pair(false, "Cloud account required for backup recovery options.")
        }
        val cleanQ = securityQuestion.trim()
        val cleanA = securityAnswer.trim()
        val cleanGoogle = recoveryGoogleEmail.trim().lowercase()
        if (cleanGoogle.isNotBlank() && !android.util.Patterns.EMAIL_ADDRESS.matcher(cleanGoogle).matches()) {
            return@withContext Pair(false, "Please enter a valid Backup Google email address.")
        }
        val existingMeta = getLocalRecoveryMetadata(key)
        val effectiveHash = when {
            cleanA.isNotBlank() -> SecurityHelper.hashSecurityAnswer(cleanA)
            else -> existingMeta.second
        }
        if (cleanQ.isNotBlank() && effectiveHash.isBlank()) {
            return@withContext Pair(false, "Please enter a Security Answer for your question.")
        }
        saveLocalRecoveryMetadata(
            identifier = key,
            question = cleanQ.ifBlank { existingMeta.first },
            answerHash = effectiveHash,
            recoveryGoogleEmail = cleanGoogle
        )
        val currentAcc = RegisteredAccount(
            name = getName(),
            email = email,
            username = username,
            pass = getSecretPref("user_password")
        )
        val synced = syncUserToMasterCloud(currentAcc)
        Pair(
            true,
            if (synced) "Backup recovery options saved & synced to Cloud!" else "Backup recovery options saved on this device!"
        )
    }

    fun registerUserOffline(name: String, email: String, username: String, pass: String): Pair<Boolean, String> {
        val cleanEmail = email.trim().lowercase()
        val cleanPass = pass.trim()
        val cleanName = name.trim()
        val cleanUser = username.trim().lowercase().ifBlank {
            if (cleanEmail.contains("@")) cleanEmail.substringBefore("@")
            else cleanName.replace(" ", "").lowercase().ifBlank { "user" }
        }

        val isValidEmail = cleanEmail.isNotBlank() &&
            !cleanEmail.endsWith(".local") &&
            android.util.Patterns.EMAIL_ADDRESS.matcher(cleanEmail).matches()
        if (!isValidEmail) {
            return Pair(false, "Please enter a valid email address (e.g., rbmengal@live.com).")
        }
        if (cleanPass.length < 6) {
            return Pair(false, "Password must be at least 6 characters long.")
        }

        val existingLocal = getGlobalAccounts().find {
            it.email.equals(cleanEmail, ignoreCase = true) ||
                (cleanUser.isNotBlank() && it.username.equals(cleanUser, ignoreCase = true))
        }
        if (existingLocal != null) {
            val storedPass = existingLocal.pass.trim()
            if (storedPass.isNotBlank() && !SecurityHelper.verifySecret(cleanPass, storedPass)) {
                return Pair(false, "An account with email '$cleanEmail' already exists on this device. Switch to Sign In.")
            }
            val hashedPass = SecurityHelper.hashSecret(cleanPass)
            registerUser(existingLocal.name.ifBlank { cleanName }, existingLocal.email, existingLocal.username, hashedPass)
            if (getPendingCloudAccountEmail() == cleanEmail || getFirebaseAuthToken().isNullOrBlank()) {
                markPendingCloudAccountSync(cleanEmail, existingLocal.name.ifBlank { cleanName }, existingLocal.username, cleanPass, "PENDING_CREATE")
            }
            return Pair(true, "EXISTING_LOCAL_ACCOUNT_SIGNED_IN")
        }

        val hashedPass = SecurityHelper.hashSecret(cleanPass)
        registerUser(cleanName.ifBlank { cleanUser }, cleanEmail, cleanUser, hashedPass)
        markPendingCloudAccountSync(cleanEmail, cleanName.ifBlank { cleanUser }, cleanUser, cleanPass, "PENDING_CREATE")
        return Pair(true, "OFFLINE_SAVED_PENDING_CLOUD")
    }

    suspend fun registerUserCloud(name: String, email: String, username: String, pass: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim().lowercase()
        val cleanUser = username.trim().lowercase()
        val cleanPass = pass.trim()

        // 1. Strict Email Format Validation
        val isValidEmail = cleanEmail.isNotBlank() &&
            !cleanEmail.endsWith(".local") &&
            android.util.Patterns.EMAIL_ADDRESS.matcher(cleanEmail).matches()
        if (!isValidEmail) {
            return@withContext Pair(false, "Please enter a valid email address (e.g., rbmengal@live.com).")
        }

        // 2. Strict Password Length Validation
        if (cleanPass.length < 6) {
            return@withContext Pair(false, "Password must be at least 6 characters long.")
        }

        // 3. Check direct Firestore user/cashbook doc OR full cloud accounts list
        val directExisting = findUserAccountDirectlyCloud(cleanEmail)
        val cloudAccounts = if (directExisting != null) listOf(directExisting) else fetchFirebaseAccountsCloud()
        val existingAcc = directExisting
            ?: cloudAccounts.find { it.email.lowercase() == cleanEmail || (cleanUser.isNotBlank() && it.username.lowercase() == cleanUser) }
            ?: getGlobalAccounts().find {
                (it.email.lowercase() == cleanEmail || (cleanUser.isNotBlank() && it.username.lowercase() == cleanUser)) &&
                    !hasPendingCloudAccountSync(cleanEmail)
            }

        if (existingAcc != null) {
            val storedPass = existingAcc.pass.trim()
            if (storedPass.isNotBlank() && !SecurityHelper.verifySecret(cleanPass, storedPass)) {
                return@withContext Pair(false, "An account with email '$cleanEmail' already exists. Please switch to Sign In with your password (or use Forgot Password).")
            }
            Log.i("GoogleDriveSyncManager", "Existing account verified for $cleanEmail. Restoring account session.")
            val hashedPass = SecurityHelper.hashSecret(cleanPass)
            registerUser(existingAcc.name.ifBlank { name.trim() }, existingAcc.email, existingAcc.username, hashedPass)
            val syncedMaster = syncUserToMasterCloud(existingAcc.copy(pass = hashedPass))
            if (syncedMaster) {
                clearPendingCloudAccountSync()
            }
            return@withContext Pair(true, "EXISTING_ACCOUNT_RESTORED")
        }

        val hashedPass = SecurityHelper.hashSecret(cleanPass)
        val acc = RegisteredAccount(name.trim(), cleanEmail, cleanUser, hashedPass)
        val activeApiKey = getIdentityToolkitApiKey()
        var firebaseAuthSynced = false

        // 4. Register in Firebase Auth so automatic password reset emails work for every user
        if (activeApiKey.startsWith("AIza")) {
            try {
                val url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${SecurityHelper.urlEncode(activeApiKey)}"
                val payload = JSONObject().apply {
                    put("email", cleanEmail)
                    put("password", cleanPass)
                    put("returnSecureToken", true)
                }.toString().toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url(url).post(payload).build()
                var authEmailAlreadyExists = false
                client.newCall(req).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    if (response.isSuccessful) {
                        val json = JSONObject(bodyStr)
                        val idToken = json.optString("idToken", "")
                        if (idToken.isNotBlank()) {
                            putSecretPref("firebase_auth_token", idToken)
                        }
                        firebaseAuthSynced = true
                    } else if (bodyStr.contains("EMAIL_EXISTS")) {
                        authEmailAlreadyExists = true
                    }
                }
                if (authEmailAlreadyExists) {
                    val signInUrl = "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=${SecurityHelper.urlEncode(activeApiKey)}"
                    val signInPayload = JSONObject().apply {
                        put("email", cleanEmail)
                        put("password", cleanPass)
                        put("returnSecureToken", true)
                    }.toString().toRequestBody("application/json".toMediaType())
                    var verifiedExisting = false
                    var networkFailedOnVerify = false
                    try {
                        client.newCall(Request.Builder().url(signInUrl).post(signInPayload).build()).execute().use { res ->
                            val b = res.body?.string() ?: ""
                            if (res.isSuccessful && b.isNotBlank()) {
                                val json = JSONObject(b)
                                val idToken = json.optString("idToken", "")
                                if (idToken.isNotBlank()) {
                                    putSecretPref("firebase_auth_token", idToken)
                                }
                                verifiedExisting = true
                            }
                        }
                    } catch (_: Exception) {
                        networkFailedOnVerify = true
                    }
                    if (networkFailedOnVerify) {
                        registerUser(name.trim(), cleanEmail, cleanUser, hashedPass)
                        markPendingCloudAccountSync(cleanEmail, name.trim(), cleanUser, cleanPass, "PENDING_CREATE")
                        return@withContext Pair(true, "OFFLINE_SAVED_PENDING_CLOUD")
                    }
                    if (!verifiedExisting) {
                        return@withContext Pair(false, "An account with email '$cleanEmail' already exists. Please switch to Sign In with your password (or use Forgot Password).")
                    }
                    registerUser(name.trim(), cleanEmail, cleanUser, hashedPass)
                    syncUserToMasterCloud(acc)
                    clearPendingCloudAccountSync()
                    return@withContext Pair(true, "EXISTING_ACCOUNT_RESTORED")
                }
            } catch (e: Exception) {
                Log.e("GoogleDriveSyncManager", "Firebase Auth sign up notice", e)
            }
        }

        // 5. Register locally & push to Online Cloud Master Directory + cashbooks mirror
        registerUser(name.trim(), cleanEmail, cleanUser, hashedPass)
        val firestoreMasterSynced = syncUserToMasterCloud(acc)

        if (!firebaseAuthSynced && !firestoreMasterSynced) {
            markPendingCloudAccountSync(cleanEmail, name.trim(), cleanUser, cleanPass, "PENDING_CREATE")
            return@withContext Pair(true, "OFFLINE_SAVED_PENDING_CLOUD")
        }

        clearPendingCloudAccountSync()
        Pair(true, "Account registered & synced to Cloud Database! You can Sign In from any device.")
    }

    suspend fun syncPendingCloudAccountIfNeeded(dao: LedgerDao): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val currentEmail = getEmail().trim().lowercase()
        if (!hasPendingCloudAccountSync(currentEmail)) {
            return@withContext Pair(true, "")
        }
        val status = getPendingCloudAccountStatus()
        if (status == "CONFLICT_NEEDS_LOGIN") {
            return@withContext Pair(false, "CONFLICT_NEEDS_LOGIN")
        }
        val pendingEmail = getPendingCloudAccountEmail()
        val pendingName = (prefs.getString("pending_cloud_account_name", "") ?: "").ifBlank { getName() }
        val pendingUser = (prefs.getString("pending_cloud_account_username", "") ?: "").ifBlank {
            pendingEmail.substringBefore("@")
        }
        val pendingPass = getSecretPref("pending_cloud_account_pass").trim()
        if (pendingPass.length < 6) {
            markPendingCloudAccountSync(pendingEmail, pendingName, pendingUser, "", "CONFLICT_NEEDS_LOGIN")
            return@withContext Pair(false, "CONFLICT_NEEDS_LOGIN")
        }

        val (ok, msg) = registerUserCloud(pendingName, pendingEmail, pendingUser, pendingPass)
        if (ok) {
            if (msg == "OFFLINE_SAVED_PENDING_CLOUD") {
                return@withContext Pair(false, "OFFLINE")
            }
            clearPendingCloudAccountSync()
            // Preserve locally created offline businesses & push them up first
            val localModTs = prefs.getLong("local_db_last_modified_ts", 0L)
            if (localModTs <= 0L) {
                markLocalDbModified()
            }
            return@withContext Pair(true, "CLOUD_ACCOUNT_CREATED")
        }

        if (msg.contains("already exists", ignoreCase = true)) {
            markPendingCloudAccountSync(pendingEmail, pendingName, pendingUser, "", "CONFLICT_NEEDS_LOGIN")
            return@withContext Pair(false, "CONFLICT_NEEDS_LOGIN")
        }
        Pair(false, msg)
    }

    suspend fun migrateLocalBusinessesToEmail(targetEmail: String, dao: LedgerDao) = withContext(Dispatchers.IO) {
        val cleanTarget = targetEmail.trim().lowercase()
        if (cleanTarget.isBlank() || cleanTarget.endsWith(".local")) return@withContext
        val allBusinesses = dao.getAllBusinessesList()
        var migrated = false
        allBusinesses.forEach { biz ->
            val owner = biz.userEmail.trim().lowercase()
            val isLegacyOffline = (owner == "offline@cashbook.local" || owner == "offline_user@cashbook.local" || owner.isBlank()) &&
                !biz.name.equals("Offline Business", ignoreCase = true) &&
                !biz.name.equals("Offline User's Business", ignoreCase = true)
            if (isLegacyOffline) {
                dao.updateBusiness(biz.copy(userEmail = cleanTarget, isSynced = false))
                migrated = true
            }
        }
        if (migrated) {
            markLocalDbModified()
        }
    }

    suspend fun linkPendingAccountWithCloudLogin(
        emailOrUser: String,
        pass: String,
        dao: LedgerDao
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanInput = emailOrUser.trim()
        val cleanPass = pass.trim()
        if (cleanInput.isBlank() || cleanPass.isBlank()) {
            return@withContext Pair(false, "Please enter your email and password.")
        }
        val oldPendingEmail = getPendingCloudAccountEmail()
        val loggedIn = loginUserCloud(cleanInput, cleanPass)
        if (!loggedIn) {
            val exists = checkEmailExistsCloud(cleanInput)
            val errMsg = if (exists) {
                "Incorrect password for '$cleanInput'. Use Forgot Password if needed."
            } else {
                "Account '$cleanInput' not found on Cloud."
            }
            return@withContext Pair(false, errMsg)
        }

        val verifiedEmail = getEmail().trim().lowercase()
        val allBusinesses = dao.getAllBusinessesList()
        var migrated = false
        allBusinesses.forEach { biz ->
            val owner = biz.userEmail.trim().lowercase()
            val shouldClaim = (oldPendingEmail.isNotBlank() && owner == oldPendingEmail) ||
                ((owner == "offline@cashbook.local" || owner == "offline_user@cashbook.local" || owner.isBlank()) &&
                    !biz.name.equals("Offline Business", ignoreCase = true) &&
                    !biz.name.equals("Offline User's Business", ignoreCase = true))
            if (shouldClaim && verifiedEmail.isNotBlank()) {
                dao.updateBusiness(biz.copy(userEmail = verifiedEmail, isSynced = false))
                migrated = true
            }
        }
        if (migrated) {
            markLocalDbModified()
        }
        clearPendingCloudAccountSync()
        val syncResult = syncWithFirebaseCloud(dao)
        Pair(true, syncResult)
    }

    suspend fun loginUserCloud(userOrEmail: String, pass: String): Boolean = withContext(Dispatchers.IO) {
        val cleanInput = userOrEmail.trim().lowercase()
        val cleanPass = pass.trim()

        if (cleanInput.isBlank()) return@withContext false

        // 1. Direct Firestore lookup (/users/user_<email> + /cashbooks/useraccount_ + /cashbooks/cashbook_<email>)
        val directMatched = findUserAccountDirectlyCloud(cleanInput)
        val matched = directMatched ?: run {
            val cloudAccounts = fetchFirebaseAccountsCloud()
            cloudAccounts.find { acc ->
                val accEmail = acc.email.trim().lowercase()
                val accUser = acc.username.trim().lowercase()
                accEmail == cleanInput ||
                accUser == cleanInput ||
                (accEmail.contains("@") && accEmail.substringBefore("@") == cleanInput)
            }
        }

        val isAdminMatch = matched != null && (
            matched.email.equals("admin@cashbook.com", ignoreCase = true) ||
                matched.username.equals("admin", ignoreCase = true) ||
                matched.username.equals("superadmin", ignoreCase = true)
            )

        // 2. Check Firebase Auth signInWithPassword FIRST for non-admin accounts so email-link resets take effect immediately
        val activeApiKey = getIdentityToolkitApiKey()
        val resolvedEmailForAuth = matched?.email?.trim()?.lowercase()?.takeIf { it.contains("@") }
            ?: if (cleanInput.contains("@")) cleanInput else "$cleanInput@cashbook.com"
        var firebaseAuthRejectedPassword = false

        if (!isAdminMatch && cleanPass.isNotBlank() && activeApiKey.startsWith("AIza") && resolvedEmailForAuth.contains("@")) {
            try {
                val url = "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=${SecurityHelper.urlEncode(activeApiKey)}"
                val payload = JSONObject().apply {
                    put("email", resolvedEmailForAuth)
                    put("password", cleanPass)
                    put("returnSecureToken", true)
                }.toString().toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url(url).post(payload).build()
                client.newCall(req).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    if (response.isSuccessful && bodyStr.isNotBlank()) {
                        val json = JSONObject(bodyStr)
                        val idToken = json.optString("idToken", "")
                        val resEmail = json.optString("email", resolvedEmailForAuth)
                        if (idToken.isNotBlank()) {
                            putSecretPref("firebase_auth_token", idToken, commit = true)
                            val username = matched?.username?.ifBlank { null }
                                ?: if (resEmail.contains("@")) resEmail.substringBefore("@") else resEmail
                            val name = matched?.name?.ifBlank { null }
                                ?: username.replaceFirstChar { it.uppercase() }
                            val hashedPass = SecurityHelper.hashSecret(cleanPass)
                            setPassResetMethodLocal(resEmail, "")
                            registerUser(name, resEmail, username, hashedPass)
                            syncUserToMasterCloud(RegisteredAccount(name, resEmail, username, hashedPass))
                            return@withContext true
                        }
                    } else if (bodyStr.contains("INVALID_PASSWORD") || bodyStr.contains("INVALID_LOGIN_CREDENTIALS")) {
                        firebaseAuthRejectedPassword = true
                        Log.w("GoogleDriveSyncManager", "Firebase Auth rejected credentials")
                    }
                }
            } catch (e: Exception) {
                Log.e("GoogleDriveSyncManager", "Firebase Auth signInWithPassword error", e)
            }
        }

        if (matched != null) {
            val passMatches = if (isAdminMatch) {
                verifySuperAdminMasterPassword(cleanPass) ||
                    (matched.pass.isNotBlank() && SecurityHelper.verifySecret(cleanPass, matched.pass))
            } else {
                matched.pass.isNotBlank() && SecurityHelper.verifySecret(cleanPass, matched.pass)
            }
            if (passMatches) {
                if (firebaseAuthRejectedPassword && !isAdminMatch && cleanPass.length >= 6 && matched.email.contains("@")) {
                    val hasInAppReset = hasInAppResetAuthorityCloud(matched.email.ifBlank { cleanInput })
                    if (!hasInAppReset) {
                        val migrateStatus = provisionFirebaseAuthForEmail(matched.email.trim().lowercase(), cleanPass, activeApiKey)
                        if (migrateStatus == "EMAIL_EXISTS") {
                            return@withContext false
                        }
                    }
                } else if (firebaseAuthRejectedPassword) {
                    return@withContext false
                }
                val upgradedPass = if (cleanPass.isNotBlank()) SecurityHelper.hashSecret(cleanPass) else matched.pass
                registerUser(matched.name, matched.email, matched.username, upgradedPass)
                if (!SecurityHelper.isHashedSecret(matched.pass) && upgradedPass.isNotBlank()) {
                    syncUserToMasterCloud(matched.copy(pass = upgradedPass))
                }
                if (!firebaseAuthRejectedPassword && !isAdminMatch && cleanPass.length >= 6 && matched.email.contains("@")) {
                    provisionFirebaseAuthForEmail(matched.email.trim().lowercase(), cleanPass, activeApiKey)
                }
                return@withContext true
            }
            return@withContext false // Cloud account found, password did not match Firestore or Firebase Auth
        }

        if (firebaseAuthRejectedPassword) {
            return@withContext false
        }

        // 3. Fallback to local accounts (offline / local-only)
        return@withContext loginUser(userOrEmail, pass)
    }

    suspend fun resetPasswordCloud(userOrEmail: String, newPass: String): Boolean = withContext(Dispatchers.IO) {
        val cleanInput = userOrEmail.trim().lowercase()
        val trimmedNewPass = newPass.trim()
        if (cleanInput.isBlank() || trimmedNewPass.length < 6) return@withContext false
        if (cleanInput == "admin" || cleanInput == "superadmin" || cleanInput == "admin@cashbook.com") {
            return@withContext false
        }

        // Security guard: Only the signed-in account owner or an authenticated Super Admin can overwrite cloud password hashes.
        val activeEmail = getEmail().trim().lowercase()
        val isAuthorizedCaller = isSuperAdminLoggedIn() ||
            (isUserLoggedIn() && (activeEmail == cleanInput || (activeEmail.contains("@") && activeEmail.substringBefore("@") == cleanInput)))
        if (!isAuthorizedCaller) {
            return@withContext false
        }

        val directAcc = findUserAccountDirectlyCloud(cleanInput)
        val cloudAccounts = if (directAcc != null) listOf(directAcc) else fetchFirebaseAccountsCloud()
        val existingAcc = directAcc
            ?: cloudAccounts.find {
                it.email.lowercase() == cleanInput ||
                    it.username.lowercase() == cleanInput ||
                    (it.email.contains("@") && it.email.substringBefore("@").lowercase() == cleanInput)
            }
            ?: getGlobalAccounts().find {
                it.email.lowercase() == cleanInput ||
                    it.username.lowercase() == cleanInput ||
                    (it.email.contains("@") && it.email.substringBefore("@").lowercase() == cleanInput)
            }
            ?: return@withContext false

        val hashedPass = SecurityHelper.hashSecret(trimmedNewPass)
        val resolvedAcc = existingAcc.copy(pass = hashedPass)
        val targetEmail = resolvedAcc.email.trim().lowercase()
        val resetKey = "pw_reset_ts_" + (targetEmail.ifBlank { cleanInput }).replace(Regex("[^a-zA-Z0-9_]"), "_")
        prefs.edit().putLong(resetKey, System.currentTimeMillis()).commit()

        // 1. Save locally in active encrypted registry
        registerUser(resolvedAcc.name, resolvedAcc.email, resolvedAcc.username, hashedPass)

        // 2. Push hashed password to /users/user_<key> AND /cashbooks/useraccount_<key>
        syncUserToMasterCloud(resolvedAcc)

        true
    }

    // --- Global Accounts Registry & Management ---

    fun getGlobalAccounts(): List<RegisteredAccount> {
        val list = mutableListOf<RegisteredAccount>()
        val jsonStr = getSecretPref("registered_accounts_json").ifBlank { "[]" }
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val e = obj.optString("email", "")
                val u = obj.optString("username", "")
                if (!e.endsWith("@cashbook.local") && !u.endsWith("@cashbook.local")) {
                    list.add(
                        RegisteredAccount(
                            name = obj.optString("name", ""),
                            email = e,
                            username = u,
                            pass = obj.optString("pass", "")
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error parsing registered_accounts_json", e)
        }

        // Include current active user from prefs if not already in list
        val savedUser = (prefs.getString("username", "") ?: "").trim()
        val savedEmail = (prefs.getString("user_email", "") ?: "").trim()
        val savedName = (prefs.getString("user_name", "") ?: "").trim()
        val savedPass = getSecretPref("user_password")
        if ((savedEmail.isNotBlank() || savedUser.isNotBlank()) && !savedEmail.endsWith("@cashbook.local") && !savedUser.endsWith("@cashbook.local")) {
            if (list.none { it.email.equals(savedEmail, ignoreCase = true) || it.username.equals(savedUser, ignoreCase = true) }) {
                list.add(RegisteredAccount(savedName, savedEmail, savedUser, savedPass))
            }
        }

        return list
    }

    private fun readStoredAdminHash(): String {
        val storedHash = getSecretPref("super_admin_master_hash")
        if (storedHash.isNotBlank()) return storedHash

        // Transparent migration from pre-existing custom master password (never a hardcoded default)
        val legacyCustom = getSecretPref("super_admin_master_password")
        if (legacyCustom.isNotBlank()) {
            val hashed = SecurityHelper.hashSecret(legacyCustom)
            putSecretPref("super_admin_master_hash", hashed, commit = true)
            prefs.edit().remove("super_admin_master_password").apply()
            return hashed
        }

        val jsonStr = getSecretPref("registered_accounts_json").ifBlank { "[]" }
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val e = obj.optString("email", "")
                val u = obj.optString("username", "")
                val p = obj.optString("pass", "").trim()
                if ((e.equals("admin@cashbook.com", ignoreCase = true) || u.equals("admin", ignoreCase = true)) && p.isNotBlank() && p != "superadmin123") {
                    val hashed = SecurityHelper.hashSecret(p)
                    putSecretPref("super_admin_master_hash", hashed, commit = true)
                    return hashed
                }
            }
        } catch (_: Exception) { }
        return ""
    }

    fun hasSuperAdminMasterPassword(): Boolean = readStoredAdminHash().isNotBlank()

    fun getAdminLockoutRemainingSeconds(): Long {
        val untilMs = prefs.getLong("admin_lockout_until_ms", 0L)
        val remaining = untilMs - System.currentTimeMillis()
        return if (remaining > 0L) (remaining + 999L) / 1000L else 0L
    }

    fun claimSuperAdminMasterPassword(initialPass: String): Pair<Boolean, String> {
        if (hasSuperAdminMasterPassword()) {
            return Pair(false, "Master Password is already configured. Please enter it to sign in.")
        }
        val trimmed = initialPass.trim()
        if (trimmed.length < 6) {
            return Pair(false, "Master Password must be at least 6 characters long.")
        }
        val hashed = SecurityHelper.hashSecret(trimmed)
        putSecretPref("super_admin_master_hash", hashed, commit = true)
        prefs.edit()
            .remove("super_admin_master_password")
            .putInt("admin_failed_attempts", 0)
            .putLong("admin_lockout_until_ms", 0L)
            .commit()
        registerUser("Super Admin", "admin@cashbook.com", "admin", hashed)
        return Pair(true, "Master Password configured and Super Admin unlocked!")
    }

    fun setSuperAdminMasterPassword(newPass: String): Boolean {
        val trimmed = newPass.trim()
        if (trimmed.length < 6) return false
        val hashed = SecurityHelper.hashSecret(trimmed)
        putSecretPref("super_admin_master_hash", hashed, commit = true)
        prefs.edit()
            .remove("super_admin_master_password")
            .putInt("admin_failed_attempts", 0)
            .putLong("admin_lockout_until_ms", 0L)
            .apply()

        val accounts = getGlobalAccounts().toMutableList()
        val idx = accounts.indexOfFirst {
            it.email.equals("admin@cashbook.com", ignoreCase = true) || it.username.equals("admin", ignoreCase = true)
        }
        if (idx >= 0) {
            val existing = accounts[idx]
            accounts[idx] = existing.copy(pass = hashed)
        } else {
            accounts.add(0, RegisteredAccount("Super Admin", "admin@cashbook.com", "admin", hashed))
        }
        saveGlobalAccounts(accounts)

        if (isSuperAdminLoggedIn()) {
            putSecretPref("user_password", hashed)
        }
        return true
    }

    suspend fun syncSuperAdminAccountCloudOnly(plainPass: String): Boolean = withContext(Dispatchers.IO) {
        val trimmed = plainPass.trim()
        if (trimmed.length < 6) return@withContext false
        val hashed = SecurityHelper.hashSecret(trimmed)
        val adminAcc = RegisteredAccount("Super Admin", "admin@cashbook.com", "admin", hashed)
        syncUserToMasterCloud(adminAcc)
    }

    fun replaceGlobalAccounts(accounts: List<RegisteredAccount>) {
        val deduped = mutableListOf<RegisteredAccount>()
        accounts.forEach { acc ->
            val cleanEmail = acc.email.trim().lowercase()
            val cleanUser = acc.username.trim().lowercase()
            if ((cleanEmail.isNotBlank() || cleanUser.isNotBlank()) &&
                !cleanEmail.endsWith(".local") && cleanUser != "offline_user"
            ) {
                val idx = deduped.indexOfFirst {
                    (cleanEmail.isNotBlank() && it.email.trim().lowercase() == cleanEmail) ||
                        (cleanUser.isNotBlank() && it.username.trim().lowercase() == cleanUser)
                }
                val normalizedPass = if (acc.pass.isNotBlank()) SecurityHelper.hashSecret(acc.pass) else ""
                if (idx >= 0) {
                    val cur = deduped[idx]
                    deduped[idx] = RegisteredAccount(
                        name = acc.name.ifBlank { cur.name },
                        email = acc.email.ifBlank { cur.email },
                        username = acc.username.ifBlank { cur.username },
                        pass = normalizedPass.ifBlank { cur.pass }
                    )
                } else {
                    deduped.add(acc.copy(pass = normalizedPass))
                }
            }
        }
        val arr = JSONArray()
        deduped.forEach { acc ->
            arr.put(JSONObject().apply {
                put("name", acc.name)
                put("email", acc.email)
                put("username", acc.username)
                put("pass", acc.pass)
            })
        }
        putSecretPref("registered_accounts_json", arr.toString(), commit = true)
    }

    fun saveGlobalAccounts(accounts: List<RegisteredAccount>) {
        val existingList = mutableListOf<RegisteredAccount>()
        val jsonStr = getSecretPref("registered_accounts_json").ifBlank { "[]" }
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val e = obj.optString("email", "")
                val u = obj.optString("username", "")
                if (e.isNotBlank() || u.isNotBlank()) {
                    val rawPass = obj.optString("pass", "").trim()
                    val normalizedPass = if (rawPass.isNotBlank()) SecurityHelper.hashSecret(rawPass) else ""
                    existingList.add(
                        RegisteredAccount(
                            name = obj.optString("name", ""),
                            email = e,
                            username = u,
                            pass = normalizedPass
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error parsing registered_accounts_json in saveGlobalAccounts", e)
        }

        // Merge incoming accounts into existingList
        accounts.forEach { newAcc ->
            if (newAcc.email.isNotBlank() || newAcc.username.isNotBlank()) {
                val incomingHashed = if (newAcc.pass.isNotBlank()) SecurityHelper.hashSecret(newAcc.pass) else ""
                val idx = existingList.indexOfFirst {
                    (it.email.isNotBlank() && it.email.equals(newAcc.email, ignoreCase = true)) ||
                    (it.username.isNotBlank() && it.username.equals(newAcc.username, ignoreCase = true))
                }
                if (idx >= 0) {
                    val current = existingList[idx]
                    existingList[idx] = RegisteredAccount(
                        name = if (newAcc.name.isNotBlank()) newAcc.name else current.name,
                        email = if (newAcc.email.isNotBlank()) newAcc.email else current.email,
                        username = if (newAcc.username.isNotBlank()) newAcc.username else current.username,
                        pass = if (incomingHashed.isNotBlank()) incomingHashed else current.pass
                    )
                } else {
                    existingList.add(newAcc.copy(pass = incomingHashed))
                }
            }
        }

        val arr = JSONArray()
        existingList.forEach { acc ->
            arr.put(JSONObject().apply {
                put("name", acc.name)
                put("email", acc.email)
                put("username", acc.username)
                put("pass", acc.pass)
            })
        }
        putSecretPref("registered_accounts_json", arr.toString(), commit = true)
    }

    fun hasRegisteredAccount(): Boolean {
        val hasRealAccount = getGlobalAccounts().any {
            !it.email.equals("admin@cashbook.com", ignoreCase = true) &&
                !it.email.endsWith(".local", ignoreCase = true) &&
                !it.username.equals("offline_user", ignoreCase = true)
        }
        if (hasRealAccount) return true
        val savedUser = (prefs.getString("username", "") ?: "").trim().lowercase()
        val savedEmail = (prefs.getString("user_email", "") ?: "").trim().lowercase()
        return savedUser.isNotBlank() &&
            savedUser != "offline_user" &&
            savedUser != "admin" &&
            savedUser != "superadmin" &&
            !savedEmail.endsWith(".local")
    }

    fun isUserLoggedIn(): Boolean {
        return prefs.getBoolean("is_user_logged_in", false)
    }

    fun isSuperAdminLoggedIn(): Boolean {
        if (!isUserLoggedIn()) return false
        val email = getEmail().trim().lowercase()
        val username = (prefs.getString("username", "") ?: "").trim().lowercase()
        val isAdminAccount = email == "admin@cashbook.com" || username == "admin" || username == "superadmin"
        if (!isAdminAccount) {
            if (prefs.getBoolean("is_super_admin", false)) {
                prefs.edit().putBoolean("is_super_admin", false).apply()
            }
            return false
        }
        return true
    }

    fun registerUser(name: String, email: String, username: String, pass: String) {
        val trimmedName = name.trim()
        val trimmedEmail = email.trim()
        val trimmedUser = username.trim().ifBlank {
            if (trimmedEmail.contains("@")) trimmedEmail.substringBefore("@")
            else if (trimmedName.isNotBlank()) trimmedName.replace(" ", "").lowercase()
            else "user"
        }
        val finalEmail = if (trimmedEmail.isBlank()) {
            if (trimmedUser.equals("admin", ignoreCase = true) || trimmedUser.equals("superadmin", ignoreCase = true)) "admin@cashbook.com"
            else "$trimmedUser@cashbook.local"
        } else trimmedEmail
        val finalName = if (trimmedName.isBlank()) (if (trimmedUser.equals("admin", ignoreCase = true)) "Super Admin" else trimmedUser) else trimmedName
        val rawPass = pass.trim()
        val hashedPass = if (rawPass.isNotBlank()) SecurityHelper.hashSecret(rawPass) else ""

        val isSuperAdmin = finalEmail.equals("admin@cashbook.com", ignoreCase = true) || trimmedUser.equals("admin", ignoreCase = true) || trimmedUser.equals("superadmin", ignoreCase = true)

        val currentAccounts = getGlobalAccounts().toMutableList()
        val existingIndex = currentAccounts.indexOfFirst {
            it.email.equals(finalEmail, ignoreCase = true) ||
            it.username.equals(trimmedUser, ignoreCase = true)
        }
        val effectiveStoredPass = hashedPass.ifBlank {
            if (existingIndex >= 0) currentAccounts[existingIndex].pass else ""
        }
        val newAccount = RegisteredAccount(finalName, finalEmail, trimmedUser, effectiveStoredPass)
        if (existingIndex >= 0) {
            currentAccounts[existingIndex] = newAccount
        } else {
            currentAccounts.add(newAccount)
        }
        saveGlobalAccounts(currentAccounts)

        prefs.edit()
            .putString("user_name", finalName)
            .putString("user_email", finalEmail)
            .putString("username", trimmedUser)
            .putBoolean("is_user_logged_in", true)
            .putBoolean("is_super_admin", isSuperAdmin)
            .commit()
        putSecretPref("user_password", effectiveStoredPass, commit = true)
        if (!isSuperAdmin && !finalEmail.endsWith(".local", ignoreCase = true)) {
            markEmailTrustedOnThisDevice(finalEmail)
            markEmailTrustedOnThisDevice(trimmedUser)
        }
    }

    fun registerCustomUser(name: String, email: String, username: String, pass: String) = registerUser(name, email, username, pass)

    fun switchUserAccountAuthorized(acc: RegisteredAccount): Boolean {
        if (!isSuperAdminLoggedIn()) return false
        registerUser(acc.name, acc.email, acc.username, acc.pass)
        return true
    }

    fun loginUser(userOrEmail: String, pass: String): Boolean {
        val trimmedUser = userOrEmail.trim().lowercase()
        val trimmedPass = pass.trim()

        if (trimmedUser.isBlank()) return false

        val globalAccounts = getGlobalAccounts()
        val matchedAccount = globalAccounts.firstOrNull { acc ->
            val accEmail = acc.email.trim().lowercase()
            val accUser = acc.username.trim().lowercase()

            trimmedUser == accEmail ||
            (accEmail.contains("@") && trimmedUser == accEmail.substringBefore("@")) ||
            trimmedUser == accUser
        }

        if (matchedAccount != null) {
            val isAdminEntry = matchedAccount.email.equals("admin@cashbook.com", ignoreCase = true) ||
                matchedAccount.username.equals("admin", ignoreCase = true)
            val passMatches = if (isAdminEntry) {
                verifySuperAdminMasterPassword(trimmedPass) ||
                    (matchedAccount.pass.isNotBlank() && SecurityHelper.verifySecret(trimmedPass, matchedAccount.pass))
            } else {
                matchedAccount.pass.isNotBlank() && SecurityHelper.verifySecret(trimmedPass, matchedAccount.pass)
            }

            if (passMatches) {
                val upgradedPass = if (trimmedPass.isNotBlank()) SecurityHelper.hashSecret(trimmedPass) else matchedAccount.pass
                registerUser(matchedAccount.name, matchedAccount.email, matchedAccount.username, upgradedPass)
                return true
            }
            return false
        }

        if (trimmedUser == "admin" || trimmedUser == "superadmin" || trimmedUser == "admin@cashbook.com") {
            return loginSuperAdminWithPassword(trimmedPass)
        }

        return false
    }

    fun loginSuperAdmin(user: String, pass: String): Boolean = loginUser(user, pass)

    private fun verifySuperAdminMasterPassword(candidatePass: String): Boolean {
        if (getAdminLockoutRemainingSeconds() > 0L) return false
        val trimmed = candidatePass.trim()
        if (trimmed.isBlank()) return false

        val storedHash = readStoredAdminHash()
        val isValid = storedHash.isNotBlank() && SecurityHelper.verifySecret(trimmed, storedHash)
        if (isValid) {
            prefs.edit()
                .putInt("admin_failed_attempts", 0)
                .putLong("admin_lockout_until_ms", 0L)
                .apply()
            return true
        }

        val attempts = prefs.getInt("admin_failed_attempts", 0) + 1
        val editor = prefs.edit().putInt("admin_failed_attempts", attempts)
        if (attempts >= 5) {
            val multiplier = (attempts - 4).coerceAtMost(4)
            editor.putLong("admin_lockout_until_ms", System.currentTimeMillis() + 30_000L * multiplier)
        }
        editor.apply()
        return false
    }

    fun loginSuperAdminWithPassword(pass: String): Boolean {
        val trimmed = pass.trim()
        if (trimmed.isBlank()) return false
        if (verifySuperAdminMasterPassword(trimmed)) {
            val hashed = readStoredAdminHash()
            registerUser("Super Admin", "admin@cashbook.com", "admin", hashed)
            return true
        }
        return false
    }

    fun logoutUser() {
        clearGoogleAuth()
        clearPendingCloudAccountSync()
        prefs.edit()
            .putBoolean("is_user_logged_in", false)
            .putBoolean("is_super_admin", false)
            .putBoolean("user_has_modified_local_db", false)
            .putLong("local_db_last_modified_ts", 0L)
            .putLong("local_db_last_synced_ts", 0L)
            .remove("user_email")
            .remove("username")
            .remove("user_name")
            .remove("user_password")
            .remove("firebase_auth_token")
            .remove("firebase_auth_token_expiry")
            .remove("email")
            .remove("name")
            .remove("google_email")
            .remove("google_name")
            .remove("google_avatar_url")
            .remove("access_token")
            .remove("token_saved_time")
            .commit()
    }

    fun logoutSuperAdmin() = logoutUser()

    fun checkEmailExists(email: String, teamMembers: List<TeamMember> = emptyList()): Boolean {
        val target = email.trim().lowercase()
        if (target.isBlank()) return false

        // 1. Check Global Registered Accounts list
        val globalAccounts = getGlobalAccounts()
        val inGlobal = globalAccounts.any { acc ->
            val accEmail = acc.email.trim().lowercase()
            val accUser = acc.username.trim().lowercase()
            val accName = acc.name.trim().lowercase()

            target == accEmail ||
            (accEmail.contains("@") && target == accEmail.substringBefore("@")) ||
            target == accUser ||
            target == accName
        }
        if (inGlobal) return true

        // 2. Check current saved active user in SharedPreferences
        val savedEmail = (prefs.getString("user_email", "") ?: "").trim().lowercase()
        val savedUser = (prefs.getString("username", "") ?: "").trim().lowercase()
        if (savedEmail.isNotBlank() && (target == savedEmail || target == savedUser || (savedEmail.contains("@") && target == savedEmail.substringBefore("@")))) return true

        // 3. Check Google authenticated email
        val googleEmail = (prefs.getString("google_email", "") ?: "").trim().lowercase()
        if (googleEmail.isNotBlank() && target == googleEmail) return true

        // 4. Static admin identifiers
        if (target == "admin@cashbook.com" || target == "admin" || target == "superadmin") return true

        return false
    }

    fun resetPassword(userOrEmail: String, newPass: String): Boolean {
        val trimmed = userOrEmail.trim().lowercase()
        val newTrimmedPass = newPass.trim()
        if (trimmed.isBlank() || newTrimmedPass.length < 6) return false
        if (trimmed == "admin" || trimmed == "superadmin" || trimmed == "admin@cashbook.com") return false

        val activeEmail = getEmail().trim().lowercase()
        val isAuthorizedCaller = isSuperAdminLoggedIn() ||
            (isUserLoggedIn() && (activeEmail == trimmed || (activeEmail.contains("@") && activeEmail.substringBefore("@") == trimmed)))
        if (!isAuthorizedCaller) return false

        val globalAccounts = getGlobalAccounts().toMutableList()
        val index = globalAccounts.indexOfFirst { acc ->
            val accEmail = acc.email.trim().lowercase()
            val accUser = acc.username.trim().lowercase()
            val accName = acc.name.trim().lowercase()

            trimmed == accEmail ||
            (accEmail.contains("@") && trimmed == accEmail.substringBefore("@")) ||
            trimmed == accUser ||
            trimmed == accName
        }

        if (index >= 0) {
            val existing = globalAccounts[index]
            if (existing.email.equals("admin@cashbook.com", ignoreCase = true) ||
                existing.username.equals("admin", ignoreCase = true) ||
                existing.username.equals("superadmin", ignoreCase = true)) {
                return false
            }
            val hashedNewPass = SecurityHelper.hashSecret(newTrimmedPass)
            val updated = RegisteredAccount(existing.name, existing.email, existing.username, hashedNewPass)
            globalAccounts[index] = updated
            saveGlobalAccounts(globalAccounts)

            val currentEmail = (prefs.getString("user_email", "") ?: "").trim().lowercase()
            val currentUsername = (prefs.getString("username", "") ?: "").trim().lowercase()
            if (trimmed == currentEmail || trimmed == currentUsername || existing.email.lowercase() == currentEmail) {
                putSecretPref("user_password", hashedNewPass)
            }
            return true
        }

        val savedUser = (prefs.getString("username", "") ?: "").trim().lowercase()
        val savedEmail = (prefs.getString("user_email", "") ?: "").trim().lowercase()
        if (trimmed == savedUser || trimmed == savedEmail) {
            val finalEmail = if (savedEmail.isNotBlank()) savedEmail else if (trimmed.contains("@")) trimmed else "$trimmed@cashbook.local"
            val finalName = if (trimmed.contains("@")) trimmed.substringBefore("@").replaceFirstChar { it.uppercase() } else trimmed.replaceFirstChar { it.uppercase() }
            val finalUser = if (savedUser.isNotBlank()) savedUser else trimmed
            registerUser(finalName, finalEmail, finalUser, SecurityHelper.hashSecret(newTrimmedPass))
            return true
        }

        return false
    }

    // --- Database Backup Serialization ---

    fun serializeDatabase(
        businesses: List<Business>,
        books: List<Book>,
        transactions: List<Transaction>,
        parties: List<Party>,
        partyTransactions: List<PartyTransaction>,
        teamMembers: List<TeamMember>,
        isPartialExport: Boolean = false,
        auditLogs: List<AuditLog> = emptyList()
    ): String {
        val root = JSONObject()
        root.put("version", 2)
        root.put("is_partial_export", isPartialExport)
        root.put("timestamp", System.currentTimeMillis())
        root.put("device_id", getDeviceId())

        // Store non-sensitive account identity metadata only (never write passwords into backups)
        val accountObj = JSONObject().apply {
            put("username", prefs.getString("username", ""))
            put("user_email", prefs.getString("user_email", ""))
            put("user_name", prefs.getString("user_name", ""))
        }
        root.put("account_info", accountObj)

        // Businesses array
        val bizArray = JSONArray()
        businesses.forEach { biz ->
            bizArray.put(JSONObject().apply {
                put("id", biz.id)
                put("name", biz.name)
                put("userEmail", biz.userEmail)
                put("createdAt", biz.createdAt)
                put("isSynced", biz.isSynced)
            })
        }
        root.put("businesses", bizArray)

        // Books array
        val booksArray = JSONArray()
        books.forEach { book ->
            booksArray.put(JSONObject().apply {
                put("id", book.id)
                put("businessId", book.businessId)
                put("name", book.name)
                put("phone", book.phone)
                put("createdAt", book.createdAt)
                put("isSynced", book.isSynced)
            })
        }
        root.put("books", booksArray)

        // Transactions array
        val txArray = JSONArray()
        transactions.forEach { tx ->
            txArray.put(JSONObject().apply {
                put("id", tx.id)
                put("bookId", tx.bookId)
                put("amount", tx.amount)
                put("type", tx.type)
                put("category", tx.category)
                put("paymentMethod", tx.paymentMethod)
                put("remarks", tx.remarks)
                put("timestamp", tx.timestamp)
                put("isSynced", tx.isSynced)
                if (tx.receiptUri != null) put("receiptUri", tx.receiptUri)
                if (tx.addedByName.isNotBlank()) put("addedByName", tx.addedByName)
                if (tx.addedByEmail.isNotBlank()) put("addedByEmail", tx.addedByEmail)
            })
        }
        root.put("transactions", txArray)

        // Parties array
        val partiesArray = JSONArray()
        parties.forEach { party ->
            partiesArray.put(JSONObject().apply {
                put("id", party.id)
                put("name", party.name)
                put("phone", party.phone)
                put("createdAt", party.createdAt)
            })
        }
        root.put("parties", partiesArray)

        // Party Transactions array
        val pTxArray = JSONArray()
        partyTransactions.forEach { pTx ->
            pTxArray.put(JSONObject().apply {
                put("id", pTx.id)
                put("partyId", pTx.partyId)
                put("amount", pTx.amount)
                put("type", pTx.type)
                put("remarks", pTx.remarks)
                put("timestamp", pTx.timestamp)
                put("isSynced", pTx.isSynced)
            })
        }
        root.put("party_transactions", pTxArray)

        // Team members array
        val teamArray = JSONArray()
        teamMembers.forEach { tm ->
            teamArray.put(JSONObject().apply {
                put("id", tm.id)
                put("businessId", tm.businessId)
                put("name", tm.name)
                put("email", tm.email)
                put("phone", tm.phone)
                put("role", tm.role)
                put("createdAt", tm.createdAt)
                put("allowedBookNames", tm.allowedBookNames)
                put("hideBalance", tm.hideBalance)
                put("lockPastEntries", tm.lockPastEntries)
            })
        }
        root.put("team_members", teamArray)

        // Audit logs array
        val auditArray = JSONArray()
        auditLogs.take(500).forEach { log ->
            auditArray.put(JSONObject().apply {
                put("businessId", log.businessId)
                put("businessName", log.businessName)
                put("bookId", log.bookId)
                put("bookName", log.bookName)
                put("transactionId", log.transactionId)
                put("action", log.action)
                put("summary", log.summary)
                put("oldDetails", log.oldDetails)
                put("newDetails", log.newDetails)
                put("actorName", log.actorName)
                put("actorEmail", log.actorEmail)
                put("actorRole", log.actorRole)
                put("userEmail", log.userEmail)
                put("timestamp", log.timestamp)
            })
        }
        root.put("audit_logs", auditArray)

        // Synced Tombstones (timestamped so deletions replicate without resurrecting and allow re-creation later)
        if (!isPartialExport) {
            root.put("tombstones", exportTombstonesJson())
        }

        return root.toString(2)
    }

    private fun isOfflineBusinessOrEmail(email: String?, name: String?): Boolean {
        val cleanEmail = (email ?: "").trim().lowercase()
        val cleanName = (name ?: "").trim().lowercase()
        return cleanEmail == "offline@cashbook.local" ||
            cleanEmail == "offline_user@cashbook.local" ||
            cleanEmail.endsWith(".local") ||
            cleanName == "offline user's business" ||
            cleanName == "offline business"
    }

    private data class SerializedSnapshot(
        val businesses: List<Business>,
        val books: List<Book>,
        val transactions: List<Transaction>,
        val partyTransactions: List<PartyTransaction>,
        val preSerializeModifiedTs: Long
    )

    private suspend fun serializeDatabaseFromDaoWithSnapshot(dao: LedgerDao): Pair<String, SerializedSnapshot> = withContext(Dispatchers.IO) {
        val preSerializeModifiedTs = prefs.getLong("local_db_last_modified_ts", 0L)
        val activeEmail = getEmail().trim().lowercase()
        val isCloudSession = isRealCloudAccount()
        val allBusinesses = dao.getAllBusinessesList()
        val allTeam = dao.getAllTeamMembersList()

        val ownedOrRelevantBusinesses = when {
            isCloudSession -> {
                allBusinesses.filter { biz ->
                    val owner = biz.userEmail.trim().lowercase()
                    if (isOfflineBusinessOrEmail(owner, biz.name)) {
                        false
                    } else {
                        owner == activeEmail || (owner.isBlank() && !isBusinessDeleted(biz.name, biz.createdAt))
                    }
                }
            }
            activeEmail == "offline@cashbook.local" -> {
                allBusinesses.filter { biz ->
                    val owner = biz.userEmail.trim().lowercase()
                    owner == "offline@cashbook.local" || owner.isBlank()
                }
            }
            else -> allBusinesses
        }

        val exportedBizIds = ownedOrRelevantBusinesses.map { it.id }.toSet()
        val books = dao.getAllBooksList().filter { it.businessId in exportedBizIds }
        val exportedBookIds = books.map { it.id }.toSet()
        val transactions = dao.getAllTransactionsList().filter { it.bookId in exportedBookIds }
        val parties = dao.getAllPartiesList()
        val partyTransactions = dao.getAllPartyTransactionsList()
        val teamMembers = allTeam.filter { it.businessId in exportedBizIds }
        val exportedBizNames = ownedOrRelevantBusinesses.map { it.name.trim().lowercase() }.toSet()
        val auditLogs = dao.getAllAuditLogsList().filter {
            it.businessId in exportedBizIds || it.businessName.trim().lowercase() in exportedBizNames
        }

        pruneTombstonesForActiveEntities(
            businesses = ownedOrRelevantBusinesses,
            books = books,
            transactions = transactions,
            parties = parties,
            partyTransactions = partyTransactions
        )

        val json = serializeDatabase(
            businesses = ownedOrRelevantBusinesses,
            books = books,
            transactions = transactions,
            parties = parties,
            partyTransactions = partyTransactions,
            teamMembers = teamMembers,
            auditLogs = auditLogs
        )
        Pair(
            json,
            SerializedSnapshot(
                businesses = ownedOrRelevantBusinesses,
                books = books,
                transactions = transactions,
                partyTransactions = partyTransactions,
                preSerializeModifiedTs = preSerializeModifiedTs
            )
        )
    }

    private suspend fun markSerializedSnapshotSynced(dao: LedgerDao, snapshot: SerializedSnapshot) = withContext(Dispatchers.IO) {
        val currentBusinesses = dao.getAllBusinessesList().associateBy { it.id }
        snapshot.businesses.forEach { snapBiz ->
            val curr = currentBusinesses[snapBiz.id]
            if (curr != null && !curr.isSynced && curr.name == snapBiz.name && curr.userEmail == snapBiz.userEmail) {
                dao.updateBusiness(curr.copy(isSynced = true))
            }
        }

        val currentBooks = dao.getAllBooksList().associateBy { it.id }
        snapshot.books.forEach { snapBook ->
            val curr = currentBooks[snapBook.id]
            if (curr != null && !curr.isSynced && curr.name == snapBook.name && curr.phone == snapBook.phone) {
                dao.updateBook(curr.copy(isSynced = true))
            }
        }

        val currentTxs = dao.getAllTransactionsList().associateBy { it.id }
        snapshot.transactions.forEach { snapTx ->
            val curr = currentTxs[snapTx.id]
            if (curr != null && !curr.isSynced &&
                curr.amount == snapTx.amount &&
                curr.type == snapTx.type &&
                curr.category == snapTx.category &&
                curr.paymentMethod == snapTx.paymentMethod &&
                curr.remarks == snapTx.remarks &&
                curr.timestamp == snapTx.timestamp &&
                curr.receiptUri == snapTx.receiptUri
            ) {
                dao.updateTransaction(curr.copy(isSynced = true))
            }
        }

        val currentPTxs = dao.getAllPartyTransactionsList().associateBy { it.id }
        snapshot.partyTransactions.forEach { snapPTx ->
            val curr = currentPTxs[snapPTx.id]
            if (curr != null && !curr.isSynced &&
                curr.amount == snapPTx.amount &&
                curr.type == snapPTx.type &&
                curr.remarks == snapPTx.remarks &&
                curr.timestamp == snapPTx.timestamp
            ) {
                dao.insertPartyTransaction(curr.copy(isSynced = true))
            }
        }
    }

    suspend fun serializeDatabaseFromDao(dao: LedgerDao): String =
        serializeDatabaseFromDaoWithSnapshot(dao).first

    suspend fun restoreDatabase(jsonString: String, dao: LedgerDao): Boolean = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject(jsonString)

            // Never overwrite active user identity or elevate Super Admin privileges from synced/restored JSON data.
            // Ledger restore only merges business/book/transaction/party records for the signed-in session.

            if (root.has("global_accounts")) {
                val accArr = root.getJSONArray("global_accounts")
                val remoteTs = root.optLong("timestamp", 0L)
                val existingLocal = getGlobalAccounts()
                val activeLocalPass = getSecretPref("user_password").trim()
                val activeLocalEmail = getEmail().trim().lowercase()
                val restoredList = mutableListOf<RegisteredAccount>()
                for (i in 0 until accArr.length()) {
                    val obj = accArr.getJSONObject(i)
                    val rEmail = obj.optString("email", "")
                    val rUser = obj.optString("username", "")
                    var rPass = obj.optString("pass", "").trim()

                    val cleanREmail = rEmail.trim().lowercase()
                    val resetKey = "pw_reset_ts_" + (cleanREmail.ifBlank { rUser.trim().lowercase() }).replace(Regex("[^a-zA-Z0-9_]"), "_")
                    val localResetTs = prefs.getLong(resetKey, 0L)
                    val matchedLocal = existingLocal.find {
                        (cleanREmail.isNotBlank() && it.email.equals(cleanREmail, true)) ||
                            (rUser.isNotBlank() && it.username.equals(rUser, true))
                    }
                    if (cleanREmail.isNotBlank() && cleanREmail == activeLocalEmail && activeLocalPass.isNotBlank()) {
                        rPass = activeLocalPass
                    } else if (localResetTs > remoteTs && matchedLocal != null && matchedLocal.pass.isNotBlank()) {
                        rPass = matchedLocal.pass
                    } else if (rPass.isBlank() && matchedLocal != null && matchedLocal.pass.isNotBlank()) {
                        rPass = matchedLocal.pass
                    }

                    if (rPass.isNotBlank() && !SecurityHelper.isHashedSecret(rPass)) {
                        rPass = SecurityHelper.hashSecret(rPass)
                    }

                    restoredList.add(
                        RegisteredAccount(
                            name = obj.optString("name", ""),
                            email = rEmail,
                            username = rUser,
                            pass = rPass
                        )
                    )
                }
                if (restoredList.isNotEmpty()) {
                    saveGlobalAccounts(restoredList)
                }
            }

            val isPartialExport = root.optBoolean("is_partial_export", false)
            val remoteTimestamp = root.optLong("timestamp", 0L)
            val sessionEmail = getEmail().trim().lowercase()
            val isCloudSession = isRealCloudAccount()
            val localModifiedTs = prefs.getLong("local_db_last_modified_ts", 0L)

            if (!isPartialExport && root.has("tombstones")) {
                importTombstonesJson(root.getJSONObject("tombstones"), remoteTimestamp)
            }

            // Purge any locally remaining offline or tombstoned businesses before merge
            if (isCloudSession) {
                val toPurge = dao.getAllBusinessesList().filter { localBiz ->
                    val deletedByTombstone = isBusinessDeleted(localBiz.name, localBiz.createdAt)
                    val isOfflineLeaked = isOfflineBusinessOrEmail(localBiz.userEmail, localBiz.name) &&
                        !localBiz.userEmail.equals(sessionEmail, ignoreCase = true) &&
                        isBusinessDeleted(localBiz.name, 0L)
                    deletedByTombstone || isOfflineLeaked
                }
                toPurge.forEach { localBiz ->
                    dao.deleteBooksForBusiness(localBiz.id)
                    dao.deleteTeamMembersForBusiness(localBiz.id)
                    dao.deleteBusiness(localBiz)
                }
            }

            var existingBizList = dao.getAllBusinessesList().toMutableList()
            var existingBooksList = dao.getAllBooksList().toMutableList()
            val existingTxList = dao.getAllTransactionsList().toMutableList()
            val existingPartiesList = dao.getAllPartiesList().toMutableList()
            val existingPartyTxList = dao.getAllPartyTransactionsList().toMutableList()
            val existingTeamList = dao.getAllTeamMembersList().toMutableList()

            val bizIdMap = mutableMapOf<Int, Int>()
            val bookIdMap = mutableMapOf<Int, Int>()
            val partyIdMap = mutableMapOf<Int, Int>()

            // Restore/Merge Businesses (2-pass: exact name first, then createdAt fallback for renames, deduplicating identical remote rows)
            if (root.has("businesses")) {
                val bizArray = root.getJSONArray("businesses")
                val docAccountEmail = root.optJSONObject("account_info")?.optString("user_email", "")?.trim()?.lowercase() ?: ""
                val bookCountByRemoteBizId = mutableMapOf<Int, Int>()
                if (root.has("books")) {
                    val booksArray = root.getJSONArray("books")
                    for (bi in 0 until booksArray.length()) {
                        val bObj = booksArray.getJSONObject(bi)
                        val bId = bObj.optInt("businessId", -1)
                        if (bId >= 0) {
                            bookCountByRemoteBizId[bId] = (bookCountByRemoteBizId[bId] ?: 0) + 1
                        }
                    }
                }
                data class RemoteBizRow(val oldId: Int, val name: String, val ownerEmail: String, val createdAt: Long)
                val remoteBizRows = mutableListOf<RemoteBizRow>()
                for (i in 0 until bizArray.length()) {
                    val obj = bizArray.getJSONObject(i)
                    val oldId = obj.getInt("id")
                    val bName = obj.getString("name").trim()
                    val rawBizEmail = obj.optString("userEmail", "").trim().lowercase()
                    val createdAt = obj.getLong("createdAt")
                    if (isCloudSession && isOfflineBusinessOrEmail(rawBizEmail, bName)) continue
                    if (isBusinessDeleted(bName, createdAt)) continue
                    val remoteBooksForRow = bookCountByRemoteBizId[oldId] ?: 0
                    val isAutoStub = (bName.equals("Main Business", ignoreCase = true) ||
                        bName.equals("Offline Business", ignoreCase = true) ||
                        bName.equals("Offline User's Business", ignoreCase = true)) && remoteBooksForRow == 0
                    if (isAutoStub) continue
                    val ownerEmail = when {
                        rawBizEmail.isNotBlank() -> rawBizEmail
                        docAccountEmail.isNotBlank() && !docAccountEmail.endsWith(".local") -> docAccountEmail
                        else -> sessionEmail
                    }
                    remoteBizRows.add(RemoteBizRow(oldId, bName, ownerEmail, createdAt))
                }

                // Track canonical local ID per (normalized name, ownerEmail) so duplicate remote rows map to one business
                val matchedRemoteBizIndices = mutableSetOf<Int>()
                val canonicalKeyToLocalId = mutableMapOf<String, Int>()
                fun bizKey(name: String, owner: String): String =
                    "${name.trim().lowercase()}|${owner.trim().lowercase()}"

                // Pass 1: exact name match (preferring rows that own books first)
                remoteBizRows.forEachIndexed { idx, row ->
                    val key = bizKey(row.name, row.ownerEmail)
                    val alreadyMappedId = canonicalKeyToLocalId[key]
                    if (alreadyMappedId != null) {
                        matchedRemoteBizIndices.add(idx)
                        bizIdMap[row.oldId] = alreadyMappedId
                        return@forEachIndexed
                    }
                    val matchedByName = existingBizList.find {
                        it.name.equals(row.name, ignoreCase = true) &&
                            (it.userEmail.isBlank() || it.userEmail.equals(row.ownerEmail, ignoreCase = true)) &&
                            !bizIdMap.containsValue(it.id)
                    } ?: existingBizList.find {
                        it.name.equals(row.name, ignoreCase = true) &&
                            (it.userEmail.isBlank() || it.userEmail.equals(row.ownerEmail, ignoreCase = true))
                    }
                    if (matchedByName != null) {
                        matchedRemoteBizIndices.add(idx)
                        bizIdMap[row.oldId] = matchedByName.id
                        canonicalKeyToLocalId[key] = matchedByName.id
                        val needsEmailFix = matchedByName.userEmail.isBlank() && row.ownerEmail.isNotBlank()
                        val needsNameFix = matchedByName.isSynced && !matchedByName.name.equals(row.name, ignoreCase = true) && row.name.isNotBlank()
                        if (needsEmailFix || needsNameFix) {
                            val updatedBiz = matchedByName.copy(
                                name = if (needsNameFix) row.name else matchedByName.name,
                                userEmail = if (needsEmailFix) row.ownerEmail else matchedByName.userEmail,
                                isSynced = matchedByName.isSynced
                            )
                            dao.updateBusiness(updatedBiz)
                            val listIdx = existingBizList.indexOfFirst { it.id == matchedByName.id }
                            if (listIdx >= 0) existingBizList[listIdx] = updatedBiz
                        }
                    }
                }

                // Pass 2: createdAt match (handles renamed business without creating duplicate) or default placeholder match, else insert once per unique key
                remoteBizRows.forEachIndexed { idx, row ->
                    if (idx in matchedRemoteBizIndices) return@forEachIndexed
                    val key = bizKey(row.name, row.ownerEmail)
                    val alreadyInsertedId = canonicalKeyToLocalId[key]
                    if (alreadyInsertedId != null) {
                        bizIdMap[row.oldId] = alreadyInsertedId
                        return@forEachIndexed
                    }
                    val matchedByCreatedAt = if (row.createdAt > 0L) {
                        existingBizList.filter {
                            it.createdAt == row.createdAt &&
                                (it.userEmail.isBlank() || it.userEmail.equals(row.ownerEmail, ignoreCase = true)) &&
                                !bizIdMap.containsValue(it.id)
                        }.sortedBy { it.isSynced }.firstOrNull() // Prefer locally modified (!isSynced) renamed business first
                    } else null

                    val defaultMatch = if (matchedByCreatedAt == null && existingBizList.size == 1 && existingTxList.isEmpty() &&
                        !bizIdMap.containsValue(existingBizList[0].id) &&
                        (existingBizList[0].userEmail.isBlank() || existingBizList[0].userEmail.equals(row.ownerEmail, ignoreCase = true)) &&
                        (existingBizList[0].name.contains("@") || existingBizList[0].name == "My Business" || existingBizList[0].name == "Main Business")) {
                        existingBizList[0]
                    } else null

                    val matched = matchedByCreatedAt ?: defaultMatch
                    if (matched != null) {
                        bizIdMap[row.oldId] = matched.id
                        canonicalKeyToLocalId[key] = matched.id
                        val needsEmailFix = matched.userEmail.isBlank() && row.ownerEmail.isNotBlank()
                        val needsNameFix = matched.isSynced && !matched.name.equals(row.name, ignoreCase = true) && row.name.isNotBlank()
                        if (needsEmailFix || needsNameFix) {
                            val updatedBiz = matched.copy(
                                name = if (needsNameFix) row.name else matched.name,
                                userEmail = if (needsEmailFix) row.ownerEmail else matched.userEmail,
                                isSynced = matched.isSynced
                            )
                            dao.updateBusiness(updatedBiz)
                            val listIdx = existingBizList.indexOfFirst { it.id == matched.id }
                            if (listIdx >= 0) existingBizList[listIdx] = updatedBiz
                        }
                    } else {
                        val newBiz = Business(
                            id = 0,
                            name = row.name,
                            userEmail = row.ownerEmail,
                            createdAt = row.createdAt,
                            isSynced = true
                        )
                        val newId = dao.insertBusiness(newBiz).toInt()
                        bizIdMap[row.oldId] = newId
                        canonicalKeyToLocalId[key] = newId
                        existingBizList.add(newBiz.copy(id = newId))
                    }
                }

                // Delete local businesses owned by this user that were deleted on remote (Skip for partial export or when local has newer edits)
                if (!isPartialExport && remoteTimestamp > localModifiedTs) {
                    val remoteBizIdsInLocal = bizIdMap.values.toSet()
                    val remoteBizNames = remoteBizRows.map { it.name.trim().lowercase() }.toSet()
                    val bizToDelete = existingBizList.filter { localBiz ->
                        val belongsToSession = if (isCloudSession) {
                            localBiz.userEmail.equals(sessionEmail, ignoreCase = true)
                        } else {
                            localBiz.userEmail.equals(sessionEmail, ignoreCase = true) || localBiz.userEmail.isBlank()
                        }
                        belongsToSession && localBiz.isSynced && !remoteBizIdsInLocal.contains(localBiz.id) && !remoteBizNames.contains(localBiz.name.trim().lowercase())
                    }
                    bizToDelete.forEach { localBiz ->
                        dao.deleteBooksForBusiness(localBiz.id)
                        dao.deleteTeamMembersForBusiness(localBiz.id)
                        dao.deleteBusiness(localBiz)
                        existingBizList.remove(localBiz)
                    }
                }
            }

            // Restore/Merge Books (2-pass: exact name first, then createdAt fallback for renames, never overwrite unsynced local edits)
            if (root.has("books")) {
                val booksArray = root.getJSONArray("books")
                val remoteBookKeys = mutableSetOf<String>()
                data class RemoteBookRow(val oldId: Int, val mappedBizId: Int, val name: String, val phone: String, val createdAt: Long)
                val remoteBookRows = mutableListOf<RemoteBookRow>()
                for (i in 0 until booksArray.length()) {
                    val obj = booksArray.getJSONObject(i)
                    val oldId = obj.getInt("id")
                    val oldBizId = obj.optInt("businessId", 1)
                    val mappedBizId = bizIdMap[oldBizId] ?: oldBizId
                    val bkName = obj.getString("name")
                    val phone = obj.optString("phone", "")
                    val createdAt = obj.getLong("createdAt")
                    if (isBookDeleted(mappedBizId, bkName)) continue
                    remoteBookKeys.add("$mappedBizId:${bkName.trim().lowercase()}")
                    remoteBookRows.add(RemoteBookRow(oldId, mappedBizId, bkName, phone, createdAt))
                }

                val matchedRemoteBookIndices = mutableSetOf<Int>()
                // Pass 1: exact name match inside mappedBizId
                remoteBookRows.forEachIndexed { idx, row ->
                    val matchedByName = existingBooksList.find {
                        it.businessId == row.mappedBizId &&
                            it.name.equals(row.name, ignoreCase = true) &&
                            !bookIdMap.containsValue(it.id)
                    } ?: existingBooksList.find {
                        it.businessId == row.mappedBizId && it.name.equals(row.name, ignoreCase = true)
                    }
                    if (matchedByName != null) {
                        matchedRemoteBookIndices.add(idx)
                        bookIdMap[row.oldId] = matchedByName.id
                        if (matchedByName.isSynced && ((!matchedByName.name.equals(row.name, ignoreCase = true) && row.name.isNotBlank()) || matchedByName.phone != row.phone)) {
                            val updatedBook = matchedByName.copy(name = row.name, phone = row.phone, isSynced = true)
                            dao.updateBook(updatedBook)
                            val listIdx = existingBooksList.indexOfFirst { it.id == matchedByName.id }
                            if (listIdx >= 0) existingBooksList[listIdx] = updatedBook
                        }
                    }
                }

                // Pass 2: createdAt match (handles renamed book without duplicating) or default placeholder match, else insert
                remoteBookRows.forEachIndexed { idx, row ->
                    if (idx in matchedRemoteBookIndices) return@forEachIndexed
                    val matchedByCreatedAt = if (row.createdAt > 0L) {
                        existingBooksList.filter {
                            it.businessId == row.mappedBizId &&
                                it.createdAt == row.createdAt &&
                                !bookIdMap.containsValue(it.id)
                        }.sortedBy { it.isSynced }.firstOrNull() // Prefer locally modified (!isSynced) renamed book first
                    } else null

                    val defaultBookMatch = if (matchedByCreatedAt == null && existingBooksList.size == 1 && existingTxList.isEmpty() &&
                        existingBooksList[0].businessId == row.mappedBizId && !bookIdMap.containsValue(existingBooksList[0].id)) {
                        existingBooksList[0]
                    } else null

                    val matched = matchedByCreatedAt ?: defaultBookMatch
                    if (matched != null) {
                        bookIdMap[row.oldId] = matched.id
                        if (matched.isSynced && ((!matched.name.equals(row.name, ignoreCase = true) && row.name.isNotBlank()) || matched.phone != row.phone)) {
                            val updatedBook = matched.copy(name = row.name, phone = row.phone, isSynced = true)
                            dao.updateBook(updatedBook)
                            val listIdx = existingBooksList.indexOfFirst { it.id == matched.id }
                            if (listIdx >= 0) existingBooksList[listIdx] = updatedBook
                        }
                    } else {
                        val newBook = Book(id = 0, businessId = row.mappedBizId, name = row.name, phone = row.phone, createdAt = row.createdAt, isSynced = true)
                        val newId = dao.insertBook(newBook).toInt()
                        bookIdMap[row.oldId] = newId
                        existingBooksList.add(newBook.copy(id = newId))
                    }
                }

                // Delete local books that were deleted on remote (strictly scoped to businesses owned by this user; never touch joined/shared workspaces)
                if (!isPartialExport) {
                    val ownedBizIds = existingBizList.filter { localBiz ->
                        val owner = localBiz.userEmail.trim().lowercase()
                        if (isCloudSession) owner == sessionEmail else (owner == sessionEmail || owner.isBlank())
                    }.map { it.id }.toSet()
                    val remoteBookIdsInLocal = bookIdMap.values.toSet()
                    val targetBizIds = if (bizIdMap.isNotEmpty()) bizIdMap.values.toSet().intersect(ownedBizIds) else ownedBizIds
                    val booksToDelete = existingBooksList.filter { localBook ->
                        localBook.isSynced && targetBizIds.contains(localBook.businessId) && !remoteBookIdsInLocal.contains(localBook.id) && !remoteBookKeys.contains("${localBook.businessId}:${localBook.name.trim().lowercase()}")
                    }
                    booksToDelete.forEach { localBook ->
                        dao.deleteBook(localBook)
                        existingBooksList.remove(localBook)
                    }
                }
            }

            // Restore/Merge Parties
            if (root.has("parties")) {
                val partiesArray = root.getJSONArray("parties")
                val remotePartyNames = mutableSetOf<String>()
                for (i in 0 until partiesArray.length()) {
                    val obj = partiesArray.getJSONObject(i)
                    val oldId = obj.getInt("id")
                    val pName = obj.getString("name")
                    val phone = obj.optString("phone", "")
                    val createdAt = obj.getLong("createdAt")

                    if (isPartyDeleted(pName)) continue

                    remotePartyNames.add(pName.trim().lowercase())

                    val matched = existingPartiesList.find { it.name.equals(pName, ignoreCase = true) }
                    if (matched != null) {
                        partyIdMap[oldId] = matched.id
                    } else {
                        val newParty = Party(id = 0, name = pName, phone = phone, createdAt = createdAt)
                        val newId = dao.insertParty(newParty).toInt()
                        partyIdMap[oldId] = newId
                        existingPartiesList.add(newParty.copy(id = newId))
                    }
                }

                // Delete local parties that were deleted on remote (Skip for partial export share)
                if (!isPartialExport) {
                    val remotePartyIdsInLocal = partyIdMap.values.toSet()
                    val partiesToDelete = existingPartiesList.filter { localParty ->
                        !remotePartyIdsInLocal.contains(localParty.id) && !remotePartyNames.contains(localParty.name.trim().lowercase())
                    }
                    partiesToDelete.forEach { localParty ->
                        dao.deleteParty(localParty)
                        existingPartiesList.remove(localParty)
                    }
                }
            }

            // Restore/Merge Transactions
            if (root.has("transactions")) {
                val txArray = root.getJSONArray("transactions")
                val remoteTxTimestamps = mutableSetOf<Long>()
                for (i in 0 until txArray.length()) {
                    val obj = txArray.getJSONObject(i)
                    val oldBookId = obj.getInt("bookId")
                    val mappedBookId = bookIdMap[oldBookId] ?: oldBookId
                    val amount = obj.getDouble("amount")
                    val type = obj.getString("type")
                    val category = obj.getString("category")
                    val paymentMethod = obj.getString("paymentMethod")
                    val remarks = obj.getString("remarks")
                    val timestamp = obj.getLong("timestamp")
                    val receiptUri = if (obj.has("receiptUri")) obj.optString("receiptUri", null) else null
                    val addedByName = obj.optString("addedByName", "")
                    val addedByEmail = obj.optString("addedByEmail", "")

                    if (isTransactionDeleted(timestamp)) continue

                    remoteTxTimestamps.add(timestamp)

                    val matched = existingTxList.find { it.timestamp == timestamp && it.bookId == mappedBookId }
                    if (matched != null) {
                        // Never overwrite an unsynced local edit with stale remote cloud data
                        if (!matched.isSynced) continue
                        val effectiveAddedByName = addedByName.ifBlank { matched.addedByName }
                        val effectiveAddedByEmail = addedByEmail.ifBlank { matched.addedByEmail }
                        if (matched.amount != amount || matched.type != type || matched.category != category ||
                            matched.paymentMethod != paymentMethod || matched.remarks != remarks || matched.receiptUri != receiptUri ||
                            matched.addedByName != effectiveAddedByName || matched.addedByEmail != effectiveAddedByEmail) {
                            val updatedTx = matched.copy(
                                amount = amount,
                                type = type,
                                category = category,
                                paymentMethod = paymentMethod,
                                remarks = remarks,
                                receiptUri = receiptUri,
                                isSynced = true,
                                addedByName = effectiveAddedByName,
                                addedByEmail = effectiveAddedByEmail
                            )
                            dao.updateTransaction(updatedTx)
                            val idx = existingTxList.indexOfFirst { it.id == matched.id }
                            if (idx >= 0) existingTxList[idx] = updatedTx
                        }
                    } else {
                        val newTx = Transaction(
                            id = 0,
                            bookId = mappedBookId,
                            amount = amount,
                            type = type,
                            category = category,
                            paymentMethod = paymentMethod,
                            remarks = remarks,
                            timestamp = timestamp,
                            isSynced = true,
                            receiptUri = receiptUri,
                            addedByName = addedByName,
                            addedByEmail = addedByEmail
                        )
                        val newId = dao.insertTransaction(newTx).toInt()
                        existingTxList.add(newTx.copy(id = newId))
                    }
                }

                // Delete local transactions that were deleted on remote (strictly scoped to books inside owned businesses)
                if (!isPartialExport) {
                    val ownedBizIds = existingBizList.filter { localBiz ->
                        val owner = localBiz.userEmail.trim().lowercase()
                        if (isCloudSession) owner == sessionEmail else (owner == sessionEmail || owner.isBlank())
                    }.map { it.id }.toSet()
                    val ownedBookIds = existingBooksList.filter { it.businessId in ownedBizIds }.map { it.id }.toSet()
                    val targetBookIds = if (bookIdMap.isNotEmpty()) bookIdMap.values.toSet().intersect(ownedBookIds) else ownedBookIds
                    val toDelete = existingTxList.filter { localTx ->
                        localTx.isSynced && targetBookIds.contains(localTx.bookId) && !remoteTxTimestamps.contains(localTx.timestamp)
                    }
                    toDelete.forEach { localTx ->
                        dao.deleteTransaction(localTx)
                        existingTxList.remove(localTx)
                    }
                }
            }

            // Restore/Merge Party Transactions
            if (root.has("party_transactions")) {
                val pTxArray = root.getJSONArray("party_transactions")
                val remotePartyTxTimestamps = mutableSetOf<Long>()
                for (i in 0 until pTxArray.length()) {
                    val obj = pTxArray.getJSONObject(i)
                    val oldPartyId = obj.getInt("partyId")
                    val mappedPartyId = partyIdMap[oldPartyId] ?: oldPartyId
                    val amount = obj.getDouble("amount")
                    val type = obj.getString("type")
                    val remarks = obj.getString("remarks")
                    val timestamp = obj.getLong("timestamp")

                    if (isPartyTransactionDeleted(timestamp)) continue

                    remotePartyTxTimestamps.add(timestamp)

                    val matched = existingPartyTxList.find { it.timestamp == timestamp && it.partyId == mappedPartyId }
                    if (matched != null) {
                        // Never overwrite an unsynced local party-entry edit with stale cloud data
                        if (!matched.isSynced) continue
                        if (matched.amount != amount || matched.type != type || matched.remarks != remarks) {
                            val updatedPTx = matched.copy(
                                amount = amount,
                                type = type,
                                remarks = remarks,
                                isSynced = true
                            )
                            dao.insertPartyTransaction(updatedPTx)
                            val idx = existingPartyTxList.indexOfFirst { it.id == matched.id }
                            if (idx >= 0) existingPartyTxList[idx] = updatedPTx
                        }
                    } else {
                        val newPTx = PartyTransaction(
                            id = 0,
                            partyId = mappedPartyId,
                            amount = amount,
                            type = type,
                            remarks = remarks,
                            timestamp = timestamp,
                            isSynced = true
                        )
                        val newId = dao.insertPartyTransaction(newPTx).toInt()
                        existingPartyTxList.add(newPTx.copy(id = newId))
                    }
                }

                // Delete local party transactions deleted on remote (Skip for partial export share)
                if (!isPartialExport) {
                    val targetPartyIds = if (partyIdMap.isNotEmpty()) partyIdMap.values.toSet() else existingPartiesList.map { it.id }.toSet()
                    val toDelete = existingPartyTxList.filter { localPTx ->
                        localPTx.isSynced && targetPartyIds.contains(localPTx.partyId) && !remotePartyTxTimestamps.contains(localPTx.timestamp)
                    }
                    toDelete.forEach { localPTx ->
                        dao.deletePartyTransaction(localPTx)
                        existingPartyTxList.remove(localPTx)
                    }
                }
            }

            // Restore/Merge Team Members
            if (root.has("team_members")) {
                val teamArray = root.getJSONArray("team_members")
                val remoteTeamEmails = mutableSetOf<String>()
                val hasPendingLocalModifications = prefs.getBoolean("user_has_modified_local_db", false) && localModifiedTs > remoteTimestamp
                for (i in 0 until teamArray.length()) {
                    val obj = teamArray.getJSONObject(i)
                    val oldBizId = obj.optInt("businessId", 1)
                    val mappedBizId = bizIdMap[oldBizId] ?: oldBizId
                    val name = obj.getString("name")
                    val email = obj.getString("email")
                    val phone = obj.getString("phone")
                    val role = obj.getString("role")
                    val createdAt = obj.getLong("createdAt")
                    val allowedBookNames = obj.optString("allowedBookNames", "")
                    val hideBalance = obj.optBoolean("hideBalance", false) && canRoleHideBalance(role)
                    val lockPastEntries = if (obj.has("lockPastEntries")) {
                        obj.optBoolean("lockPastEntries", false) && canRoleLockPastEntries(role)
                    } else {
                        defaultLockPastEntriesForRole(role)
                    }

                    if (isTeamMemberDeleted(email)) continue

                    remoteTeamEmails.add(email.trim().lowercase())

                    val matched = existingTeamList.find { it.email.equals(email, ignoreCase = true) && it.businessId == mappedBizId }
                    val memberEditTs = prefs.getLong("team_member_edit_ts_${sanitizeDocKey(email)}", 0L)
                    val localTeamChangeIsNewer = memberEditTs > remoteTimestamp || hasPendingLocalModifications

                    if (matched != null) {
                        if (!localTeamChangeIsNewer && (matched.name != name || matched.phone != phone || matched.role != role || matched.allowedBookNames != allowedBookNames || matched.hideBalance != hideBalance || matched.lockPastEntries != lockPastEntries)) {
                            val updatedTM = matched.copy(name = name, phone = phone, role = role, allowedBookNames = allowedBookNames, hideBalance = hideBalance, lockPastEntries = lockPastEntries)
                            dao.insertTeamMember(updatedTM)
                            val idx = existingTeamList.indexOfFirst { it.id == matched.id }
                            if (idx >= 0) existingTeamList[idx] = updatedTM
                        }
                    } else {
                        val newMember = TeamMember(
                            id = 0,
                            businessId = mappedBizId,
                            name = name,
                            email = email,
                            phone = phone,
                            role = role,
                            createdAt = createdAt,
                            allowedBookNames = allowedBookNames,
                            hideBalance = hideBalance,
                            lockPastEntries = lockPastEntries
                        )
                        val newId = dao.insertTeamMember(newMember).toInt()
                        existingTeamList.add(newMember.copy(id = newId))
                    }
                }

                val ownedBizIds = existingBizList.filter { localBiz ->
                    val owner = localBiz.userEmail.trim().lowercase()
                    if (isCloudSession) owner == sessionEmail else (owner == sessionEmail || owner.isBlank())
                }.map { it.id }.toSet()
                val targetBizIds = if (bizIdMap.isNotEmpty()) bizIdMap.values.toSet().intersect(ownedBizIds) else ownedBizIds
                val membersToDelete = existingTeamList.filter { localTM ->
                    val localEmail = localTM.email.trim().lowercase()
                    val memberEditTs = prefs.getLong("team_member_edit_ts_${sanitizeDocKey(localEmail)}", 0L)
                    val recentlyEditedLocally = memberEditTs > remoteTimestamp || hasPendingLocalModifications
                    !recentlyEditedLocally &&
                        targetBizIds.contains(localTM.businessId) &&
                        !remoteTeamEmails.contains(localEmail)
                }
                membersToDelete.forEach { localTM ->
                    dao.deleteTeamMember(localTM)
                    existingTeamList.remove(localTM)
                }
            }

            if (root.has("audit_logs")) {
                val auditArr = root.getJSONArray("audit_logs")
                val existingAuditKeys = dao.getAllAuditLogsList().map {
                    "${it.timestamp}|${it.action}|${it.actorEmail.lowercase()}|${it.summary}"
                }.toHashSet()
                for (i in 0 until auditArr.length()) {
                    val obj = auditArr.getJSONObject(i)
                    val oldBizId = obj.optInt("businessId", 0)
                    val mappedBizId = bizIdMap[oldBizId] ?: oldBizId
                    val oldBkId = obj.optInt("bookId", 0)
                    val mappedBkId = bookIdMap[oldBkId] ?: oldBkId
                    val ts = obj.optLong("timestamp", 0L)
                    val action = obj.optString("action", "EDITED")
                    val actorEmail = obj.optString("actorEmail", "")
                    val summary = obj.optString("summary", "")
                    val dedupKey = "$ts|$action|${actorEmail.lowercase()}|$summary"
                    if (ts > 0L && dedupKey !in existingAuditKeys) {
                        dao.insertAuditLog(
                            AuditLog(
                                businessId = mappedBizId,
                                businessName = obj.optString("businessName", ""),
                                bookId = mappedBkId,
                                bookName = obj.optString("bookName", ""),
                                transactionId = obj.optInt("transactionId", 0),
                                action = action,
                                summary = summary,
                                oldDetails = obj.optString("oldDetails", ""),
                                newDetails = obj.optString("newDetails", ""),
                                actorName = obj.optString("actorName", ""),
                                actorEmail = actorEmail,
                                actorRole = obj.optString("actorRole", ""),
                                userEmail = obj.optString("userEmail", ""),
                                timestamp = ts
                            )
                        )
                        existingAuditKeys.add(dedupKey)
                    }
                }
            }

            true
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Failed to parse backup JSON", e)
            false
        }
    }

    // --- Firebase Cloud & Google Drive REST Communications ---

    private fun getFirebaseAuthToken(): String? {
        val cachedToken = getSecretPref("firebase_auth_token").ifBlank { null }
        val tokenExpiry = prefs.getLong("firebase_auth_token_expiry", 0L)
        if (!cachedToken.isNullOrBlank() && System.currentTimeMillis() < tokenExpiry) {
            return cachedToken
        }
        try {
            val encodedApiKey = SecurityHelper.urlEncode(getIdentityToolkitApiKey())
            val url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$encodedApiKey"
            val bodyJson = JSONObject().apply {
                put("returnSecureToken", true)
            }.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url(url).post(bodyJson).build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val resStr = response.body?.string() ?: ""
                    val json = JSONObject(resStr)
                    val token = json.optString("idToken", "")
                    val expiresIn = json.optString("expiresIn", "3600").toLongOrNull() ?: 3600L
                    if (token.isNotBlank()) {
                        putSecretPref("firebase_auth_token", token)
                        prefs.edit()
                            .putLong("firebase_auth_token_expiry", System.currentTimeMillis() + (expiresIn - 300) * 1000)
                            .apply()
                        return token
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Failed to fetch firebase auth token", e)
        }
        return null
    }

    private fun calculateJsonDataScore(jsonString: String): Int {
        return try {
            val root = JSONObject(jsonString)
            var score = 0
            if (root.has("businesses")) {
                val arr = root.getJSONArray("businesses")
                score += arr.length() * 10
                for (i in 0 until arr.length()) {
                    val bName = arr.getJSONObject(i).optString("name", "")
                    if (bName.isNotBlank() && bName != "My Business") score += 20
                }
            }
            if (root.has("books")) score += root.getJSONArray("books").length() * 5
            if (root.has("transactions")) score += root.getJSONArray("transactions").length() * 15
            if (root.has("parties")) score += root.getJSONArray("parties").length() * 10
            if (root.has("party_transactions")) score += root.getJSONArray("party_transactions").length() * 10
            if (root.has("team_members")) score += root.getJSONArray("team_members").length() * 10
            score
        } catch (e: Exception) {
            0
        }
    }

    private fun calculateScoreFromCounts(bizCount: Int, booksCount: Int, txCount: Int, partiesCount: Int): Int {
        return bizCount * 10 + booksCount * 5 + txCount * 15 + partiesCount * 10
    }

    // --- Tombstone & Restoration Tracking (Timestamped, Account-Scoped & Cloud-Synced) ---

    private fun getTombstoneScopeKey(): String {
        val clean = getEmail().trim().lowercase().ifBlank { "default" }
        return clean.replace(Regex("[^a-z0-9_]"), "_")
    }

    private fun readTombstoneMap(prefKey: String): MutableMap<String, Long> {
        val result = mutableMapOf<String, Long>()
        val raw = prefs.getString(prefKey, "") ?: ""
        if (raw.isNotBlank()) {
            try {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    result[k] = obj.optLong(k, System.currentTimeMillis())
                }
            } catch (_: Exception) { }
        }
        return result
    }

    private fun writeTombstoneMap(prefKey: String, map: Map<String, Long>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(prefKey, obj.toString()).commit()
    }

    private fun readTxTombstoneMap(scope: String): MutableMap<String, Long> {
        val map = readTombstoneMap("tombstone_tx_map_$scope")
        val legacyScoped = prefs.getStringSet("tombstone_tx_ts_$scope", emptySet()) ?: emptySet()
        val legacyGlobal = prefs.getStringSet("tombstone_tx_timestamps", emptySet()) ?: emptySet()
        val restoreMap = readTombstoneMap("restored_tx_map_$scope")
        var migrated = false
        for (tsStr in legacyScoped + legacyGlobal) {
            if (tsStr.isNotBlank() && !map.containsKey(tsStr)) {
                val restoredAt = restoreMap[tsStr] ?: 0L
                if (restoredAt < 1L) {
                    map[tsStr] = 1L
                    migrated = true
                }
            }
        }
        if (migrated) writeTombstoneMap("tombstone_tx_map_$scope", map)
        return map
    }

    private fun readPtxTombstoneMap(scope: String): MutableMap<String, Long> {
        val map = readTombstoneMap("tombstone_ptx_map_$scope")
        val legacyScoped = prefs.getStringSet("tombstone_ptx_ts_$scope", emptySet()) ?: emptySet()
        val legacyGlobal = prefs.getStringSet("tombstone_ptx_timestamps", emptySet()) ?: emptySet()
        val restoreMap = readTombstoneMap("restored_ptx_map_$scope")
        var migrated = false
        for (tsStr in legacyScoped + legacyGlobal) {
            if (tsStr.isNotBlank() && !map.containsKey(tsStr)) {
                val restoredAt = restoreMap[tsStr] ?: 0L
                if (restoredAt < 1L) {
                    map[tsStr] = 1L
                    migrated = true
                }
            }
        }
        if (migrated) writeTombstoneMap("tombstone_ptx_map_$scope", map)
        return map
    }

    private fun pruneTombstonesForActiveEntities(
        businesses: List<Business>,
        books: List<Book>,
        transactions: List<Transaction>,
        parties: List<Party>,
        partyTransactions: List<PartyTransaction>
    ) {
        val scope = getTombstoneScopeKey()

        val txMap = readTxTombstoneMap(scope)
        val txRestored = readTombstoneMap("restored_tx_map_$scope")
        var txChanged = false
        transactions.forEach { tx ->
            val key = tx.timestamp.toString()
            val delAt = txMap[key] ?: 0L
            val resAt = txRestored[key] ?: 0L
            if (delAt > 0L && (!tx.isSynced || resAt >= delAt)) {
                txMap.remove(key)
                txChanged = true
            }
        }
        if (txChanged) {
            writeTombstoneMap("tombstone_tx_map_$scope", txMap)
            val legacyScoped = prefs.getStringSet("tombstone_tx_ts_$scope", emptySet())?.toMutableSet() ?: mutableSetOf()
            if (legacyScoped.retainAll(txMap.keys)) {
                prefs.edit().putStringSet("tombstone_tx_ts_$scope", legacyScoped).commit()
            }
        }

        val ptxMap = readPtxTombstoneMap(scope)
        val ptxRestored = readTombstoneMap("restored_ptx_map_$scope")
        var ptxChanged = false
        partyTransactions.forEach { ptx ->
            val key = ptx.timestamp.toString()
            val delAt = ptxMap[key] ?: 0L
            val resAt = ptxRestored[key] ?: 0L
            if (delAt > 0L && (!ptx.isSynced || resAt >= delAt)) {
                ptxMap.remove(key)
                ptxChanged = true
            }
        }
        if (ptxChanged) {
            writeTombstoneMap("tombstone_ptx_map_$scope", ptxMap)
            val legacyScoped = prefs.getStringSet("tombstone_ptx_ts_$scope", emptySet())?.toMutableSet() ?: mutableSetOf()
            if (legacyScoped.retainAll(ptxMap.keys)) {
                prefs.edit().putStringSet("tombstone_ptx_ts_$scope", legacyScoped).commit()
            }
        }

        val bizMap = readTombstoneMap("tombstone_biz_map_$scope")
        val bizRestored = readTombstoneMap("restored_biz_map_$scope")
        var bizChanged = false
        businesses.forEach { biz ->
            val key = biz.name.trim().lowercase()
            val delAt = bizMap[key] ?: 0L
            val resAt = bizRestored[key] ?: 0L
            if (delAt > 0L && (!biz.isSynced || resAt >= delAt || biz.createdAt > delAt)) {
                bizMap.remove(key)
                bizChanged = true
            }
        }
        if (bizChanged) writeTombstoneMap("tombstone_biz_map_$scope", bizMap)

        val bookMap = readTombstoneMap("tombstone_book_map_$scope")
        val bookRestored = readTombstoneMap("restored_book_map_$scope")
        var bookChanged = false
        books.forEach { bk ->
            val clean = bk.name.trim().lowercase()
            val key = "${bk.businessId}:$clean"
            val delAt = bookMap[key] ?: 0L
            val resAt = maxOf(bookRestored[key] ?: 0L, bookRestored["name:$clean"] ?: 0L)
            if (delAt > 0L && (!bk.isSynced || resAt >= delAt || bk.createdAt > delAt)) {
                bookMap.remove(key)
                bookChanged = true
            }
        }
        if (bookChanged) writeTombstoneMap("tombstone_book_map_$scope", bookMap)

        val partyMap = readTombstoneMap("tombstone_party_map_$scope")
        val partyRestored = readTombstoneMap("restored_party_map_$scope")
        var partyChanged = false
        parties.forEach { p ->
            val key = p.name.trim().lowercase()
            val delAt = partyMap[key] ?: 0L
            val resAt = partyRestored[key] ?: 0L
            if (delAt > 0L && (resAt >= delAt || p.createdAt > delAt)) {
                partyMap.remove(key)
                partyChanged = true
            }
        }
        if (partyChanged) writeTombstoneMap("tombstone_party_map_$scope", partyMap)
    }

    private fun exportTombstonesJson(): JSONObject {
        val scope = getTombstoneScopeKey()
        val obj = JSONObject()

        val bizMapObj = JSONObject()
        readTombstoneMap("tombstone_biz_map_$scope").forEach { (k, v) -> bizMapObj.put(k, v) }
        obj.put("deleted_businesses", bizMapObj)

        val bookMapObj = JSONObject()
        readTombstoneMap("tombstone_book_map_$scope").forEach { (k, v) -> bookMapObj.put(k, v) }
        obj.put("deleted_books", bookMapObj)

        val partyMapObj = JSONObject()
        readTombstoneMap("tombstone_party_map_$scope").forEach { (k, v) -> partyMapObj.put(k, v) }
        obj.put("deleted_parties", partyMapObj)

        val teamMapObj = JSONObject()
        readTombstoneMap("tombstone_team_map_$scope").forEach { (k, v) -> teamMapObj.put(k, v) }
        obj.put("deleted_team_emails", teamMapObj)

        val txMap = readTxTombstoneMap(scope)
        val txMapObj = JSONObject()
        val txArr = JSONArray()
        txMap.forEach { (k, v) ->
            txMapObj.put(k, v)
            txArr.put(k)
        }
        obj.put("deleted_transactions_map", txMapObj)
        obj.put("deleted_transactions", txArr)

        val ptxMap = readPtxTombstoneMap(scope)
        val ptxMapObj = JSONObject()
        val ptxArr = JSONArray()
        ptxMap.forEach { (k, v) ->
            ptxMapObj.put(k, v)
            ptxArr.put(k)
        }
        obj.put("deleted_party_transactions_map", ptxMapObj)
        obj.put("deleted_party_transactions", ptxArr)

        val restorationsObj = JSONObject()
        fun mapToJson(prefKey: String): JSONObject = JSONObject().apply {
            readTombstoneMap(prefKey).forEach { (k, v) -> put(k, v) }
        }
        restorationsObj.put("biz", mapToJson("restored_biz_map_$scope"))
        restorationsObj.put("book", mapToJson("restored_book_map_$scope"))
        restorationsObj.put("party", mapToJson("restored_party_map_$scope"))
        restorationsObj.put("tx", mapToJson("restored_tx_map_$scope"))
        restorationsObj.put("ptx", mapToJson("restored_ptx_map_$scope"))
        obj.put("restorations", restorationsObj)

        return obj
    }

    private fun importTombstonesJson(tObj: JSONObject, remoteDocTs: Long = 0L) {
        val scope = getTombstoneScopeKey()

        // 1. Merge restorations first so restored items beat older deletions from cloud/other devices
        val remoteRestorations = tObj.optJSONObject("restorations")
        fun mergeRestorations(jsonKey: String, restorePrefKey: String, deletePrefKey: String) {
            val localRestoreMap = readTombstoneMap(restorePrefKey)
            val remoteResObj = remoteRestorations?.optJSONObject(jsonKey)
            var restoreChanged = false
            if (remoteResObj != null) {
                val keys = remoteResObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val rTs = remoteResObj.optLong(k, 0L)
                    if (rTs > (localRestoreMap[k] ?: 0L)) {
                        localRestoreMap[k] = rTs
                        restoreChanged = true
                    }
                }
            }
            if (restoreChanged) writeTombstoneMap(restorePrefKey, localRestoreMap)

            // Prune any local delete tombstones beaten by restorations
            val deleteMap = readTombstoneMap(deletePrefKey)
            var deleteChanged = false
            localRestoreMap.forEach { (k, resAt) ->
                val delAt = deleteMap[k]
                if (delAt != null && resAt >= delAt) {
                    deleteMap.remove(k)
                    deleteChanged = true
                }
            }
            if (deleteChanged) writeTombstoneMap(deletePrefKey, deleteMap)
        }
        mergeRestorations("biz", "restored_biz_map_$scope", "tombstone_biz_map_$scope")
        mergeRestorations("book", "restored_book_map_$scope", "tombstone_book_map_$scope")
        mergeRestorations("party", "restored_party_map_$scope", "tombstone_party_map_$scope")
        mergeRestorations("tx", "restored_tx_map_$scope", "tombstone_tx_map_$scope")
        mergeRestorations("ptx", "restored_ptx_map_$scope", "tombstone_ptx_map_$scope")

        fun mergeMap(jsonKey: String, prefKey: String, restorePrefKey: String? = null) {
            val remoteObj = tObj.optJSONObject(jsonKey) ?: return
            val localMap = readTombstoneMap(prefKey)
            val restoreMap = if (restorePrefKey != null) readTombstoneMap(restorePrefKey) else emptyMap()
            var changed = false
            val keys = remoteObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val rTs = remoteObj.optLong(k, 0L)
                val restoredAt = restoreMap[k] ?: 0L
                if (rTs <= restoredAt) continue
                val lTs = localMap[k] ?: 0L
                if (rTs > lTs) {
                    localMap[k] = rTs
                    changed = true
                }
            }
            if (changed) writeTombstoneMap(prefKey, localMap)
        }
        mergeMap("deleted_businesses", "tombstone_biz_map_$scope", "restored_biz_map_$scope")
        mergeMap("deleted_books", "tombstone_book_map_$scope", "restored_book_map_$scope")
        mergeMap("deleted_parties", "tombstone_party_map_$scope", "restored_party_map_$scope")
        mergeMap("deleted_team_emails", "tombstone_team_map_$scope", null)

        // Transactions: prefer timestamped deleted_transactions_map, fallback to legacy deleted_transactions array
        val txDeleteMap = readTxTombstoneMap(scope)
        val txRestoreMap = readTombstoneMap("restored_tx_map_$scope")
        val legacyFallbackTs = if (remoteDocTs > 0L) remoteDocTs else 1L
        var txChanged = false
        tObj.optJSONObject("deleted_transactions_map")?.let { remoteMap ->
            val keys = remoteMap.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val rTs = remoteMap.optLong(k, legacyFallbackTs)
                val restoredAt = txRestoreMap[k] ?: 0L
                if (rTs > restoredAt && rTs > (txDeleteMap[k] ?: 0L)) {
                    txDeleteMap[k] = rTs
                    txChanged = true
                }
            }
        }
        tObj.optJSONArray("deleted_transactions")?.let { arr ->
            val remoteHasMap = tObj.has("deleted_transactions_map")
            for (i in 0 until arr.length()) {
                val k = arr.optString(i, "")
                if (k.isBlank()) continue
                if (remoteHasMap && tObj.optJSONObject("deleted_transactions_map")?.has(k) == true) continue
                val restoredAt = txRestoreMap[k] ?: 0L
                if (legacyFallbackTs > restoredAt && legacyFallbackTs > (txDeleteMap[k] ?: 0L)) {
                    txDeleteMap[k] = legacyFallbackTs
                    txChanged = true
                }
            }
        }
        if (txChanged) {
            writeTombstoneMap("tombstone_tx_map_$scope", txDeleteMap)
            prefs.edit().putStringSet("tombstone_tx_ts_$scope", txDeleteMap.keys.toSet()).commit()
        }

        // Party Transactions: prefer timestamped deleted_party_transactions_map, fallback to legacy array
        val ptxDeleteMap = readPtxTombstoneMap(scope)
        val ptxRestoreMap = readTombstoneMap("restored_ptx_map_$scope")
        var ptxChanged = false
        tObj.optJSONObject("deleted_party_transactions_map")?.let { remoteMap ->
            val keys = remoteMap.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val rTs = remoteMap.optLong(k, legacyFallbackTs)
                val restoredAt = ptxRestoreMap[k] ?: 0L
                if (rTs > restoredAt && rTs > (ptxDeleteMap[k] ?: 0L)) {
                    ptxDeleteMap[k] = rTs
                    ptxChanged = true
                }
            }
        }
        tObj.optJSONArray("deleted_party_transactions")?.let { arr ->
            val remoteHasMap = tObj.has("deleted_party_transactions_map")
            for (i in 0 until arr.length()) {
                val k = arr.optString(i, "")
                if (k.isBlank()) continue
                if (remoteHasMap && tObj.optJSONObject("deleted_party_transactions_map")?.has(k) == true) continue
                val restoredAt = ptxRestoreMap[k] ?: 0L
                if (legacyFallbackTs > restoredAt && legacyFallbackTs > (ptxDeleteMap[k] ?: 0L)) {
                    ptxDeleteMap[k] = legacyFallbackTs
                    ptxChanged = true
                }
            }
        }
        if (ptxChanged) {
            writeTombstoneMap("tombstone_ptx_map_$scope", ptxDeleteMap)
            prefs.edit().putStringSet("tombstone_ptx_ts_$scope", ptxDeleteMap.keys.toSet()).commit()
        }
    }

    fun recordDeletedTransaction(timestamp: Long) {
        val scope = getTombstoneScopeKey()
        val key = timestamp.toString()
        val now = System.currentTimeMillis()
        val map = readTxTombstoneMap(scope)
        map[key] = now
        writeTombstoneMap("tombstone_tx_map_$scope", map)
        val set = prefs.getStringSet("tombstone_tx_ts_$scope", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(key)
        prefs.edit().putStringSet("tombstone_tx_ts_$scope", set).commit()
        markLocalDbModified()
    }

    fun removeTransactionFromTombstones(timestamp: Long) {
        val scope = getTombstoneScopeKey()
        val key = timestamp.toString()
        val now = System.currentTimeMillis()

        val restoreMap = readTombstoneMap("restored_tx_map_$scope")
        restoreMap[key] = now
        writeTombstoneMap("restored_tx_map_$scope", restoreMap)

        val delMap = readTxTombstoneMap(scope)
        if (delMap.remove(key) != null) {
            writeTombstoneMap("tombstone_tx_map_$scope", delMap)
        }
        val set = prefs.getStringSet("tombstone_tx_ts_$scope", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.remove(key)) {
            prefs.edit().putStringSet("tombstone_tx_ts_$scope", set).commit()
        }
        val legacy = prefs.getStringSet("tombstone_tx_timestamps", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (legacy.remove(key)) {
            prefs.edit().putStringSet("tombstone_tx_timestamps", legacy).commit()
        }
    }

    fun isTransactionDeleted(timestamp: Long): Boolean {
        val scope = getTombstoneScopeKey()
        val key = timestamp.toString()
        val map = readTxTombstoneMap(scope)
        val delAt = map[key] ?: return false
        val restoreMap = readTombstoneMap("restored_tx_map_$scope")
        val restoredAt = restoreMap[key] ?: 0L
        return delAt > restoredAt
    }

    fun recordDeletedPartyTransaction(timestamp: Long) {
        val scope = getTombstoneScopeKey()
        val key = timestamp.toString()
        val now = System.currentTimeMillis()
        val map = readPtxTombstoneMap(scope)
        map[key] = now
        writeTombstoneMap("tombstone_ptx_map_$scope", map)
        val set = prefs.getStringSet("tombstone_ptx_ts_$scope", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(key)
        prefs.edit().putStringSet("tombstone_ptx_ts_$scope", set).commit()
        markLocalDbModified()
    }

    fun removePartyTransactionFromTombstones(timestamp: Long) {
        val scope = getTombstoneScopeKey()
        val key = timestamp.toString()
        val now = System.currentTimeMillis()

        val restoreMap = readTombstoneMap("restored_ptx_map_$scope")
        restoreMap[key] = now
        writeTombstoneMap("restored_ptx_map_$scope", restoreMap)

        val delMap = readPtxTombstoneMap(scope)
        if (delMap.remove(key) != null) {
            writeTombstoneMap("tombstone_ptx_map_$scope", delMap)
        }
        val set = prefs.getStringSet("tombstone_ptx_ts_$scope", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.remove(key)) {
            prefs.edit().putStringSet("tombstone_ptx_ts_$scope", set).commit()
        }
        val legacy = prefs.getStringSet("tombstone_ptx_timestamps", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (legacy.remove(key)) {
            prefs.edit().putStringSet("tombstone_ptx_timestamps", legacy).commit()
        }
    }

    fun isPartyTransactionDeleted(timestamp: Long): Boolean {
        val scope = getTombstoneScopeKey()
        val key = timestamp.toString()
        val map = readPtxTombstoneMap(scope)
        val delAt = map[key] ?: return false
        val restoreMap = readTombstoneMap("restored_ptx_map_$scope")
        val restoredAt = restoreMap[key] ?: 0L
        return delAt > restoredAt
    }

    fun recordDeletedParty(name: String) {
        val cleanName = name.trim().lowercase()
        if (cleanName.isNotBlank()) {
            val scope = getTombstoneScopeKey()
            val map = readTombstoneMap("tombstone_party_map_$scope")
            map[cleanName] = System.currentTimeMillis()
            writeTombstoneMap("tombstone_party_map_$scope", map)
            markLocalDbModified()
        }
    }

    fun removePartyFromTombstones(name: String) {
        val cleanName = name.trim().lowercase()
        val scope = getTombstoneScopeKey()
        val restoreMap = readTombstoneMap("restored_party_map_$scope")
        restoreMap[cleanName] = System.currentTimeMillis()
        writeTombstoneMap("restored_party_map_$scope", restoreMap)

        val map = readTombstoneMap("tombstone_party_map_$scope")
        if (map.remove(cleanName) != null) {
            writeTombstoneMap("tombstone_party_map_$scope", map)
        }
    }

    fun isPartyDeleted(name: String): Boolean {
        val cleanName = name.trim().lowercase()
        val scope = getTombstoneScopeKey()
        val map = readTombstoneMap("tombstone_party_map_$scope")
        val delAt = map[cleanName] ?: return false
        val restoreMap = readTombstoneMap("restored_party_map_$scope")
        val restoredAt = restoreMap[cleanName] ?: 0L
        return delAt > restoredAt
    }

    fun recordDeletedBook(bizId: Int, name: String) {
        val key = "$bizId:${name.trim().lowercase()}"
        val scope = getTombstoneScopeKey()
        val map = readTombstoneMap("tombstone_book_map_$scope")
        map[key] = System.currentTimeMillis()
        writeTombstoneMap("tombstone_book_map_$scope", map)
        markLocalDbModified()
    }

    fun removeBookFromTombstones(bizId: Int, name: String) {
        val clean = name.trim().lowercase()
        val key = "$bizId:$clean"
        val scope = getTombstoneScopeKey()
        val now = System.currentTimeMillis()

        val restoreMap = readTombstoneMap("restored_book_map_$scope")
        restoreMap[key] = now
        restoreMap["name:$clean"] = now
        writeTombstoneMap("restored_book_map_$scope", restoreMap)

        val map = readTombstoneMap("tombstone_book_map_$scope")
        if (map.remove(key) != null) {
            writeTombstoneMap("tombstone_book_map_$scope", map)
        }
    }

    fun isBookDeleted(bizId: Int, name: String): Boolean {
        val clean = name.trim().lowercase()
        val key = "$bizId:$clean"
        val scope = getTombstoneScopeKey()
        val map = readTombstoneMap("tombstone_book_map_$scope")
        val delAt = map[key] ?: return false
        val restoreMap = readTombstoneMap("restored_book_map_$scope")
        val restoredAt = maxOf(restoreMap[key] ?: 0L, restoreMap["name:$clean"] ?: 0L)
        return delAt > restoredAt
    }

    fun recordDeletedBusiness(name: String, ownerEmail: String = "") {
        val cleanName = name.trim().lowercase()
        if (cleanName.isNotBlank()) {
            val now = System.currentTimeMillis()
            val scope = getTombstoneScopeKey()
            val map = readTombstoneMap("tombstone_biz_map_$scope")
            map[cleanName] = now
            writeTombstoneMap("tombstone_biz_map_$scope", map)

            if (isOfflineBusinessOrEmail(ownerEmail, name) || getEmail().trim().lowercase() == "offline@cashbook.local") {
                val offlineMap = readTombstoneMap("tombstone_offline_biz_map")
                offlineMap[cleanName] = now
                writeTombstoneMap("tombstone_offline_biz_map", offlineMap)
            }
            markLocalDbModified()
        }
    }

    fun removeBusinessFromTombstones(name: String) {
        val cleanName = name.trim().lowercase()
        val scope = getTombstoneScopeKey()
        val now = System.currentTimeMillis()

        val restoreMap = readTombstoneMap("restored_biz_map_$scope")
        restoreMap[cleanName] = now
        writeTombstoneMap("restored_biz_map_$scope", restoreMap)

        val map = readTombstoneMap("tombstone_biz_map_$scope")
        if (map.remove(cleanName) != null) {
            writeTombstoneMap("tombstone_biz_map_$scope", map)
        }
        val offlineMap = readTombstoneMap("tombstone_offline_biz_map")
        if (offlineMap.remove(cleanName) != null) {
            writeTombstoneMap("tombstone_offline_biz_map", offlineMap)
        }
        val legacy = prefs.getStringSet("tombstone_biz_names", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (legacy.remove(cleanName)) {
            prefs.edit().putStringSet("tombstone_biz_names", legacy).commit()
        }
    }

    fun isBusinessDeleted(name: String, itemCreatedAt: Long = 0L): Boolean {
        val cleanName = name.trim().lowercase()
        val scope = getTombstoneScopeKey()
        val restoreMap = readTombstoneMap("restored_biz_map_$scope")
        val restoredAt = restoreMap[cleanName] ?: 0L

        val scopedMap = readTombstoneMap("tombstone_biz_map_$scope")
        val deletedAt = scopedMap[cleanName]
        if (deletedAt != null && deletedAt > restoredAt && (itemCreatedAt <= 0L || deletedAt >= itemCreatedAt)) {
            return true
        }
        val offlineMap = readTombstoneMap("tombstone_offline_biz_map")
        val offlineDeletedAt = offlineMap[cleanName]
        if (offlineDeletedAt != null && offlineDeletedAt > restoredAt && (itemCreatedAt <= 0L || offlineDeletedAt >= itemCreatedAt)) {
            return true
        }
        return false
    }

    fun recordDeletedTeamMember(email: String) {
        val cleanEmail = email.trim().lowercase()
        if (cleanEmail.isNotBlank()) {
            val scope = getTombstoneScopeKey()
            val map = readTombstoneMap("tombstone_team_map_$scope")
            map[cleanEmail] = System.currentTimeMillis()
            writeTombstoneMap("tombstone_team_map_$scope", map)
            markLocalDbModified()
        }
    }

    fun removeTeamMemberFromTombstones(email: String) {
        val cleanEmail = email.trim().lowercase()
        val scope = getTombstoneScopeKey()
        val map = readTombstoneMap("tombstone_team_map_$scope")
        if (map.remove(cleanEmail) != null) {
            writeTombstoneMap("tombstone_team_map_$scope", map)
        }
    }

    fun isTeamMemberDeleted(email: String): Boolean {
        val scope = getTombstoneScopeKey()
        val map = readTombstoneMap("tombstone_team_map_$scope")
        return map.containsKey(email.trim().lowercase())
    }

    fun markTeamMemberEdited(email: String) {
        val clean = email.trim().lowercase()
        if (clean.isNotBlank()) {
            prefs.edit()
                .putLong("team_member_edit_ts_${sanitizeDocKey(clean)}", System.currentTimeMillis())
                .commit()
        }
    }

    fun markLocalDbModified() {
        prefs.edit()
            .putBoolean("user_has_modified_local_db", true)
            .putLong("local_db_last_modified_ts", System.currentTimeMillis())
            .commit()
    }

    private fun extractJsonTimestamp(json: String): Long {
        return try {
            val root = JSONObject(json)
            root.optLong("timestamp", 0L)
        } catch (e: Exception) {
            0L
        }
    }

    // --- Cloud Team Invites & Shared Workspace Collaboration Engine ---

    private fun sanitizeDocKey(raw: String): String {
        return raw.trim().lowercase().replace(Regex("[^a-z0-9_]"), "_")
    }

    private fun invitePrefKey(businessName: String, invitedEmail: String): String {
        return "invite_code_${sanitizeDocKey(businessName)}_${sanitizeDocKey(invitedEmail)}"
    }

    fun getSavedInviteCode(businessName: String, invitedEmail: String): String {
        return prefs.getString(invitePrefKey(businessName, invitedEmail), "") ?: ""
    }

    fun getOrGenerateInviteCode(businessName: String, invitedEmail: String): String {
        val cleanEmail = invitedEmail.trim().lowercase()
        val key = invitePrefKey(businessName, cleanEmail)
        val existing = prefs.getString(key, "") ?: ""
        if (existing.isNotBlank()) return existing

        val prefixRaw = businessName.trim().uppercase().replace(Regex("[^A-Z0-9]"), "").take(4).ifBlank { "CB" }
        val seed = "$prefixRaw:$cleanEmail:${businessName.trim().lowercase()}".hashCode().let { kotlin.math.abs(it) }
        val alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        val suffix = buildString {
            var v = seed
            repeat(4) {
                append(alphabet[v % alphabet.length])
                v = (v / alphabet.length) + 7
            }
        }
        val code = "$prefixRaw-$suffix"
        prefs.edit().putString(key, code).apply()
        return code
    }

    private fun sharedWorkspacesPrefKey(email: String = getEmail()): String {
        val clean = email.trim().lowercase().ifBlank { "default" }
        return "shared_workspaces_${sanitizeDocKey(clean)}"
    }

    fun getSharedWorkspaces(email: String = getEmail()): List<SharedWorkspaceRef> {
        val list = mutableListOf<SharedWorkspaceRef>()
        val raw = prefs.getString(sharedWorkspacesPrefKey(email), "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ownerDocId = o.optString("ownerDocId", "")
                val bizName = o.optString("businessName", "")
                if (ownerDocId.isNotBlank() && bizName.isNotBlank()) {
                    list.add(
                        SharedWorkspaceRef(
                            ownerDocId = ownerDocId,
                            ownerEmail = o.optString("ownerEmail", ""),
                            businessName = bizName,
                            businessCreatedAt = o.optLong("businessCreatedAt", 0L),
                            role = o.optString("role", "Data Entry"),
                            inviteCode = o.optString("inviteCode", ""),
                            allowedBookNames = o.optString("allowedBookNames", ""),
                            hideBalance = o.optBoolean("hideBalance", false),
                            lockPastEntries = o.optBoolean("lockPastEntries", defaultLockPastEntriesForRole(o.optString("role", "Data Entry")))
                        )
                    )
                }
            }
        } catch (_: Exception) { }
        return list
    }

    private fun saveSharedWorkspaces(list: List<SharedWorkspaceRef>, email: String = getEmail()) {
        val arr = JSONArray()
        list.forEach { ref ->
            arr.put(JSONObject().apply {
                put("ownerDocId", ref.ownerDocId)
                put("ownerEmail", ref.ownerEmail)
                put("businessName", ref.businessName)
                put("businessCreatedAt", ref.businessCreatedAt)
                put("role", ref.role)
                put("inviteCode", ref.inviteCode)
                put("allowedBookNames", ref.allowedBookNames)
                put("hideBalance", ref.hideBalance)
                put("lockPastEntries", ref.lockPastEntries)
            })
        }
        prefs.edit().putString(sharedWorkspacesPrefKey(email), arr.toString()).apply()
    }

    fun addOrUpdateSharedWorkspace(ref: SharedWorkspaceRef, email: String = getEmail()) {
        val current = getSharedWorkspaces(email).toMutableList()
        val idx = current.indexOfFirst {
            it.ownerDocId == ref.ownerDocId &&
                (it.businessName.equals(ref.businessName, ignoreCase = true) ||
                    (ref.businessCreatedAt > 0L && it.businessCreatedAt == ref.businessCreatedAt))
        }
        if (idx >= 0) {
            current[idx] = ref
        } else {
            current.add(ref)
        }
        saveSharedWorkspaces(current, email)
    }

    fun removeSharedWorkspace(ownerEmail: String, businessName: String, email: String = getEmail()) {
        val current = getSharedWorkspaces(email).toMutableList()
        current.removeAll {
            it.ownerEmail.equals(ownerEmail, ignoreCase = true) && it.businessName.equals(businessName, ignoreCase = true)
        }
        saveSharedWorkspaces(current, email)
    }

    private fun teamInviteToJson(inv: TeamInviteRecord): JSONObject {
        return JSONObject().apply {
            put("inviteCode", inv.inviteCode)
            put("ownerEmail", inv.ownerEmail)
            put("ownerDocId", inv.ownerDocId)
            put("businessName", inv.businessName)
            put("businessCreatedAt", inv.businessCreatedAt)
            put("invitedEmail", inv.invitedEmail)
            put("invitedName", inv.invitedName)
            put("role", inv.role)
            put("status", inv.status)
            put("createdAt", inv.createdAt)
            put("allowedBookNames", inv.allowedBookNames)
            put("hideBalance", inv.hideBalance)
            put("lockPastEntries", inv.lockPastEntries)
        }
    }

    private fun jsonToTeamInvite(obj: JSONObject): TeamInviteRecord? {
        val code = obj.optString("inviteCode", "")
        val ownerDocId = obj.optString("ownerDocId", "")
        val bizName = obj.optString("businessName", "")
        if (code.isBlank() || ownerDocId.isBlank() || bizName.isBlank()) return null
        val role = obj.optString("role", "Data Entry")
        return TeamInviteRecord(
            inviteCode = code,
            ownerEmail = obj.optString("ownerEmail", ""),
            ownerDocId = ownerDocId,
            businessName = bizName,
            businessCreatedAt = obj.optLong("businessCreatedAt", 0L),
            invitedEmail = obj.optString("invitedEmail", ""),
            invitedName = obj.optString("invitedName", ""),
            role = role,
            status = obj.optString("status", "PENDING"),
            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            allowedBookNames = obj.optString("allowedBookNames", ""),
            hideBalance = obj.optBoolean("hideBalance", false),
            lockPastEntries = if (obj.has("lockPastEntries")) obj.optBoolean("lockPastEntries", false) else defaultLockPastEntriesForRole(role)
        )
    }

    private fun isSafeResourceSegment(segment: String): Boolean {
        return segment.isNotBlank() && !segment.contains('/') && !segment.contains('\\') && !segment.contains("..")
    }

    private fun patchOrPostFirestoreDoc(collection: String, docId: String, payloadJson: JSONObject, idToken: String?): Boolean {
        if (!isSafeResourceSegment(collection) || !isSafeResourceSegment(docId)) return false
        val encProjId = SecurityHelper.urlEncode(getFirebaseProjectId())
        val encApiKey = SecurityHelper.urlEncode(getFirebaseApiKey())
        val encCollection = SecurityHelper.urlEncode(collection)
        val encDocId = SecurityHelper.urlEncode(docId)
        val body = payloadJson.toString().toRequestBody("application/json".toMediaType())

        val fieldsObj = payloadJson.optJSONObject("fields")
        val maskParams = buildString {
            if (fieldsObj != null) {
                val keys = fieldsObj.keys()
                while (keys.hasNext()) {
                    append("updateMask.fieldPaths=${SecurityHelper.urlEncode(keys.next())}&")
                }
            }
        }
        val patchUrl = "https://firestore.googleapis.com/v1/projects/$encProjId/databases/(default)/documents/$encCollection/$encDocId?${maskParams}key=$encApiKey"
        val patchBuilder = Request.Builder().url(patchUrl)
        if (!idToken.isNullOrBlank()) patchBuilder.addHeader("Authorization", "Bearer $idToken")

        try {
            client.newCall(patchBuilder.patch(body).build()).execute().use { res ->
                if (res.isSuccessful) return true
                if (res.code == 404) {
                    val postUrl = "https://firestore.googleapis.com/v1/projects/$encProjId/databases/(default)/documents/$encCollection?documentId=$encDocId&key=$encApiKey"
                    val postBuilder = Request.Builder().url(postUrl)
                    if (!idToken.isNullOrBlank()) postBuilder.addHeader("Authorization", "Bearer $idToken")
                    client.newCall(postBuilder.post(body).build()).execute().use { postRes ->
                        return postRes.isSuccessful
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Firestore write error for $collection/$docId", e)
        }
        return false
    }

    private fun fetchFirestoreFields(collection: String, docId: String, idToken: String?): JSONObject? {
        if (!isSafeResourceSegment(collection) || !isSafeResourceSegment(docId)) return null
        val encProjId = SecurityHelper.urlEncode(getFirebaseProjectId())
        val encApiKey = SecurityHelper.urlEncode(getFirebaseApiKey())
        val encCollection = SecurityHelper.urlEncode(collection)
        val encDocId = SecurityHelper.urlEncode(docId)
        val url = "https://firestore.googleapis.com/v1/projects/$encProjId/databases/(default)/documents/$encCollection/$encDocId?key=$encApiKey"
        val reqBuilder = Request.Builder().url(url)
        if (!idToken.isNullOrBlank()) reqBuilder.addHeader("Authorization", "Bearer $idToken")
        return try {
            client.newCall(reqBuilder.get().build()).execute().use { res ->
                if (res.isSuccessful) {
                    val bodyStr = res.body?.string() ?: ""
                    if (bodyStr.isNotBlank()) JSONObject(bodyStr).optJSONObject("fields") else null
                } else null
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Firestore read error for $collection/$docId", e)
            null
        }
    }

    suspend fun publishTeamInviteCloud(
        business: Business,
        member: TeamMember,
        dao: LedgerDao
    ): Pair<TeamInviteRecord, Boolean> = withContext(Dispatchers.IO) {
        val ownerEmail = business.userEmail.trim().lowercase().ifBlank { getEmail().trim().lowercase() }
        val ownerDocId = "cashbook_" + sanitizeDocKey(ownerEmail)
        val invitedEmail = member.email.trim().lowercase()
        val code = getOrGenerateInviteCode(business.name, invitedEmail.ifBlank { member.name })
        val effectiveAllowedBooks = if (isRoleFullBusinessAccess(member.role)) "" else member.allowedBookNames
        val effectiveHideBalance = member.hideBalance && canRoleHideBalance(member.role)
        val effectiveLockPast = member.lockPastEntries && canRoleLockPastEntries(member.role)
        val invite = TeamInviteRecord(
            inviteCode = code,
            ownerEmail = ownerEmail,
            ownerDocId = ownerDocId,
            businessName = business.name,
            businessCreatedAt = business.createdAt,
            invitedEmail = invitedEmail,
            invitedName = member.name.trim(),
            role = member.role,
            status = "PENDING",
            createdAt = System.currentTimeMillis(),
            allowedBookNames = effectiveAllowedBooks,
            hideBalance = effectiveHideBalance,
            lockPastEntries = effectiveLockPast
        )

        if (!isRealCloudAccount()) {
            return@withContext Pair(invite, false)
        }

        // First push owner's latest business snapshot so the shared business is immediately downloadable
        try {
            syncWithCloud(dao)
        } catch (_: Exception) { }

        val idToken = getFirebaseAuthToken()
        val codeDocKey = code.trim().uppercase().replace(Regex("[^A-Z0-9_-]"), "_")
        val inviteJsonStr = teamInviteToJson(invite).toString()
        val invitePayload = buildFirestoreFields(
            "inviteCode" to invite.inviteCode,
            "ownerEmail" to invite.ownerEmail,
            "ownerDocId" to invite.ownerDocId,
            "businessName" to invite.businessName,
            "businessCreatedAt" to invite.businessCreatedAt,
            "invitedEmail" to invite.invitedEmail,
            "invitedName" to invite.invitedName,
            "role" to invite.role,
            "status" to invite.status,
            "createdAt" to invite.createdAt,
            "allowedBookNames" to invite.allowedBookNames,
            "hideBalance" to invite.hideBalance,
            "lockPastEntries" to invite.lockPastEntries,
            "inviteJson" to inviteJsonStr
        )

        val savedDirect = patchOrPostFirestoreDoc("team_invites", codeDocKey, invitePayload, idToken)
        val savedMirror = patchOrPostFirestoreDoc("cashbooks", "invite_$codeDocKey", invitePayload, idToken)

        var savedUserIdx = false
        if (invitedEmail.contains("@")) {
            val emailKey = sanitizeDocKey(invitedEmail)
            val existingInvites = fetchInvitesForEmailCloud(invitedEmail).toMutableList()
            existingInvites.removeAll {
                it.ownerDocId == invite.ownerDocId && it.businessName.equals(invite.businessName, ignoreCase = true)
            }
            existingInvites.add(invite)
            val arr = JSONArray()
            existingInvites.forEach { arr.put(teamInviteToJson(it)) }
            val userInvPayload = buildFirestoreFields(
                "invitedEmail" to invitedEmail,
                "invitesJson" to arr.toString(),
                "updatedAt" to System.currentTimeMillis()
            )
            val a = patchOrPostFirestoreDoc("user_invites", emailKey, userInvPayload, idToken)
            val b = patchOrPostFirestoreDoc("cashbooks", "userinvites_$emailKey", userInvPayload, idToken)
            savedUserIdx = a || b
        }

        Pair(invite, savedDirect || savedMirror || savedUserIdx)
    }

    suspend fun revokeTeamInviteCloud(business: Business, invitedEmail: String) = withContext(Dispatchers.IO) {
        if (!isRealCloudAccount()) return@withContext
        val cleanInvited = invitedEmail.trim().lowercase()
        val ownerEmail = business.userEmail.trim().lowercase().ifBlank { getEmail().trim().lowercase() }
        val ownerDocId = "cashbook_" + sanitizeDocKey(ownerEmail)
        val code = getSavedInviteCode(business.name, cleanInvited)
        val idToken = getFirebaseAuthToken()

        if (code.isNotBlank()) {
            val codeDocKey = code.trim().uppercase().replace(Regex("[^A-Z0-9_-]"), "_")
            val revokedPayload = buildFirestoreFields(
                "inviteCode" to code,
                "status" to "REVOKED",
                "inviteJson" to JSONObject().apply {
                    put("inviteCode", code)
                    put("ownerEmail", ownerEmail)
                    put("ownerDocId", ownerDocId)
                    put("businessName", business.name)
                    put("invitedEmail", cleanInvited)
                    put("status", "REVOKED")
                }.toString()
            )
            patchOrPostFirestoreDoc("team_invites", codeDocKey, revokedPayload, idToken)
            patchOrPostFirestoreDoc("cashbooks", "invite_$codeDocKey", revokedPayload, idToken)
            prefs.edit().remove(invitePrefKey(business.name, cleanInvited)).apply()
        }

        if (cleanInvited.contains("@")) {
            val emailKey = sanitizeDocKey(cleanInvited)
            val existingInvites = fetchInvitesForEmailCloud(cleanInvited).toMutableList()
            existingInvites.removeAll {
                it.ownerDocId == ownerDocId && it.businessName.equals(business.name, ignoreCase = true)
            }
            val arr = JSONArray()
            existingInvites.forEach { arr.put(teamInviteToJson(it)) }
            val userInvPayload = buildFirestoreFields(
                "invitedEmail" to cleanInvited,
                "invitesJson" to arr.toString(),
                "updatedAt" to System.currentTimeMillis()
            )
            patchOrPostFirestoreDoc("user_invites", emailKey, userInvPayload, idToken)
            patchOrPostFirestoreDoc("cashbooks", "userinvites_$emailKey", userInvPayload, idToken)
        }
    }

    suspend fun lookupInviteByCodeCloud(rawCode: String): TeamInviteRecord? = withContext(Dispatchers.IO) {
        val codeDocKey = rawCode.trim().uppercase().replace(Regex("[^A-Z0-9_-]"), "_")
        if (codeDocKey.length < 3) return@withContext null
        val idToken = getFirebaseAuthToken()

        val fields = fetchFirestoreFields("team_invites", codeDocKey, idToken)
            ?: fetchFirestoreFields("cashbooks", "invite_$codeDocKey", idToken)
            ?: return@withContext null

        val status = fields.optJSONObject("status")?.optString("stringValue", "PENDING") ?: "PENDING"
        if (status.equals("REVOKED", ignoreCase = true)) return@withContext null

        val rawJson = fields.optJSONObject("inviteJson")?.optString("stringValue", "") ?: ""
        if (rawJson.isNotBlank()) {
            try {
                val parsed = jsonToTeamInvite(JSONObject(rawJson))
                if (parsed != null && !parsed.status.equals("REVOKED", ignoreCase = true)) return@withContext parsed
            } catch (_: Exception) { }
        }

        val code = fields.optJSONObject("inviteCode")?.optString("stringValue", "") ?: codeDocKey
        val ownerEmail = fields.optJSONObject("ownerEmail")?.optString("stringValue", "") ?: ""
        val ownerDocId = fields.optJSONObject("ownerDocId")?.optString("stringValue", "") ?: ""
        val businessName = fields.optJSONObject("businessName")?.optString("stringValue", "") ?: ""
        if (ownerDocId.isBlank() || businessName.isBlank()) return@withContext null

        TeamInviteRecord(
            inviteCode = code,
            ownerEmail = ownerEmail,
            ownerDocId = ownerDocId,
            businessName = businessName,
            businessCreatedAt = fields.optJSONObject("businessCreatedAt")?.optString("integerValue", "0")?.toLongOrNull() ?: 0L,
            invitedEmail = fields.optJSONObject("invitedEmail")?.optString("stringValue", "") ?: "",
            invitedName = fields.optJSONObject("invitedName")?.optString("stringValue", "") ?: "",
            role = fields.optJSONObject("role")?.optString("stringValue", "Data Entry") ?: "Data Entry",
            status = status,
            createdAt = fields.optJSONObject("createdAt")?.optString("integerValue", "0")?.toLongOrNull() ?: System.currentTimeMillis(),
            allowedBookNames = fields.optJSONObject("allowedBookNames")?.optString("stringValue", "") ?: "",
            hideBalance = fields.optJSONObject("hideBalance")?.optBoolean("booleanValue", false) ?: false,
            lockPastEntries = fields.optJSONObject("lockPastEntries")?.optBoolean("booleanValue", false)
                ?: defaultLockPastEntriesForRole(fields.optJSONObject("role")?.optString("stringValue", "Data Entry"))
        )
    }

    suspend fun fetchInvitesForEmailCloud(email: String): List<TeamInviteRecord> = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim().lowercase()
        if (!cleanEmail.contains("@")) return@withContext emptyList()
        val emailKey = sanitizeDocKey(cleanEmail)
        val idToken = getFirebaseAuthToken()

        val fields = fetchFirestoreFields("user_invites", emailKey, idToken)
            ?: fetchFirestoreFields("cashbooks", "userinvites_$emailKey", idToken)
            ?: return@withContext emptyList()

        val rawArr = fields.optJSONObject("invitesJson")?.optString("stringValue", "[]") ?: "[]"
        val result = mutableListOf<TeamInviteRecord>()
        try {
            val arr = JSONArray(rawArr)
            for (i in 0 until arr.length()) {
                val inv = jsonToTeamInvite(arr.getJSONObject(i))
                if (inv != null && !inv.status.equals("REVOKED", ignoreCase = true)) {
                    result.add(inv)
                }
            }
        } catch (_: Exception) { }
        result
    }

    suspend fun redeemInviteCodeCloud(
        rawCode: String,
        acceptorEmail: String,
        dao: LedgerDao
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanAcceptor = acceptorEmail.trim().lowercase()
        val invite = lookupInviteByCodeCloud(rawCode)
            ?: return@withContext Pair(false, "Invite code '${rawCode.trim().uppercase()}' not found or has been revoked. Ask the business owner to re-send the invite.")

        if (invite.ownerEmail.equals(cleanAcceptor, ignoreCase = true)) {
            return@withContext Pair(false, "You are already the owner of '${invite.businessName}'.")
        }

        if (invite.invitedEmail.isNotBlank() && cleanAcceptor.isNotBlank() && !invite.invitedEmail.equals(cleanAcceptor, ignoreCase = true)) {
            return@withContext Pair(false, "This invite was issued for '${invite.invitedEmail}'. Please Sign In or Sign Up with '${invite.invitedEmail}' to join '${invite.businessName}'.")
        }

        removeBusinessFromTombstones(invite.businessName)
        val ref = SharedWorkspaceRef(
            ownerDocId = invite.ownerDocId,
            ownerEmail = invite.ownerEmail,
            businessName = invite.businessName,
            businessCreatedAt = invite.businessCreatedAt,
            role = invite.role,
            inviteCode = invite.inviteCode,
            allowedBookNames = invite.allowedBookNames,
            hideBalance = invite.hideBalance && canRoleHideBalance(invite.role),
            lockPastEntries = invite.lockPastEntries && canRoleLockPastEntries(invite.role)
        )
        addOrUpdateSharedWorkspace(ref, cleanAcceptor.ifBlank { getEmail() })

        val idToken = getFirebaseAuthToken()
        val acceptedInvite = invite.copy(status = "ACCEPTED")
        val codeDocKey = invite.inviteCode.trim().uppercase().replace(Regex("[^A-Z0-9_-]"), "_")
        val acceptedPayload = buildFirestoreFields(
            "inviteCode" to acceptedInvite.inviteCode,
            "ownerEmail" to acceptedInvite.ownerEmail,
            "ownerDocId" to acceptedInvite.ownerDocId,
            "businessName" to acceptedInvite.businessName,
            "businessCreatedAt" to acceptedInvite.businessCreatedAt,
            "invitedEmail" to acceptedInvite.invitedEmail,
            "invitedName" to acceptedInvite.invitedName,
            "role" to acceptedInvite.role,
            "status" to "ACCEPTED",
            "createdAt" to acceptedInvite.createdAt,
            "allowedBookNames" to acceptedInvite.allowedBookNames,
            "hideBalance" to acceptedInvite.hideBalance,
            "lockPastEntries" to acceptedInvite.lockPastEntries,
            "inviteJson" to teamInviteToJson(acceptedInvite).toString()
        )
        patchOrPostFirestoreDoc("team_invites", codeDocKey, acceptedPayload, idToken)
        patchOrPostFirestoreDoc("cashbooks", "invite_$codeDocKey", acceptedPayload, idToken)

        val pulled = syncSingleSharedWorkspace(ref, cleanAcceptor, dao, idToken)
        if (pulled) {
            Pair(true, "Joined '${invite.businessName}' as ${invite.role}!")
        } else {
            Pair(false, "Invite verified, but owner's cloud data is not synced yet. Ask the owner to tap 'Verify & Sync Cloud' and retry.")
        }
    }

    private suspend fun syncSingleSharedWorkspace(
        ref: SharedWorkspaceRef,
        sessionEmail: String,
        dao: LedgerDao,
        idToken: String?
    ): Boolean {
        val ownerFields = fetchFirestoreFields("cashbooks", ref.ownerDocId, idToken) ?: return false
        val ownerJsonStr = ownerFields.optJSONObject("dataJson")?.optString("stringValue", "") ?: ""
        if (ownerJsonStr.isBlank()) return false

        val ownerRoot = try { JSONObject(ownerJsonStr) } catch (_: Exception) { return false }
        val ownerBizArr = ownerRoot.optJSONArray("businesses") ?: return false

        // Find the specific shared business in the owner's doc
        var sharedBizObj: JSONObject? = null
        for (i in 0 until ownerBizArr.length()) {
            val b = ownerBizArr.getJSONObject(i)
            val bName = b.optString("name", "")
            val bCreated = b.optLong("createdAt", 0L)
            if (bName.equals(ref.businessName, ignoreCase = true) || (ref.businessCreatedAt > 0L && bCreated == ref.businessCreatedAt)) {
                sharedBizObj = b
                break
            }
        }

        // Verify business still exists and teammate is still on team roster
        if (sharedBizObj == null) {
            val localMatch = dao.getAllBusinessesList().find {
                it.name.equals(ref.businessName, ignoreCase = true) && it.userEmail.equals(ref.ownerEmail, ignoreCase = true)
            }
            if (localMatch != null) {
                dao.deleteBooksForBusiness(localMatch.id)
                dao.deleteTeamMembersForBusiness(localMatch.id)
                dao.deleteBusiness(localMatch)
            }
            removeSharedWorkspace(ref.ownerEmail, ref.businessName, sessionEmail)
            return false
        }

        val remoteBizOldId = sharedBizObj.getInt("id")
        val remoteBizName = sharedBizObj.getString("name")
        val ownerTeamArr = ownerRoot.optJSONArray("team_members") ?: JSONArray()
        val scopedTeamArr = JSONArray()
        var activeRoleFromOwner: String? = null
        var activeAllowedBooksFromOwner = ref.allowedBookNames
        var activeHideBalanceFromOwner = ref.hideBalance
        var activeLockPastFromOwner = ref.lockPastEntries
        for (i in 0 until ownerTeamArr.length()) {
            val tm = ownerTeamArr.getJSONObject(i)
            if (tm.optInt("businessId", -1) == remoteBizOldId) {
                scopedTeamArr.put(tm)
                if (tm.optString("email", "").trim().equals(sessionEmail, ignoreCase = true)) {
                    activeRoleFromOwner = tm.optString("role", ref.role)
                    activeAllowedBooksFromOwner = tm.optString("allowedBookNames", "")
                    activeHideBalanceFromOwner = tm.optBoolean("hideBalance", false)
                    activeLockPastFromOwner = if (tm.has("lockPastEntries")) {
                        tm.optBoolean("lockPastEntries", false)
                    } else {
                        defaultLockPastEntriesForRole(activeRoleFromOwner)
                    }
                }
            }
        }

        if (activeRoleFromOwner == null) {
            // Owner removed this team member
            val localMatch = dao.getAllBusinessesList().find {
                it.name.equals(remoteBizName, ignoreCase = true) && it.userEmail.equals(ref.ownerEmail, ignoreCase = true)
            }
            if (localMatch != null) {
                dao.deleteBooksForBusiness(localMatch.id)
                dao.deleteTeamMembersForBusiness(localMatch.id)
                dao.deleteBusiness(localMatch)
            }
            removeSharedWorkspace(ref.ownerEmail, ref.businessName, sessionEmail)
            return false
        }

        val effectiveAllowedBooks = if (isRoleFullBusinessAccess(activeRoleFromOwner)) "" else activeAllowedBooksFromOwner
        val effectiveHideBalance = activeHideBalanceFromOwner && canRoleHideBalance(activeRoleFromOwner)
        val effectiveLockPastEntries = activeLockPastFromOwner && canRoleLockPastEntries(activeRoleFromOwner)
        if (activeRoleFromOwner != ref.role || remoteBizName != ref.businessName || effectiveAllowedBooks != ref.allowedBookNames || effectiveHideBalance != ref.hideBalance || effectiveLockPastEntries != ref.lockPastEntries) {
            addOrUpdateSharedWorkspace(
                ref.copy(
                    role = activeRoleFromOwner,
                    businessName = remoteBizName,
                    allowedBookNames = effectiveAllowedBooks,
                    hideBalance = effectiveHideBalance,
                    lockPastEntries = effectiveLockPastEntries
                ),
                sessionEmail
            )
        }

        // Import owner tombstones & restorations for deleted/restored transactions cleanly
        val scopeKey = getTombstoneScopeKey()
        val ownerTombstones = ownerRoot.optJSONObject("tombstones")
        val ownerDocTimestamp = ownerRoot.optLong("timestamp", 1L).let { if (it > 0L) it else 1L }
        val localRestoredTxMap = readTombstoneMap("restored_tx_map_$scopeKey")
        ownerTombstones?.optJSONObject("restorations")?.optJSONObject("tx")?.let { rObj ->
            val keys = rObj.keys()
            var changed = false
            while (keys.hasNext()) {
                val k = keys.next()
                val rTs = rObj.optLong(k, 0L)
                if (rTs > (localRestoredTxMap[k] ?: 0L)) {
                    localRestoredTxMap[k] = rTs
                    changed = true
                }
            }
            if (changed) writeTombstoneMap("restored_tx_map_$scopeKey", localRestoredTxMap)
        }

        val ownerDeletedTxMap = mutableMapOf<String, Long>()
        ownerTombstones?.optJSONObject("deleted_transactions_map")?.let { mObj ->
            val keys = mObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val dTs = mObj.optLong(k, ownerDocTimestamp)
                if (dTs > (localRestoredTxMap[k] ?: 0L)) {
                    ownerDeletedTxMap[k] = dTs
                }
            }
        }
        ownerTombstones?.optJSONArray("deleted_transactions")?.let { arr ->
            val hasMap = ownerTombstones.has("deleted_transactions_map")
            for (i in 0 until arr.length()) {
                val k = arr.optString(i, "")
                if (k.isBlank()) continue
                if (hasMap && ownerTombstones.optJSONObject("deleted_transactions_map")?.has(k) == true) continue
                if (ownerDocTimestamp > (localRestoredTxMap[k] ?: 0L)) {
                    ownerDeletedTxMap[k] = maxOf(ownerDeletedTxMap[k] ?: 0L, ownerDocTimestamp)
                }
            }
        }
        val ownerDeletedTxTs = ownerDeletedTxMap.keys

        val ownerBooksArr = ownerRoot.optJSONArray("books") ?: JSONArray()
        val ownerTxArr = ownerRoot.optJSONArray("transactions") ?: JSONArray()

        val remoteSharedBookOldIds = mutableSetOf<Int>()
        val remoteSharedBookNames = mutableSetOf<String>()
        val ownerBookOldIdToName = mutableMapOf<Int, String>()
        var maxRemoteBookId = 0
        for (i in 0 until ownerBooksArr.length()) {
            val bk = ownerBooksArr.getJSONObject(i)
            val id = bk.getInt("id")
            if (id > maxRemoteBookId) maxRemoteBookId = id
            if (bk.optInt("businessId", -1) == remoteBizOldId) {
                val bName = bk.getString("name")
                if (isBookAllowedForMember(bName, effectiveAllowedBooks, activeRoleFromOwner)) {
                    remoteSharedBookOldIds.add(id)
                    remoteSharedBookNames.add(bName.trim().lowercase())
                    ownerBookOldIdToName[id] = bName.trim().lowercase()
                }
            }
        }

        // 1. PULL: Ensure local Room DB has ONLY the permitted shared Books & Transactions, plus Business and TeamMembers
        val remoteBizCreatedAt = sharedBizObj.optLong("createdAt", 0L)
        var localBiz = dao.getAllBusinessesList().find {
            it.userEmail.equals(ref.ownerEmail, ignoreCase = true) &&
                (it.name.equals(remoteBizName, ignoreCase = true) ||
                    it.name.equals(ref.businessName, ignoreCase = true) ||
                    (remoteBizCreatedAt > 0L && it.createdAt == remoteBizCreatedAt))
        }
        val localBizId = if (localBiz != null) {
            if (!localBiz.isSynced || !localBiz.name.equals(remoteBizName, ignoreCase = true)) {
                localBiz = localBiz.copy(
                    name = if (localBiz.isSynced) remoteBizName else localBiz.name,
                    isSynced = true
                )
                dao.updateBusiness(localBiz)
            }
            localBiz.id
        } else {
            val created = Business(
                id = 0,
                name = remoteBizName,
                userEmail = ref.ownerEmail.trim().lowercase(),
                createdAt = sharedBizObj.optLong("createdAt", System.currentTimeMillis()),
                isSynced = true
            )
            dao.insertBusiness(created).toInt()
        }

        val existingLocalBooks = dao.getAllBooksList().filter { it.businessId == localBizId }.toMutableList()
        val bookOldToLocalId = mutableMapOf<Int, Int>()
        data class SharedRemoteBook(val oldBookId: Int, val name: String, val phone: String, val createdAt: Long)
        val sharedRemoteBooks = mutableListOf<SharedRemoteBook>()
        for (i in 0 until ownerBooksArr.length()) {
            val bkObj = ownerBooksArr.getJSONObject(i)
            if (bkObj.optInt("businessId", -1) != remoteBizOldId) continue
            val oldBookId = bkObj.getInt("id")
            if (!remoteSharedBookOldIds.contains(oldBookId)) continue
            sharedRemoteBooks.add(
                SharedRemoteBook(
                    oldBookId = oldBookId,
                    name = bkObj.getString("name"),
                    phone = bkObj.optString("phone", ""),
                    createdAt = bkObj.optLong("createdAt", System.currentTimeMillis())
                )
            )
        }
        val matchedSharedBookIndices = mutableSetOf<Int>()
        sharedRemoteBooks.forEachIndexed { idx, sb ->
            val matched = existingLocalBooks.find { it.name.equals(sb.name, ignoreCase = true) && !bookOldToLocalId.containsValue(it.id) }
                ?: existingLocalBooks.find { it.name.equals(sb.name, ignoreCase = true) }
            if (matched != null) {
                matchedSharedBookIndices.add(idx)
                bookOldToLocalId[sb.oldBookId] = matched.id
                if (matched.isSynced && (!matched.name.equals(sb.name, ignoreCase = true) || matched.phone != sb.phone)) {
                    val upd = matched.copy(name = sb.name, phone = sb.phone, isSynced = true)
                    dao.updateBook(upd)
                    val listIdx = existingLocalBooks.indexOfFirst { it.id == matched.id }
                    if (listIdx >= 0) existingLocalBooks[listIdx] = upd
                }
            }
        }
        sharedRemoteBooks.forEachIndexed { idx, sb ->
            if (idx in matchedSharedBookIndices) return@forEachIndexed
            val matchedByCreatedAt = if (sb.createdAt > 0L) {
                existingLocalBooks.find { it.createdAt == sb.createdAt && !bookOldToLocalId.containsValue(it.id) }
            } else null
            if (matchedByCreatedAt != null) {
                bookOldToLocalId[sb.oldBookId] = matchedByCreatedAt.id
                if (matchedByCreatedAt.isSynced && (!matchedByCreatedAt.name.equals(sb.name, ignoreCase = true) || matchedByCreatedAt.phone != sb.phone)) {
                    val upd = matchedByCreatedAt.copy(name = sb.name, phone = sb.phone, isSynced = true)
                    dao.updateBook(upd)
                    val listIdx = existingLocalBooks.indexOfFirst { it.id == matchedByCreatedAt.id }
                    if (listIdx >= 0) existingLocalBooks[listIdx] = upd
                }
            } else {
                val nb = Book(0, localBizId, sb.name, sb.phone, sb.createdAt, true)
                val newId = dao.insertBook(nb).toInt()
                bookOldToLocalId[sb.oldBookId] = newId
                existingLocalBooks.add(nb.copy(id = newId))
            }
        }

        // Remove synced local books under this shared biz that owner deleted remotely
        existingLocalBooks.filter { it.isSynced && !bookOldToLocalId.containsValue(it.id) && !remoteSharedBookNames.contains(it.name.trim().lowercase()) }
            .forEach { delBk ->
                dao.deleteBook(delBk)
                existingLocalBooks.remove(delBk)
            }

        val localBookIds = existingLocalBooks.map { it.id }.toSet()
        val existingLocalTxs = dao.getAllTransactionsList().filter { it.bookId in localBookIds }.toMutableList()
        val remoteTxTsSet = mutableSetOf<Long>()

        for (i in 0 until ownerTxArr.length()) {
            val txObj = ownerTxArr.getJSONObject(i)
            val oldBookId = txObj.getInt("bookId")
            if (oldBookId !in remoteSharedBookOldIds) continue
            val mappedBookId = bookOldToLocalId[oldBookId] ?: continue
            val ts = txObj.getLong("timestamp")
            if (ownerDeletedTxTs.contains(ts.toString())) continue
            remoteTxTsSet.add(ts)

            val amount = txObj.getDouble("amount")
            val type = txObj.getString("type")
            val category = txObj.getString("category")
            val paymentMethod = txObj.getString("paymentMethod")
            val remarks = txObj.getString("remarks")
            val receiptUri = if (txObj.has("receiptUri")) txObj.optString("receiptUri", null) else null
            val addedByName = txObj.optString("addedByName", "")
            val addedByEmail = txObj.optString("addedByEmail", "")

            val matched = existingLocalTxs.find { it.timestamp == ts && it.bookId == mappedBookId }
            if (matched != null) {
                // Preserve collaborator's pending allowed edit so Step 2 (PUSH) uploads it instead of reverting it!
                if (!matched.isSynced && canModifyTransactionByRoleAndLock(activeRoleFromOwner, "edit_transaction", matched.timestamp, effectiveLockPastEntries)) {
                    continue
                }
                val effAddedName = addedByName.ifBlank { matched.addedByName }
                val effAddedEmail = addedByEmail.ifBlank { matched.addedByEmail }
                if (matched.amount != amount || matched.type != type || matched.category != category ||
                    matched.paymentMethod != paymentMethod || matched.remarks != remarks || !matched.isSynced ||
                    matched.addedByName != effAddedName || matched.addedByEmail != effAddedEmail) {
                    val upd = matched.copy(
                        amount = amount,
                        type = type,
                        category = category,
                        paymentMethod = paymentMethod,
                        remarks = remarks,
                        receiptUri = receiptUri,
                        isSynced = true,
                        addedByName = effAddedName,
                        addedByEmail = effAddedEmail
                    )
                    dao.updateTransaction(upd)
                    val idx = existingLocalTxs.indexOfFirst { it.id == matched.id }
                    if (idx >= 0) existingLocalTxs[idx] = upd
                }
            } else {
                val ntx = Transaction(0, mappedBookId, amount, type, category, paymentMethod, remarks, ts, true, receiptUri, addedByName, addedByEmail)
                val newId = dao.insertTransaction(ntx).toInt()
                existingLocalTxs.add(ntx.copy(id = newId))
            }
        }

        // Remove previously-synced local transactions deleted by the owner
        existingLocalTxs.filter { it.isSynced && !remoteTxTsSet.contains(it.timestamp) }
            .forEach { delTx ->
                dao.deleteTransaction(delTx)
                existingLocalTxs.remove(delTx)
            }

        // Sync Team Members list for this shared business
        val existingLocalTeam = dao.getAllTeamMembersList().filter { it.businessId == localBizId }.toMutableList()
        val remoteTmEmails = mutableSetOf<String>()
        for (i in 0 until scopedTeamArr.length()) {
            val tmObj = scopedTeamArr.getJSONObject(i)
            val tmEmail = tmObj.optString("email", "")
            val tmName = tmObj.optString("name", "")
            val tmPhone = tmObj.optString("phone", "")
            val tmRole = tmObj.optString("role", "Data Entry")
            val tmCreatedAt = tmObj.optLong("createdAt", System.currentTimeMillis())
            val tmAllowedBooks = tmObj.optString("allowedBookNames", "")
            val tmHideBalance = tmObj.optBoolean("hideBalance", false) && canRoleHideBalance(tmRole)
            val tmLockPast = (if (tmObj.has("lockPastEntries")) tmObj.optBoolean("lockPastEntries", false) else defaultLockPastEntriesForRole(tmRole)) && canRoleLockPastEntries(tmRole)
            remoteTmEmails.add(tmEmail.trim().lowercase())
            val matched = existingLocalTeam.find { it.email.equals(tmEmail, ignoreCase = true) }
            if (matched != null) {
                if (matched.name != tmName || matched.phone != tmPhone || matched.role != tmRole || matched.allowedBookNames != tmAllowedBooks || matched.hideBalance != tmHideBalance || matched.lockPastEntries != tmLockPast) {
                    dao.insertTeamMember(matched.copy(name = tmName, phone = tmPhone, role = tmRole, allowedBookNames = tmAllowedBooks, hideBalance = tmHideBalance, lockPastEntries = tmLockPast))
                }
            } else {
                dao.insertTeamMember(TeamMember(0, localBizId, tmName, tmEmail, tmPhone, tmRole, tmCreatedAt, tmAllowedBooks, tmHideBalance, tmLockPast))
            }
        }
        existingLocalTeam.filter { !remoteTmEmails.contains(it.email.trim().lowercase()) }
            .forEach { dao.deleteTeamMember(it) }

        // 2. PUSH: If collaborator added new books or transactions locally (isSynced == false), merge ONLY into permitted books in owner's doc (Read-Only Viewers never push)
        val canPushLocal = !activeRoleFromOwner.equals("Viewer", ignoreCase = true) &&
            !activeRoleFromOwner.equals("Read Only", ignoreCase = true) &&
            !activeRoleFromOwner.equals("Read-Only", ignoreCase = true)
        val allowedLocalBookIds = existingLocalBooks
            .filter { isBookAllowedForMember(it.name, effectiveAllowedBooks, activeRoleFromOwner) }
            .map { it.id }
            .toSet()
        val unsyncedBooksToPush = if (canPushLocal && (isRoleFullBusinessAccess(activeRoleFromOwner) || parseAllowedBooks(effectiveAllowedBooks).isEmpty())) {
            existingLocalBooks.filter { !it.isSynced }
        } else emptyList()
        val unsyncedLocalTxs = if (canPushLocal) {
            existingLocalTxs.filter { !it.isSynced && it.bookId in allowedLocalBookIds }
        } else emptyList()
        if (unsyncedBooksToPush.isNotEmpty() || unsyncedLocalTxs.isNotEmpty()) {
            var ownerDocModified = false
            val localBookIdToOwnerOldId = mutableMapOf<Int, Int>()
            for ((ownerBkOldId, localBkId) in bookOldToLocalId) {
                localBookIdToOwnerOldId[localBkId] = ownerBkOldId
            }

            for (lb in unsyncedBooksToPush) {
                val existingEntryIdx = (0 until ownerBooksArr.length()).firstOrNull { idx ->
                    val o = ownerBooksArr.getJSONObject(idx)
                    o.optInt("businessId", -1) == remoteBizOldId && o.optString("name", "").equals(lb.name, ignoreCase = true)
                }
                if (existingEntryIdx != null) {
                    localBookIdToOwnerOldId[lb.id] = ownerBooksArr.getJSONObject(existingEntryIdx).getInt("id")
                } else {
                    maxRemoteBookId += 1
                    val newOwnerBookId = maxRemoteBookId
                    ownerBooksArr.put(JSONObject().apply {
                        put("id", newOwnerBookId)
                        put("businessId", remoteBizOldId)
                        put("name", lb.name)
                        put("phone", lb.phone)
                        put("createdAt", lb.createdAt)
                        put("isSynced", true)
                    })
                    localBookIdToOwnerOldId[lb.id] = newOwnerBookId
                    ownerDocModified = true
                }
            }

            var maxRemoteTxId = 0
            val existingOwnerTxKeys = mutableSetOf<String>()
            for (i in 0 until ownerTxArr.length()) {
                val o = ownerTxArr.getJSONObject(i)
                val id = o.optInt("id", 0)
                if (id > maxRemoteTxId) maxRemoteTxId = id
                existingOwnerTxKeys.add("${o.optInt("bookId", 0)}:${o.optLong("timestamp", 0L)}")
            }

            for (lt in unsyncedLocalTxs) {
                val targetOwnerBookId = localBookIdToOwnerOldId[lt.bookId] ?: continue
                val tsKey = lt.timestamp.toString()
                val restoredAt = localRestoredTxMap[tsKey] ?: 0L
                val ownerDeletedAt = ownerDeletedTxMap[tsKey] ?: 0L
                if (ownerDeletedTxTs.contains(tsKey) && restoredAt < ownerDeletedAt) continue
                if (restoredAt > 0L && ownerTombstones != null) {
                    ownerTombstones.optJSONObject("deleted_transactions_map")?.remove(tsKey)
                    ownerTombstones.optJSONArray("deleted_transactions")?.let { arr ->
                        val cleaned = JSONArray()
                        for (idx in 0 until arr.length()) {
                            val v = arr.optString(idx, "")
                            if (v.isNotBlank() && v != tsKey) cleaned.put(v)
                        }
                        ownerTombstones.put("deleted_transactions", cleaned)
                    }
                    val resObj = ownerTombstones.optJSONObject("restorations") ?: JSONObject().also {
                        ownerTombstones.put("restorations", it)
                    }
                    val resTxObj = resObj.optJSONObject("tx") ?: JSONObject().also {
                        resObj.put("tx", it)
                    }
                    resTxObj.put(tsKey, restoredAt)
                    ownerRoot.put("tombstones", ownerTombstones)
                    ownerDocModified = true
                }
                val key = "$targetOwnerBookId:${lt.timestamp}"
                if (!existingOwnerTxKeys.contains(key)) {
                    maxRemoteTxId += 1
                    ownerTxArr.put(JSONObject().apply {
                        put("id", maxRemoteTxId)
                        put("bookId", targetOwnerBookId)
                        put("amount", lt.amount)
                        put("type", lt.type)
                        put("category", lt.category)
                        put("paymentMethod", lt.paymentMethod)
                        put("remarks", lt.remarks)
                        put("timestamp", lt.timestamp)
                        put("isSynced", true)
                        if (lt.receiptUri != null) put("receiptUri", lt.receiptUri)
                        if (lt.addedByName.isNotBlank()) put("addedByName", lt.addedByName)
                        if (lt.addedByEmail.isNotBlank()) put("addedByEmail", lt.addedByEmail)
                    })
                    existingOwnerTxKeys.add(key)
                    ownerDocModified = true
                } else if (canModifyTransactionByRoleAndLock(activeRoleFromOwner, "edit_transaction", lt.timestamp, effectiveLockPastEntries)) {
                    // Collaborator edited an allowed entry -> update matching owner tx
                    for (idx in 0 until ownerTxArr.length()) {
                        val existingObj = ownerTxArr.getJSONObject(idx)
                        if (existingObj.optInt("bookId", -1) == targetOwnerBookId &&
                            existingObj.optLong("timestamp", -1L) == lt.timestamp
                        ) {
                            existingObj.put("amount", lt.amount)
                            existingObj.put("type", lt.type)
                            existingObj.put("category", lt.category)
                            existingObj.put("paymentMethod", lt.paymentMethod)
                            existingObj.put("remarks", lt.remarks)
                            if (lt.receiptUri != null) existingObj.put("receiptUri", lt.receiptUri)
                            if (lt.addedByName.isNotBlank()) existingObj.put("addedByName", lt.addedByName)
                            if (lt.addedByEmail.isNotBlank()) existingObj.put("addedByEmail", lt.addedByEmail)
                            ownerDocModified = true
                            break
                        }
                    }
                }
            }

            // Merge collaborator audit logs for this business up into owner's cloud audit_logs
            val ownerAuditArr = ownerRoot.optJSONArray("audit_logs") ?: JSONArray()
            val ownerAuditKeys = mutableSetOf<String>()
            for (i in 0 until ownerAuditArr.length()) {
                val o = ownerAuditArr.getJSONObject(i)
                ownerAuditKeys.add("${o.optLong("timestamp", 0L)}|${o.optString("action", "")}|${o.optString("actorEmail", "").lowercase()}|${o.optString("summary", "")}")
            }
            val localBizAuditLogs = dao.getAllAuditLogsList().filter {
                it.businessId == localBizId || it.businessName.equals(remoteBizName, ignoreCase = true)
            }
            localBizAuditLogs.forEach { log ->
                val k = "${log.timestamp}|${log.action}|${log.actorEmail.lowercase()}|${log.summary}"
                if (k !in ownerAuditKeys) {
                    ownerAuditArr.put(JSONObject().apply {
                        put("businessId", remoteBizOldId)
                        put("businessName", log.businessName.ifBlank { remoteBizName })
                        put("bookId", localBookIdToOwnerOldId[log.bookId] ?: log.bookId)
                        put("bookName", log.bookName)
                        put("transactionId", log.transactionId)
                        put("action", log.action)
                        put("summary", log.summary)
                        put("oldDetails", log.oldDetails)
                        put("newDetails", log.newDetails)
                        put("actorName", log.actorName)
                        put("actorEmail", log.actorEmail)
                        put("actorRole", log.actorRole)
                        put("userEmail", ref.ownerEmail)
                        put("timestamp", log.timestamp)
                    })
                    ownerAuditKeys.add(k)
                    ownerDocModified = true
                }
            }

            if (ownerDocModified) {
                ownerRoot.put("books", ownerBooksArr)
                ownerRoot.put("transactions", ownerTxArr)
                ownerRoot.put("audit_logs", ownerAuditArr)
                ownerRoot.put("timestamp", System.currentTimeMillis())
                val pushPayload = buildFirestoreFields(
                    "userEmail" to ref.ownerEmail,
                    "dataJson" to ownerRoot.toString(2),
                    "updatedAt" to System.currentTimeMillis()
                )
                if (patchOrPostFirestoreDoc("cashbooks", ref.ownerDocId, pushPayload, idToken)) {
                    unsyncedBooksToPush.forEach { dao.updateBook(it.copy(isSynced = true)) }
                    unsyncedLocalTxs.forEach { dao.updateTransaction(it.copy(isSynced = true)) }
                }
            }
        }

        // Pull owner's audit logs for this business so collaborators with access can view change history too
        val remoteAuditArr = ownerRoot.optJSONArray("audit_logs")
        if (remoteAuditArr != null) {
            val localAuditKeys = dao.getAllAuditLogsList().map {
                "${it.timestamp}|${it.action}|${it.actorEmail.lowercase()}|${it.summary}"
            }.toHashSet()
            for (i in 0 until remoteAuditArr.length()) {
                val o = remoteAuditArr.getJSONObject(i)
                val bId = o.optInt("businessId", -1)
                val bName = o.optString("businessName", "")
                if (bId == remoteBizOldId || bName.equals(remoteBizName, ignoreCase = true)) {
                    val ts = o.optLong("timestamp", 0L)
                    val action = o.optString("action", "EDITED")
                    val actorEmail = o.optString("actorEmail", "")
                    val summary = o.optString("summary", "")
                    val k = "$ts|$action|${actorEmail.lowercase()}|$summary"
                    if (ts > 0L && k !in localAuditKeys) {
                        dao.insertAuditLog(
                            AuditLog(
                                businessId = localBizId,
                                businessName = bName.ifBlank { remoteBizName },
                                bookId = bookOldToLocalId[o.optInt("bookId", -1)] ?: 0,
                                bookName = o.optString("bookName", ""),
                                transactionId = o.optInt("transactionId", 0),
                                action = action,
                                summary = summary,
                                oldDetails = o.optString("oldDetails", ""),
                                newDetails = o.optString("newDetails", ""),
                                actorName = o.optString("actorName", ""),
                                actorEmail = actorEmail,
                                actorRole = o.optString("actorRole", ""),
                                userEmail = sessionEmail,
                                timestamp = ts
                            )
                        )
                        localAuditKeys.add(k)
                    }
                }
            }
        }

        return true
    }

    suspend fun syncInvitedWorkspacesForUser(userEmail: String, dao: LedgerDao): Pair<Int, Boolean> = withContext(Dispatchers.IO) {
        val cleanEmail = userEmail.trim().lowercase()
        if (cleanEmail.isBlank() || cleanEmail.endsWith(".local")) return@withContext Pair(0, false)
        val idToken = getFirebaseAuthToken()

        // 1. Auto-discover pending/accepted invites addressed to this user's email
        val remoteInvites = fetchInvitesForEmailCloud(cleanEmail)
        var newlyAccepted = false
        for (inv in remoteInvites) {
            if (inv.ownerEmail.equals(cleanEmail, ignoreCase = true)) continue
            removeBusinessFromTombstones(inv.businessName)
            val existingRef = getSharedWorkspaces(cleanEmail).firstOrNull {
                it.ownerDocId == inv.ownerDocId &&
                    (it.businessName.equals(inv.businessName, ignoreCase = true) ||
                        (inv.businessCreatedAt > 0L && it.businessCreatedAt == inv.businessCreatedAt))
            }
            if (existingRef == null) {
                newlyAccepted = true
            }
            addOrUpdateSharedWorkspace(
                SharedWorkspaceRef(
                    ownerDocId = inv.ownerDocId,
                    ownerEmail = inv.ownerEmail,
                    businessName = inv.businessName,
                    businessCreatedAt = inv.businessCreatedAt,
                    role = inv.role,
                    inviteCode = inv.inviteCode,
                    allowedBookNames = inv.allowedBookNames,
                    hideBalance = inv.hideBalance && canRoleHideBalance(inv.role),
                    lockPastEntries = inv.lockPastEntries && canRoleLockPastEntries(inv.role)
                ),
                cleanEmail
            )
            if (inv.status == "PENDING") {
                val codeDocKey = inv.inviteCode.trim().uppercase().replace(Regex("[^A-Z0-9_-]"), "_")
                val accepted = inv.copy(status = "ACCEPTED")
                val acceptedPayload = buildFirestoreFields(
                    "status" to "ACCEPTED",
                    "inviteJson" to teamInviteToJson(accepted).toString()
                )
                patchOrPostFirestoreDoc("team_invites", codeDocKey, acceptedPayload, idToken)
                patchOrPostFirestoreDoc("cashbooks", "invite_$codeDocKey", acceptedPayload, idToken)
            }
        }

        // 2. Sync each joined shared workspace safely (pull updates, push collaborator additions)
        val refs = getSharedWorkspaces(cleanEmail)
        var syncedCount = 0
        for (ref in refs) {
            if (syncSingleSharedWorkspace(ref, cleanEmail, dao, idToken)) {
                syncedCount++
            }
        }
        Pair(syncedCount, newlyAccepted)
    }

    suspend fun syncWithFirebaseCloud(dao: LedgerDao): String = withContext(Dispatchers.IO) {
        if (!isRealCloudAccount()) {
            return@withContext "Offline Local Mode — Saved in local SQLite database"
        }
        if (hasPendingCloudAccountSync()) {
            val status = getPendingCloudAccountStatus()
            if (status == "CONFLICT_NEEDS_LOGIN") {
                return@withContext "🟠 Cloud Account Exists — Sign In in Sync Center to link & upload offline data"
            }
            val (resolved, resMsg) = syncPendingCloudAccountIfNeeded(dao)
            if (!resolved) {
                return@withContext when (resMsg) {
                    "CONFLICT_NEEDS_LOGIN" -> "🟠 Cloud Account Exists — Sign In in Sync Center to link & upload offline data"
                    "OFFLINE" -> "🔴 Offline Mode — Will create Cloud Account & sync when online"
                    else -> "🟡 Pending Cloud Account Sync: $resMsg"
                }
            }
        }
        var lastHttpError: String? = null
        try {
            val userEmail = getEmail().trim().lowercase().ifBlank { "default_user" }
            val username = prefs.getString("username", "")?.trim()?.lowercase() ?: ""
            
            val candidateDocIds = mutableListOf<String>()
            val primaryDocId = "cashbook_" + userEmail.replace(Regex("[^a-zA-Z0-9_]"), "_")
            candidateDocIds.add(primaryDocId)

            if (userEmail.contains("@")) {
                val prefix = userEmail.substringBefore("@").replace(Regex("[^a-zA-Z0-9_]"), "_")
                val pDocId = "cashbook_$prefix"
                if (!candidateDocIds.contains(pDocId)) candidateDocIds.add(pDocId)
            }
            if (username.isNotBlank()) {
                val unClean = username.replace(Regex("[^a-zA-Z0-9_]"), "_")
                val uDocId = "cashbook_$unClean"
                if (!candidateDocIds.contains(uDocId)) candidateDocIds.add(uDocId)
            }

            if (!isRealCloudAccount() && !candidateDocIds.contains("cashbook_default_user")) {
                candidateDocIds.add("cashbook_default_user")
            }

            val idToken = getFirebaseAuthToken()
            val candidateJsons = mutableListOf<Triple<String, Long, String>>() // (docId, timestamp, json)
            var primaryCloudJson: String? = null
            var bestCloudJson: String? = null
            var maxCloudTimestamp = 0L

            val projId = getFirebaseProjectId()
            val apiKey = getFirebaseApiKey()
            val encProjId = SecurityHelper.urlEncode(projId)
            val encApiKey = SecurityHelper.urlEncode(apiKey)

            // 1. Check Firestore ONLY for docs owned by this user (never pull or overwrite other teammates' personal backups)
            val ownedDocIds = mutableListOf<String>()
            ownedDocIds.add(primaryDocId)

            for (docId in candidateDocIds) {
                if (!isSafeResourceSegment(docId)) continue
                try {
                    val encDocId = SecurityHelper.urlEncode(docId)
                    val getUrl = "https://firestore.googleapis.com/v1/projects/$encProjId/databases/(default)/documents/cashbooks/$encDocId?key=$encApiKey"
                    val getReqBuilder = Request.Builder().url(getUrl)
                    if (!idToken.isNullOrBlank()) {
                        getReqBuilder.addHeader("Authorization", "Bearer $idToken")
                    }
                    val getReq = getReqBuilder.get().build()
                    client.newCall(getReq).execute().use { response ->
                        if (response.isSuccessful) {
                            val bodyStr = response.body?.string()
                            if (!bodyStr.isNullOrBlank()) {
                                val root = JSONObject(bodyStr)
                                val fields = root.optJSONObject("fields")
                                if (fields != null) {
                                    val docOwnerEmail = fields.optJSONObject("userEmail")?.optString("stringValue", "")?.trim()?.lowercase() ?: ""
                                    val json = fields.optJSONObject("dataJson")?.optString("stringValue", "")
                                    if (!json.isNullOrBlank()) {
                                        val parsedAccEmail = try {
                                            JSONObject(json).optJSONObject("account_info")?.optString("user_email", "")?.trim()?.lowercase() ?: ""
                                        } catch (_: Exception) { "" }
                                        val effectiveDocEmail = docOwnerEmail.ifBlank { parsedAccEmail }
                                        val isCompatibleOwner = docId == primaryDocId ||
                                            effectiveDocEmail.isBlank() ||
                                            effectiveDocEmail == userEmail
                                        if (isCompatibleOwner) {
                                            if (!ownedDocIds.contains(docId)) ownedDocIds.add(docId)
                                            val ts = extractJsonTimestamp(json)
                                            candidateJsons.add(Triple(docId, ts, json))
                                            if (docId == primaryDocId) {
                                                primaryCloudJson = json
                                            }
                                            if (ts > maxCloudTimestamp) {
                                                maxCloudTimestamp = ts
                                                bestCloudJson = json
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            if (lastHttpError == null && response.code != 404) {
                                lastHttpError = "Firestore HTTP ${response.code}"
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("GoogleDriveSyncManager", "Firestore candidate fetch error for $docId", e)
                }
            }

            // 2. Check local prefs vault for primaryDocId only if cloud returned nothing
            if (candidateJsons.isEmpty()) {
                val vaultJson = prefs.getString("cloud_vault_$primaryDocId", "")
                if (!vaultJson.isNullOrBlank()) {
                    val ts = extractJsonTimestamp(vaultJson)
                    candidateJsons.add(Triple(primaryDocId, ts, vaultJson))
                    if (ts > maxCloudTimestamp) {
                        maxCloudTimestamp = ts
                        bestCloudJson = vaultJson
                    }
                }
            }

            var restored = false
            val hasInitialRestore = prefs.getBoolean("has_performed_initial_cloud_restore_$primaryDocId", false)
            if (candidateJsons.isNotEmpty()) {
                if (primaryCloudJson != null && bestCloudJson == primaryCloudJson && hasInitialRestore) {
                    // Steady state: primary doc is already the newest owned snapshot; don't replay stale legacy candidate docs
                    if (restoreDatabase(primaryCloudJson!!, dao)) {
                        restored = true
                    }
                } else {
                    // Initial merge or another owned doc is newer: merge chronologically (oldest -> newest)
                    val sortedDocs = candidateJsons.sortedBy { it.second }
                    for ((_, _, docJson) in sortedDocs) {
                        if (restoreDatabase(docJson, dao)) {
                            restored = true
                        }
                    }
                    if (primaryCloudJson != null && bestCloudJson != primaryCloudJson) {
                        if (restoreDatabase(primaryCloudJson!!, dao)) {
                            restored = true
                        }
                    }
                    if (restored) {
                        prefs.edit().putBoolean("has_performed_initial_cloud_restore_$primaryDocId", true).apply()
                    }
                }
            }

            // 2b. Discover & sync any invited/shared team workspaces for this email
            val (sharedSyncedCount, newlyJoinedInvite) = syncInvitedWorkspacesForUser(userEmail, dao)
            if (newlyJoinedInvite || sharedSyncedCount > 0) {
                restored = restored || newlyJoinedInvite
            }

            // 3. Serialize user's own businesses after restoration/merge (capturing snapshot for race-safe synced marking)
            val (finalJson, serializedSnapshot) = serializeDatabaseFromDaoWithSnapshot(dao)

            prefs.edit()
                .putString("cloud_vault_$primaryDocId", finalJson)
                .putLong("cloud_vault_ts_$primaryDocId", System.currentTimeMillis())
                .apply()

            // 4. Update ONLY this user's own docIds in Firestore
            val payload = buildFirestoreFields(
                "userEmail" to userEmail,
                "dataJson" to finalJson,
                "updatedAt" to System.currentTimeMillis()
            )
            val body = payload.toString().toRequestBody("application/json".toMediaType())

            var syncSuccess = false
            var syncSource = "Cloud"

            for (cDocId in ownedDocIds) {
                if (!isSafeResourceSegment(cDocId)) continue
                val encCDocId = SecurityHelper.urlEncode(cDocId)
                val patchUrl = "https://firestore.googleapis.com/v1/projects/$encProjId/databases/(default)/documents/cashbooks/$encCDocId?updateMask.fieldPaths=userEmail&updateMask.fieldPaths=dataJson&updateMask.fieldPaths=updatedAt&key=$encApiKey"
                val patchReqBuilder = Request.Builder().url(patchUrl)
                if (!idToken.isNullOrBlank()) {
                    patchReqBuilder.addHeader("Authorization", "Bearer $idToken")
                }
                val patchReq = patchReqBuilder.patch(body).build()

                try {
                    client.newCall(patchReq).execute().use { response ->
                        if (response.isSuccessful) {
                            syncSuccess = true
                            syncSource = "Cloud"
                        } else if (response.code == 404) {
                            val postUrl = "https://firestore.googleapis.com/v1/projects/$encProjId/databases/(default)/documents/cashbooks?documentId=$encCDocId&key=$encApiKey"
                            val postReqBuilder = Request.Builder().url(postUrl)
                            if (!idToken.isNullOrBlank()) {
                                postReqBuilder.addHeader("Authorization", "Bearer $idToken")
                            }
                            val postReq = postReqBuilder.post(body).build()
                            client.newCall(postReq).execute().use { postRes ->
                                if (postRes.isSuccessful) {
                                    syncSuccess = true
                                    syncSource = "Cloud"
                                } else {
                                    lastHttpError = "Cloud HTTP ${postRes.code}"
                                }
                            }
                        } else {
                            lastHttpError = "Cloud HTTP ${response.code}"
                        }
                    }
                } catch (e: Exception) {
                    lastHttpError = "Cloud Error: ${e.localizedMessage}"
                    Log.e("GoogleDriveSyncManager", "Firestore patch error", e)
                }
            }

            if (syncSuccess) {
                val syncTs = System.currentTimeMillis()
                val latestModTs = prefs.getLong("local_db_last_modified_ts", 0L)
                val editor = prefs.edit().putLong("local_db_last_synced_ts", syncTs)
                if (latestModTs <= serializedSnapshot.preSerializeModifiedTs) {
                    editor.putBoolean("user_has_modified_local_db", false)
                }
                editor.apply()
                markSerializedSnapshotSynced(dao, serializedSnapshot)
                return@withContext if (restored) "🟢 Cloud Connected & Restored" else "🟢 Cloud Connected"
            }

            // Fallback to Realtime Database REST
            try {
                val encPrimaryDocId = SecurityHelper.urlEncode(primaryDocId)
                val authParam = if (!idToken.isNullOrBlank()) "?auth=${SecurityHelper.urlEncode(idToken)}" else "?key=$encApiKey"
                val rtdbUrl = "https://$encProjId-default-rtdb.firebaseio.com/cashbooks/$encPrimaryDocId.json$authParam"
                val rtdbBody = finalJson.toRequestBody("application/json".toMediaType())
                val rtdbReq = Request.Builder().url(rtdbUrl).put(rtdbBody).build()
                client.newCall(rtdbReq).execute().use { rtdbRes ->
                    if (rtdbRes.isSuccessful) {
                        markSerializedSnapshotSynced(dao, serializedSnapshot)
                        return@withContext if (restored) "🟢 Cloud Connected & Restored" else "🟢 Cloud Connected"
                    } else {
                        if (lastHttpError == null) lastHttpError = "Cloud HTTP ${rtdbRes.code}"
                    }
                }
            } catch (e: Exception) {
                Log.e("GoogleDriveSyncManager", "Realtime DB fallback failed", e)
            }

            return@withContext "🔴 Cloud Sync Failed: ${lastHttpError ?: "Connection Failed"}"
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error in syncWithFirebaseCloud", e)
            return@withContext "🔴 Cloud Error: ${e.localizedMessage ?: "Connection Failed"}"
        }
    }

    suspend fun syncWithGoogleDrive(
        dao: LedgerDao,
        allowRestore: Boolean = !isUserLoggedIn()
    ): String = withContext(Dispatchers.IO) {
        var token = getAccessToken() ?: trySilentRefreshDriveToken()
        if (token == null) {
            if (isDriveLinked()) {
                val msg = "Drive session expired — tap Reconnect Drive"
                prefs.edit()
                    .putBoolean("drive_needs_reauth", true)
                    .putString("drive_last_status", msg)
                    .apply()
                return@withContext msg
            }
            return@withContext "Google Drive not connected"
        }

        try {
            // 1. Fetch Google Drive account info without altering CashBook/Firebase session
            fetchUserProfile(token)

            // 2. Search for existing backup on Google Drive appDataFolder
            val searchUrl = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&q=name='cashbook_backup.json'&fields=files(id,name,modifiedTime)"
            fun findBackupFile(activeToken: String): Pair<Int, String?> {
                val searchRequest = Request.Builder()
                    .url(searchUrl)
                    .addHeader("Authorization", "Bearer $activeToken")
                    .get()
                    .build()
                client.newCall(searchRequest).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string()
                        if (body != null) {
                            val root = JSONObject(body)
                            val files = root.getJSONArray("files")
                            if (files.length() > 0) {
                                return Pair(200, files.getJSONObject(0).getString("id"))
                            }
                        }
                        return Pair(200, null)
                    }
                    return Pair(response.code, null)
                }
            }

            var (searchCode, fileId) = findBackupFile(token)
            if (searchCode == 401) {
                val refreshed = trySilentRefreshDriveToken()
                if (refreshed != null) {
                    token = refreshed
                    val retry = findBackupFile(token)
                    searchCode = retry.first
                    fileId = retry.second
                }
            }
            if (searchCode == 401) {
                val msg = "Drive permission expired — tap Reconnect Drive"
                prefs.edit()
                    .remove("drive_access_token")
                    .remove("access_token")
                    .putBoolean("drive_needs_reauth", true)
                    .putString("drive_last_status", msg)
                    .apply()
                return@withContext msg
            } else if (searchCode !in 200..299) {
                val msg = "Drive Search HTTP $searchCode"
                prefs.edit().putString("drive_last_status", "🔴 $msg").apply()
                return@withContext msg
            }

            // Query local DB state directly from SQLite
            val localTxs = dao.getAllTransactionsList()
            val localPartyTxs = dao.getAllPartyTransactionsList()
            val localParties = dao.getAllPartiesList()
            val localBooks = dao.getAllBooksList()

            val isLocalEmpty = localTxs.isEmpty() && localPartyTxs.isEmpty() && localParties.isEmpty() &&
                               (localBooks.isEmpty() || (localBooks.size == 1 && localBooks[0].name == "Cashbook"))

            val hasFirebaseSession = isUserLoggedIn() && isRealCloudAccount()

            if (fileId != null && isSafeResourceSegment(fileId)) {
                var didRestore = false
                if (allowRestore || isLocalEmpty) {
                    val downloadUrl = "https://www.googleapis.com/drive/v3/files/${SecurityHelper.urlEncode(fileId)}?alt=media"
                    val downloadRequest = Request.Builder()
                        .url(downloadUrl)
                        .addHeader("Authorization", "Bearer $token")
                        .get()
                        .build()

                    var cloudBackupStr: String? = null
                    client.newCall(downloadRequest).execute().use { response ->
                        if (response.isSuccessful) {
                            cloudBackupStr = response.body?.string()
                        }
                    }

                    if (!cloudBackupStr.isNullOrBlank()) {
                        val remoteTs = extractJsonTimestamp(cloudBackupStr!!)
                        val localModTs = prefs.getLong("local_db_last_modified_ts", 0L)
                        if (allowRestore && (isLocalEmpty || remoteTs > localModTs || !hasFirebaseSession)) {
                            didRestore = restoreDatabase(cloudBackupStr!!, dao)
                        }
                    }
                }

                val (latestLocalJson, snapshot) = serializeDatabaseFromDaoWithSnapshot(dao)
                uploadToDrive(token, latestLocalJson, fileId!!)
                if (!hasFirebaseSession) {
                    markSerializedSnapshotSynced(dao, snapshot)
                }

                val nowTs = System.currentTimeMillis()
                val sizeBytes = latestLocalJson.toByteArray(Charsets.UTF_8).size.toLong()
                val statusMsg = if (didRestore) {
                    "🟢 Restored & backed up to Google Drive"
                } else {
                    "🟢 Backed up to Google Drive"
                }
                prefs.edit()
                    .putLong("drive_last_backup_ts", nowTs)
                    .putLong("drive_backup_size_bytes", sizeBytes)
                    .putString("drive_backup_file_id", fileId)
                    .putBoolean("drive_needs_reauth", false)
                    .putString("drive_last_status", statusMsg)
                    .apply()
                return@withContext statusMsg
            } else {
                // 4. Create new backup file on Google Drive appDataFolder
                val (latestLocalJson, snapshot) = serializeDatabaseFromDaoWithSnapshot(dao)
                val createdFileId = createNewFileOnDrive(token, latestLocalJson)
                if (!hasFirebaseSession) {
                    markSerializedSnapshotSynced(dao, snapshot)
                }

                val nowTs = System.currentTimeMillis()
                val sizeBytes = latestLocalJson.toByteArray(Charsets.UTF_8).size.toLong()
                val statusMsg = "🟢 First Google Drive backup completed"
                prefs.edit()
                    .putLong("drive_last_backup_ts", nowTs)
                    .putLong("drive_backup_size_bytes", sizeBytes)
                    .putString("drive_backup_file_id", createdFileId ?: "")
                    .putBoolean("drive_needs_reauth", false)
                    .putString("drive_last_status", statusMsg)
                    .apply()
                return@withContext statusMsg
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Error synchronizing with Google Drive", e)
            val errMsg = "🔴 Drive Backup Failed: ${e.localizedMessage ?: "Network error"}"
            prefs.edit().putString("drive_last_status", errMsg).apply()
            return@withContext errMsg
        }
    }

    suspend fun pingCloudConnection(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val encProjId = SecurityHelper.urlEncode(getFirebaseProjectId())
            val encApiKey = SecurityHelper.urlEncode(getFirebaseApiKey())
            val firestoreUrl = "https://firestore.googleapis.com/v1/projects/$encProjId/databases/(default)/documents/users?key=$encApiKey"
            val req = Request.Builder()
                .url(firestoreUrl)
                .get()
                .build()
            client.newCall(req).execute().use { response ->
                if (response.isSuccessful) {
                    Pair(true, "Cloud Connected")
                } else {
                    Pair(false, "Cloud Unavailable (HTTP ${response.code})")
                }
            }
        } catch (e: Exception) {
            Pair(false, "Cloud Disconnected (${e.localizedMessage ?: "No Internet"})")
        }
    }

    suspend fun syncWithCloud(dao: LedgerDao): String = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val hasFirebaseSession = isUserLoggedIn() && isRealCloudAccount()
            val hasDriveAutoBackup = isDriveLinked() && isDriveAutoBackupEnabled()

            if (!hasFirebaseSession && !hasDriveAutoBackup) {
                return@withContext "Offline Mode — Saved locally on device"
            }

            var firebaseMessage: String? = null
            if (hasFirebaseSession) {
                firebaseMessage = try {
                    syncWithFirebaseCloud(dao)
                } catch (e: Exception) {
                    "Cloud Sync Error: ${e.message}"
                }
            }

            if (hasDriveAutoBackup) {
                val now = System.currentTimeMillis()
                val lastDriveTs = getDriveLastBackupTs()
                val localModTs = prefs.getLong("local_db_last_modified_ts", 0L)
                val lastSyncedTs = prefs.getLong("local_db_last_synced_ts", 0L)
                val driveDue = lastDriveTs == 0L ||
                    localModTs > lastDriveTs ||
                    lastSyncedTs > lastDriveTs ||
                    (now - lastDriveTs >= 10 * 60 * 1000L)

                if (driveDue) {
                    try {
                        // When Firebase is active, Drive runs as a safe mirror backup (allowRestore = false)
                        // so an older Drive file never overwrites/deletes live Firebase records.
                        syncWithGoogleDrive(dao, allowRestore = !hasFirebaseSession)
                    } catch (e: Exception) {
                        Log.e("GoogleDriveSyncManager", "Auto Drive backup error", e)
                        prefs.edit().putString("drive_last_status", "🔴 Drive Backup Error: ${e.localizedMessage ?: "Failed"}").apply()
                    }
                }
            }

            if (firebaseMessage != null) {
                return@withContext firebaseMessage
            }

            return@withContext getDriveLastStatus().ifBlank {
                "🟢 Google Drive Auto Backup Active"
            }
        }
    }

    fun fetchDriveUserProfile(token: String) {
        fetchUserProfile(token)
    }

    private fun fetchUserProfile(token: String) {
        try {
            val request = Request.Builder()
                .url("https://www.googleapis.com/oauth2/v3/userinfo")
                .addHeader("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(request).execute().use { res ->
                if (res.isSuccessful) {
                    val body = res.body?.string()
                    if (body != null) {
                        val obj = JSONObject(body)
                        val email = obj.optString("email", "")
                        val name = obj.optString("name", "")
                        val picture = obj.optString("picture", "")
                        // Store ONLY as Drive backup account metadata; NEVER call registerUser() so Firebase session is untouched.
                        saveAccessToken(token, email, name, picture)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("GoogleDriveSyncManager", "Failed to fetch user profile", e)
        }
    }

    private fun uploadToDrive(token: String, content: String, fileId: String) {
        if (!isSafeResourceSegment(fileId)) {
            throw IllegalArgumentException("Invalid Google Drive file identifier")
        }
        val url = "https://www.googleapis.com/upload/drive/v3/files/${SecurityHelper.urlEncode(fileId)}?uploadType=media"
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val body = content.toRequestBody(mediaType)

        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .patch(body)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("Failed to update file on Drive: ${response.code}")
            }
        }
    }

    private fun createNewFileOnDrive(token: String, content: String): String? {
        // Step 1: Create metadata
        val metadataUrl = "https://www.googleapis.com/drive/v3/files"
        val metadataJson = JSONObject().apply {
            put("name", "cashbook_backup.json")
            put("parents", JSONArray().put("appDataFolder"))
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val metadataBody = metadataJson.toString().toRequestBody(mediaType)

        val metaRequest = Request.Builder()
            .url(metadataUrl)
            .addHeader("Authorization", "Bearer $token")
            .post(metadataBody)
            .build()

        var fileId: String? = null
        client.newCall(metaRequest).execute().use { response ->
            if (response.isSuccessful) {
                val resBody = response.body?.string()
                if (resBody != null) {
                    fileId = JSONObject(resBody).getString("id")
                }
            } else {
                throw Exception("Failed to create file metadata: ${response.code}")
            }
        }

        // Step 2: Upload actual file content
        if (fileId != null) {
            uploadToDrive(token, content, fileId!!)
        }
        return fileId
    }
}
