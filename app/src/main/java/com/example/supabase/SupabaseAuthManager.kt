package com.example.supabase

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.security.EncryptedVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SupabaseSession(
    val userId: String,
    val email: String?,
    val displayName: String,
    val photoUrl: String?,
    val emailVerified: Boolean,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochSec: Long,
    val pendingNewEmail: String? = null
) {
    fun isExpiredOrExpiring(bufferSeconds: Long = 60L): Boolean =
        (System.currentTimeMillis() / 1000L) + bufferSeconds >= expiresAtEpochSec
}

sealed interface SignUpOutcome {
    data class VerificationRequired(val email: String, val message: String) : SignUpOutcome
    data class SignedIn(val session: SupabaseSession) : SignUpOutcome
}

sealed interface CallbackOutcome {
    data class EmailVerified(val email: String?) : CallbackOutcome
    data class EmailChanged(val newEmail: String?) : CallbackOutcome
    data class PasswordResetReady(val email: String?) : CallbackOutcome
    data class ExpiredOrInvalid(val message: String, val isExpired: Boolean) : CallbackOutcome
}

/**
 * Production Supabase Authentication client using OkHttp + Android Keystore AES-256-GCM session storage.
 * Never stores user passwords locally or exposes service_role keys.
 */
class SupabaseAuthManager(
    context: Context,
    private val encryptedVault: EncryptedVault
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val sessionMutex = Mutex()

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val _session = MutableStateFlow<SupabaseSession?>(null)
    val session: StateFlow<SupabaseSession?> = _session.asStateFlow()

    private val _isPasswordRecoveryMode = MutableStateFlow(false)
    val isPasswordRecoveryMode: StateFlow<Boolean> = _isPasswordRecoveryMode.asStateFlow()

    private val _authBannerMessage = MutableStateFlow<String?>(null)
    val authBannerMessage: StateFlow<String?> = _authBannerMessage.asStateFlow()

    private val _expiredCallbackError = MutableStateFlow<String?>(null)
    val expiredCallbackError: StateFlow<String?> = _expiredCallbackError.asStateFlow()

    fun clearBanner() {
        _authBannerMessage.value = null
        _expiredCallbackError.value = null
    }

    fun exitPasswordRecoveryMode() {
        _isPasswordRecoveryMode.value = false
    }

    /**
     * Restores encrypted session from Android Keystore vault and refreshes expired JWT automatically.
     */
    suspend fun restoreSession(): SupabaseSession? = withContext(Dispatchers.IO) {
        if (!SupabaseConfig.isConfigured) return@withContext null
        val loaded = loadPersistedSession() ?: return@withContext null
        _session.value = loaded
        if (loaded.isExpiredOrExpiring()) {
            val refreshed = refreshAccessToken()
            return@withContext refreshed.getOrNull()
        }
        // Validate live user status silently so verified badge / email changes stay accurate
        refreshCurrentUser()
        _session.value
    }

    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String? {
        val current = _session.value ?: return null
        if (!forceRefresh && !current.isExpiredOrExpiring()) {
            return current.accessToken
        }
        return refreshAccessToken().getOrNull()?.accessToken
    }

    suspend fun signUpWithEmail(
        email: String,
        password: String,
        displayName: String
    ): Result<SignUpOutcome> = withContext(Dispatchers.IO) {
        if (!SupabaseConfig.isConfigured) {
            return@withContext Result.failure(IllegalStateException(SupabaseConfig.missingConfigMessage()))
        }
        val cleanEmail = email.trim().lowercase()
        if (!AuthValidators.isValidEmail(cleanEmail)) {
            return@withContext Result.failure(IllegalArgumentException("Please enter a valid email address."))
        }
        val pwCheck = AuthValidators.validatePassword(password)
        if (!pwCheck.isValid) {
            return@withContext Result.failure(IllegalArgumentException(pwCheck.errorMessage ?: "Weak password."))
        }

        try {
            val payload = JSONObject().apply {
                put("email", cleanEmail)
                put("password", password)
                put("data", JSONObject().apply {
                    put("full_name", displayName.trim().take(80).ifBlank { cleanEmail.substringBefore("@") })
                })
            }
            val url = "${SupabaseConfig.projectUrl}/auth/v1/signup?redirect_to=${Uri.encode(SupabaseConfig.REDIRECT_URL)}"
            val response = executeAuthRequest("POST", url, payload)
            val bodyStr = response.second
            val json = runCatching { JSONObject(bodyStr) }.getOrNull()

            if (!response.first) {
                val msg = extractSupabaseError(json, bodyStr)
                return@withContext Result.failure(IllegalStateException(mapFriendlyAuthError(msg)))
            }

            // Detect existing account when email confirmation obfuscation returns empty identities array
            val userObj = json?.optJSONObject("user") ?: json
            val identities = userObj?.optJSONArray("identities")
            if (identities != null && identities.length() == 0) {
                return@withContext Result.failure(
                    IllegalStateException("An account with this email already exists. Please sign in or reset your password.")
                )
            }

            val accessToken = json?.optString("access_token").orEmpty()
            val refreshToken = json?.optString("refresh_token").orEmpty()
            if (json != null && accessToken.isNotBlank() && refreshToken.isNotBlank() && userObj != null) {
                val newSession = parseSession(json, userObj)
                persistSession(newSession)
                _session.value = newSession
                Result.success(SignUpOutcome.SignedIn(newSession))
            } else {
                Result.success(
                    SignUpOutcome.VerificationRequired(
                        email = cleanEmail,
                        message = "Verification email sent to $cleanEmail. Open the link in your inbox to activate your account."
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Email sign up failed", e)
            Result.failure(IllegalStateException(e.localizedMessage ?: "Sign up failed. Check your network connection."))
        }
    }

    suspend fun signInWithEmail(
        email: String,
        password: String
    ): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        if (!SupabaseConfig.isConfigured) {
            return@withContext Result.failure(IllegalStateException(SupabaseConfig.missingConfigMessage()))
        }
        val cleanEmail = email.trim().lowercase()
        if (!AuthValidators.isValidEmail(cleanEmail)) {
            return@withContext Result.failure(IllegalArgumentException("Please enter a valid email address."))
        }
        if (password.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Please enter your password."))
        }

        try {
            val payload = JSONObject().apply {
                put("email", cleanEmail)
                put("password", password)
            }
            val url = "${SupabaseConfig.projectUrl}/auth/v1/token?grant_type=password"
            val (ok, bodyStr) = executeAuthRequest("POST", url, payload)
            val json = runCatching { JSONObject(bodyStr) }.getOrNull()

            if (!ok || json == null) {
                val rawErr = extractSupabaseError(json, bodyStr)
                return@withContext Result.failure(IllegalStateException(mapFriendlyAuthError(rawErr)))
            }

            val userObj = json.optJSONObject("user")
                ?: return@withContext Result.failure(IllegalStateException("Invalid login response from Supabase."))
            val newSession = parseSession(json, userObj)
            persistSession(newSession)
            _session.value = newSession
            Result.success(newSession)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Email sign in failed", e)
            Result.failure(IllegalStateException(e.localizedMessage ?: "Sign in failed. Please check your connection."))
        }
    }

    suspend fun signInWithGoogleIdToken(idToken: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        if (!SupabaseConfig.isConfigured) {
            return@withContext Result.failure(IllegalStateException(SupabaseConfig.missingConfigMessage()))
        }
        try {
            val payload = JSONObject().apply {
                put("provider", "google")
                put("id_token", idToken)
            }
            val url = "${SupabaseConfig.projectUrl}/auth/v1/token?grant_type=id_token"
            val (ok, bodyStr) = executeAuthRequest("POST", url, payload)
            val json = runCatching { JSONObject(bodyStr) }.getOrNull()

            if (!ok || json == null) {
                val err = extractSupabaseError(json, bodyStr)
                return@withContext Result.failure(IllegalStateException(mapFriendlyAuthError(err)))
            }

            val userObj = json.optJSONObject("user")
                ?: return@withContext Result.failure(IllegalStateException("Supabase Google sign-in returned no user."))
            val newSession = parseSession(json, userObj)
            persistSession(newSession)
            _session.value = newSession
            Result.success(newSession)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Supabase Google ID token exchange skipped/failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun resendVerificationEmail(email: String, type: String = "signup"): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (!SupabaseConfig.isConfigured) {
                return@withContext Result.failure(IllegalStateException(SupabaseConfig.missingConfigMessage()))
            }
            val cleanEmail = email.trim().lowercase()
            if (!AuthValidators.isValidEmail(cleanEmail)) {
                return@withContext Result.failure(IllegalArgumentException("Please enter a valid email address."))
            }
            try {
                val payload = JSONObject().apply {
                    put("type", type)
                    put("email", cleanEmail)
                    put("options", JSONObject().apply {
                        put("email_redirect_to", SupabaseConfig.REDIRECT_URL)
                    })
                }
                val url = "${SupabaseConfig.projectUrl}/auth/v1/resend"
                val (ok, bodyStr) = executeAuthRequest("POST", url, payload)
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                if (!ok) {
                    return@withContext Result.failure(
                        IllegalStateException(mapFriendlyAuthError(extractSupabaseError(json, bodyStr)))
                    )
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(IllegalStateException(e.localizedMessage ?: "Failed to resend verification email."))
            }
        }

    suspend fun sendPasswordResetEmail(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!SupabaseConfig.isConfigured) {
            return@withContext Result.failure(IllegalStateException(SupabaseConfig.missingConfigMessage()))
        }
        val cleanEmail = email.trim().lowercase()
        if (!AuthValidators.isValidEmail(cleanEmail)) {
            return@withContext Result.failure(IllegalArgumentException("Please enter a valid email address."))
        }
        try {
            val payload = JSONObject().apply {
                put("email", cleanEmail)
            }
            val url = "${SupabaseConfig.projectUrl}/auth/v1/recover?redirect_to=${Uri.encode(SupabaseConfig.REDIRECT_URL)}"
            val (ok, bodyStr) = executeAuthRequest("POST", url, payload)
            val json = runCatching { JSONObject(bodyStr) }.getOrNull()
            if (!ok) {
                return@withContext Result.failure(
                    IllegalStateException(mapFriendlyAuthError(extractSupabaseError(json, bodyStr)))
                )
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Failed to send password reset email."))
        }
    }

    /**
     * Handles deep links arriving at vollerai://auth/callback for email verification,
     * password reset recovery, email change confirmation, and expired link errors.
     */
    suspend fun handleAuthCallbackUri(uri: Uri): CallbackOutcome? = withContext(Dispatchers.IO) {
        val parsed = AuthValidators.parseCallbackUri(uri.toString()) ?: return@withContext null
        when (parsed) {
            is AuthCallbackEvent.Error -> {
                _expiredCallbackError.value = parsed.description
                CallbackOutcome.ExpiredOrInvalid(parsed.description, parsed.isExpired)
            }
            is AuthCallbackEvent.SessionTokens -> {
                val userResult = fetchUserWithAccessToken(parsed.accessToken)
                val userObj = userResult.getOrNull()
                if (userObj != null) {
                    val expiresAt = (System.currentTimeMillis() / 1000L) + parsed.expiresInSeconds
                    val newSession = parseUserIntoSession(
                        userObj = userObj,
                        accessToken = parsed.accessToken,
                        refreshToken = parsed.refreshToken,
                        expiresAtEpochSec = expiresAt
                    )
                    persistSession(newSession)
                    _session.value = newSession

                    when (parsed.type.lowercase()) {
                        "recovery" -> {
                            _isPasswordRecoveryMode.value = true
                            _authBannerMessage.value = "Reset link verified. Please set your new password."
                            CallbackOutcome.PasswordResetReady(newSession.email)
                        }
                        "email_change" -> {
                            _authBannerMessage.value = "Your email address has been updated and verified."
                            CallbackOutcome.EmailChanged(newSession.email)
                        }
                        else -> {
                            _authBannerMessage.value = "Email verified! Welcome to Voller+ AI."
                            CallbackOutcome.EmailVerified(newSession.email)
                        }
                    }
                } else {
                    val errMsg = userResult.exceptionOrNull()?.message
                        ?: "Verification link expired or invalid. Please request a new link."
                    _expiredCallbackError.value = errMsg
                    CallbackOutcome.ExpiredOrInvalid(errMsg, isExpired = true)
                }
            }
            is AuthCallbackEvent.TokenHashVerification -> {
                val payload = JSONObject().apply {
                    put("token_hash", parsed.tokenHash)
                    put("type", parsed.type)
                }
                val url = "${SupabaseConfig.projectUrl}/auth/v1/verify"
                val (ok, bodyStr) = executeAuthRequest("POST", url, payload)
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                val userObj = json?.optJSONObject("user")
                if (ok && json != null && userObj != null && json.optString("access_token").isNotBlank()) {
                    val newSession = parseSession(json, userObj)
                    persistSession(newSession)
                    _session.value = newSession
                    if (parsed.type.equals("recovery", ignoreCase = true)) {
                        _isPasswordRecoveryMode.value = true
                        _authBannerMessage.value = "Reset link verified. Set your new password below."
                        CallbackOutcome.PasswordResetReady(newSession.email)
                    } else if (parsed.type.equals("email_change", ignoreCase = true)) {
                        _authBannerMessage.value = "Email updated and verified."
                        CallbackOutcome.EmailChanged(newSession.email)
                    } else {
                        _authBannerMessage.value = "Email verified! Welcome to Voller+ AI."
                        CallbackOutcome.EmailVerified(newSession.email)
                    }
                } else {
                    val err = mapFriendlyAuthError(extractSupabaseError(json, bodyStr))
                    _expiredCallbackError.value = err
                    CallbackOutcome.ExpiredOrInvalid(err, isExpired = true)
                }
            }
        }
    }

    suspend fun updatePassword(newPassword: String): Result<Unit> = withContext(Dispatchers.IO) {
        val pwCheck = AuthValidators.validatePassword(newPassword)
        if (!pwCheck.isValid) {
            return@withContext Result.failure(IllegalArgumentException(pwCheck.errorMessage ?: "Weak password."))
        }
        val token = getValidAccessToken()
            ?: return@withContext Result.failure(IllegalStateException("Your session has expired. Please sign in again."))
        try {
            val payload = JSONObject().apply { put("password", newPassword) }
            val url = "${SupabaseConfig.projectUrl}/auth/v1/user"
            val (ok, bodyStr) = executeAuthRequest("PUT", url, payload, bearerToken = token)
            val json = runCatching { JSONObject(bodyStr) }.getOrNull()
            if (!ok) {
                return@withContext Result.failure(
                    IllegalStateException(mapFriendlyAuthError(extractSupabaseError(json, bodyStr)))
                )
            }
            _isPasswordRecoveryMode.value = false
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Failed to update password."))
        }
    }

    suspend fun updateEmail(newEmail: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanEmail = newEmail.trim().lowercase()
        if (!AuthValidators.isValidEmail(cleanEmail)) {
            return@withContext Result.failure(IllegalArgumentException("Please enter a valid email address."))
        }
        val token = getValidAccessToken()
            ?: return@withContext Result.failure(IllegalStateException("Your session has expired. Please sign in again."))
        try {
            val payload = JSONObject().apply { put("email", cleanEmail) }
            val url = "${SupabaseConfig.projectUrl}/auth/v1/user?redirect_to=${Uri.encode(SupabaseConfig.REDIRECT_URL)}"
            val (ok, bodyStr) = executeAuthRequest("PUT", url, payload, bearerToken = token)
            val json = runCatching { JSONObject(bodyStr) }.getOrNull()
            if (!ok) {
                return@withContext Result.failure(
                    IllegalStateException(mapFriendlyAuthError(extractSupabaseError(json, bodyStr)))
                )
            }
            _session.value?.let { cur ->
                val updated = cur.copy(pendingNewEmail = cleanEmail)
                persistSession(updated)
                _session.value = updated
            }
            Result.success("Confirmation link sent to $cleanEmail. Open it to finish updating your email.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Failed to change email."))
        }
    }

    suspend fun refreshCurrentUser(): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        val current = _session.value
            ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = getValidAccessToken()
            ?: return@withContext Result.failure(IllegalStateException("Session expired."))
        val userRes = fetchUserWithAccessToken(token)
        val userObj = userRes.getOrNull()
            ?: return@withContext Result.failure(userRes.exceptionOrNull() ?: IllegalStateException("Unable to load user."))
        val refreshed = parseUserIntoSession(
            userObj = userObj,
            accessToken = token,
            refreshToken = current.refreshToken,
            expiresAtEpochSec = current.expiresAtEpochSec
        )
        persistSession(refreshed)
        _session.value = refreshed
        Result.success(refreshed)
    }

    suspend fun refreshAccessToken(): Result<SupabaseSession> = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = _session.value ?: loadPersistedSession()
                ?: return@withContext Result.failure(IllegalStateException("No session to refresh."))
            try {
                val payload = JSONObject().apply { put("refresh_token", current.refreshToken) }
                val url = "${SupabaseConfig.projectUrl}/auth/v1/token?grant_type=refresh_token"
                val (ok, bodyStr) = executeAuthRequest("POST", url, payload)
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                val userObj = json?.optJSONObject("user")
                if (!ok || json == null || userObj == null) {
                    // Refresh token revoked/expired: clear local session cleanly
                    clearPersistedSession()
                    _session.value = null
                    _authBannerMessage.value = "Your session expired. Please sign in again."
                    return@withContext Result.failure(IllegalStateException("Session expired. Please sign in again."))
                }
                val newSession = parseSession(json, userObj)
                persistSession(newSession)
                _session.value = newSession
                Result.success(newSession)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Token refresh network failure", e)
                Result.failure(e)
            }
        }
    }

    /**
     * Permanently deletes the authenticated user via Supabase SECURITY DEFINER RPC `delete_own_account`.
     * Never uses a service_role key on the client.
     */
    suspend fun deleteAccount(): Result<Unit> = withContext(Dispatchers.IO) {
        val token = getValidAccessToken()
            ?: return@withContext Result.failure(IllegalStateException("Session expired. Please sign in again."))
        try {
            val url = "${SupabaseConfig.projectUrl}/rest/v1/rpc/delete_own_account"
            val (ok, bodyStr) = executeAuthRequest("POST", url, JSONObject(), bearerToken = token)
            if (!ok) {
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                val err = extractSupabaseError(json, bodyStr)
                val hint = if (err.contains("delete_own_account", ignoreCase = true) || err.contains("404")) {
                    "Run supabase/schema.sql in your Supabase SQL Editor to enable self-service account deletion."
                } else {
                    mapFriendlyAuthError(err)
                }
                return@withContext Result.failure(IllegalStateException(hint))
            }
            clearPersistedSession()
            _session.value = null
            _isPasswordRecoveryMode.value = false
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Failed to delete account."))
        }
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        val token = _session.value?.accessToken
        if (!token.isNullOrBlank() && SupabaseConfig.isConfigured) {
            runCatching {
                val url = "${SupabaseConfig.projectUrl}/auth/v1/logout"
                executeAuthRequest("POST", url, JSONObject(), bearerToken = token)
            }
        }
        clearPersistedSession()
        _session.value = null
        _isPasswordRecoveryMode.value = false
    }

    private fun fetchUserWithAccessToken(accessToken: String): Result<JSONObject> {
        return try {
            val req = Request.Builder()
                .url("${SupabaseConfig.projectUrl}/auth/v1/user")
                .addHeader("apikey", SupabaseConfig.publishableKey)
                .addHeader("Authorization", "Bearer $accessToken")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                if (resp.isSuccessful && json != null && json.optString("id").isNotBlank()) {
                    Result.success(json)
                } else {
                    Result.failure(IllegalStateException(mapFriendlyAuthError(extractSupabaseError(json, bodyStr))))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun executeAuthRequest(
        method: String,
        url: String,
        body: JSONObject,
        bearerToken: String? = null
    ): Pair<Boolean, String> {
        val reqBody = body.toString().toRequestBody(JSON_MEDIA_TYPE)
        val builder = Request.Builder()
            .url(url)
            .addHeader("apikey", SupabaseConfig.publishableKey)
            .addHeader("Content-Type", "application/json")
        if (!bearerToken.isNullOrBlank()) {
            builder.addHeader("Authorization", "Bearer $bearerToken")
        }
        when (method) {
            "PUT" -> builder.put(reqBody)
            else -> builder.post(reqBody)
        }
        httpClient.newCall(builder.build()).execute().use { resp ->
            return resp.isSuccessful to resp.body?.string().orEmpty()
        }
    }

    private fun parseSession(rootJson: JSONObject, userObj: JSONObject): SupabaseSession {
        val accessToken = rootJson.getString("access_token")
        val refreshToken = rootJson.getString("refresh_token")
        val expiresAt = rootJson.optLong("expires_at", 0L).takeIf { it > 0L }
            ?: ((System.currentTimeMillis() / 1000L) + rootJson.optLong("expires_in", 3600L))
        return parseUserIntoSession(userObj, accessToken, refreshToken, expiresAt)
    }

    private fun parseUserIntoSession(
        userObj: JSONObject,
        accessToken: String,
        refreshToken: String,
        expiresAtEpochSec: Long
    ): SupabaseSession {
        val id = userObj.getString("id")
        val email = userObj.optString("email").takeIf { it.isNotBlank() && it != "null" }
        val meta = userObj.optJSONObject("user_metadata")
        val displayName = meta?.optString("full_name")?.takeIf { it.isNotBlank() && it != "null" }
            ?: meta?.optString("name")?.takeIf { it.isNotBlank() && it != "null" }
            ?: email?.substringBefore("@")?.ifBlank { "User" }
            ?: "User"
        val photoUrl = meta?.optString("avatar_url")?.takeIf { it.isNotBlank() && it != "null" }
            ?: meta?.optString("picture")?.takeIf { it.isNotBlank() && it != "null" }
        val emailConfirmedAt = userObj.optString("email_confirmed_at").takeIf { it.isNotBlank() && it != "null" }
            ?: userObj.optString("confirmed_at").takeIf { it.isNotBlank() && it != "null" }
        val newEmail = userObj.optString("new_email").takeIf { it.isNotBlank() && it != "null" }
        return SupabaseSession(
            userId = id,
            email = email,
            displayName = displayName,
            photoUrl = photoUrl,
            emailVerified = emailConfirmedAt != null,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtEpochSec = expiresAtEpochSec,
            pendingNewEmail = newEmail
        )
    }

    private suspend fun persistSession(session: SupabaseSession) {
        try {
            val json = JSONObject().apply {
                put("userId", session.userId)
                put("email", session.email ?: JSONObject.NULL)
                put("displayName", session.displayName)
                put("photoUrl", session.photoUrl ?: JSONObject.NULL)
                put("emailVerified", session.emailVerified)
                put("accessToken", session.accessToken)
                put("refreshToken", session.refreshToken)
                put("expiresAtEpochSec", session.expiresAtEpochSec)
                put("pendingNewEmail", session.pendingNewEmail ?: JSONObject.NULL)
            }
            val oldKey = prefs.getString(KEY_VAULT_SESSION, null)
            val newKey = encryptedVault.saveEncrypted(json.toString().toByteArray(Charsets.UTF_8), prefix = "sb_sess")
            prefs.edit().putString(KEY_VAULT_SESSION, newKey).commit()
            if (oldKey != null && oldKey != newKey) {
                encryptedVault.deleteEncrypted(oldKey)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist encrypted Supabase session", e)
        }
    }

    private suspend fun loadPersistedSession(): SupabaseSession? {
        return try {
            val key = prefs.getString(KEY_VAULT_SESSION, null) ?: return null
            val bytes = encryptedVault.readDecrypted(key) ?: return null
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            val userId = json.optString("userId")
            val accessToken = json.optString("accessToken")
            val refreshToken = json.optString("refreshToken")
            if (userId.isBlank() || accessToken.isBlank() || refreshToken.isBlank()) return null
            SupabaseSession(
                userId = userId,
                email = json.optString("email").takeIf { it.isNotBlank() && it != "null" },
                displayName = json.optString("displayName").ifBlank { "User" },
                photoUrl = json.optString("photoUrl").takeIf { it.isNotBlank() && it != "null" },
                emailVerified = json.optBoolean("emailVerified", false),
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresAtEpochSec = json.optLong("expiresAtEpochSec", 0L),
                pendingNewEmail = json.optString("pendingNewEmail").takeIf { it.isNotBlank() && it != "null" }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load persisted Supabase session", e)
            null
        }
    }

    private suspend fun clearPersistedSession() {
        val oldKey = prefs.getString(KEY_VAULT_SESSION, null)
        prefs.edit().remove(KEY_VAULT_SESSION).commit()
        encryptedVault.deleteEncrypted(oldKey)
    }

    private fun extractSupabaseError(json: JSONObject?, rawBody: String): String {
        return json?.optString("msg")?.takeIf { it.isNotBlank() }
            ?: json?.optString("error_description")?.takeIf { it.isNotBlank() }
            ?: json?.optString("message")?.takeIf { it.isNotBlank() }
            ?: json?.optString("error")?.takeIf { it.isNotBlank() }
            ?: rawBody.take(240).ifBlank { "Authentication request failed." }
    }

    private fun mapFriendlyAuthError(raw: String): String {
        val lower = raw.lowercase()
        return when {
            "email not confirmed" in lower ->
                "Please verify your email address first. Check your inbox or tap Resend verification email."
            "invalid login credentials" in lower || "invalid_grant" in lower ->
                "Incorrect email or password. Please check your credentials and try again."
            "user already registered" in lower || "already exists" in lower ->
                "An account with this email already exists. Please sign in instead."
            "rate limit" in lower || "too many" in lower || "over_email_send_rate_limit" in lower ->
                "Too many attempts. Please wait a minute and try again."
            "expired" in lower || "otp_expired" in lower ->
                "This verification link has expired. Please request a new email."
            "same_password" in lower || "different from the old" in lower ->
                "Your new password must be different from your previous password."
            else -> raw
        }
    }

    private companion object {
        const val TAG = "SupabaseAuth"
        const val PREFS_NAME = "voller_supabase_auth"
        const val KEY_VAULT_SESSION = "encrypted_session_key"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
