package com.example.supabase

import java.net.URLDecoder

data class PasswordValidationResult(
    val isValid: Boolean,
    val score: Int, // 0..4
    val errorMessage: String? = null
) {
    val strengthLabel: String
        get() = when {
            score >= 4 -> "Strong"
            score == 3 -> "Good"
            score == 2 -> "Fair"
            else -> "Weak"
        }
}

sealed interface AuthCallbackEvent {
    data class SessionTokens(
        val accessToken: String,
        val refreshToken: String,
        val expiresInSeconds: Long,
        val type: String
    ) : AuthCallbackEvent

    data class TokenHashVerification(
        val tokenHash: String,
        val type: String
    ) : AuthCallbackEvent

    data class Error(
        val code: String,
        val description: String,
        val isExpired: Boolean
    ) : AuthCallbackEvent
}

object AuthValidators {
    private val EMAIL_REGEX = Regex(
        "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$"
    )

    fun isValidEmail(email: String): Boolean {
        val trimmed = email.trim()
        return trimmed.length in 5..160 && EMAIL_REGEX.matches(trimmed)
    }

    fun validatePassword(password: String): PasswordValidationResult {
        var score = 0
        if (password.length >= 8) score++
        if (password.any { it.isUpperCase() } && password.any { it.isLowerCase() }) score++
        if (password.any { it.isDigit() }) score++
        if (password.any { !it.isLetterOrDigit() } || password.length >= 12) score++

        return when {
            password.length < 8 -> PasswordValidationResult(
                isValid = false,
                score = score,
                errorMessage = "Password must be at least 8 characters long."
            )
            !password.any { it.isUpperCase() } || !password.any { it.isLowerCase() } -> PasswordValidationResult(
                isValid = false,
                score = score,
                errorMessage = "Password must include both uppercase and lowercase letters."
            )
            !password.any { it.isDigit() } -> PasswordValidationResult(
                isValid = false,
                score = score,
                errorMessage = "Password must include at least one number."
            )
            else -> PasswordValidationResult(isValid = true, score = score)
        }
    }

    /**
     * Parses Supabase deep link callbacks of the form:
     * - vollerai://auth/callback#access_token=...&refresh_token=...&expires_in=3600&type=recovery
     * - vollerai://auth/callback?token_hash=...&type=signup
     * - vollerai://auth/callback#error=access_denied&error_code=otp_expired&error_description=...
     */
    fun parseCallbackUri(rawUri: String): AuthCallbackEvent? {
        if (!rawUri.startsWith("vollerai://auth/callback", ignoreCase = true)) return null

        val params = linkedMapOf<String, String>()
        val afterPrefix = rawUri.substringAfter("vollerai://auth/callback", "")
        val queryPart = afterPrefix.substringAfter("?", "").substringBefore("#")
        val fragmentPart = afterPrefix.substringAfter("#", "")

        parseParams(queryPart, params)
        parseParams(fragmentPart, params)

        val error = params["error"] ?: params["error_code"]
        if (!error.isNullOrBlank()) {
            val errorCode = params["error_code"] ?: error
            val desc = params["error_description"]?.replace('+', ' ')?.ifBlank { null }
                ?: "Verification link is invalid or has expired."
            val expired = errorCode.contains("expired", ignoreCase = true) ||
                desc.contains("expired", ignoreCase = true)
            return AuthCallbackEvent.Error(
                code = errorCode,
                description = desc,
                isExpired = expired
            )
        }

        val accessToken = params["access_token"]
        val refreshToken = params["refresh_token"]
        if (!accessToken.isNullOrBlank() && !refreshToken.isNullOrBlank()) {
            val expiresIn = params["expires_in"]?.toLongOrNull() ?: 3600L
            val type = params["type"] ?: "signup"
            return AuthCallbackEvent.SessionTokens(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresInSeconds = expiresIn,
                type = type
            )
        }

        val tokenHash = params["token_hash"]
        if (!tokenHash.isNullOrBlank()) {
            val type = params["type"] ?: "email"
            return AuthCallbackEvent.TokenHashVerification(
                tokenHash = tokenHash,
                type = type
            )
        }

        return null
    }

    private fun parseParams(encoded: String, dest: MutableMap<String, String>) {
        if (encoded.isBlank()) return
        for (pair in encoded.split("&")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = decodePart(pair.substring(0, idx))
            val v = decodePart(pair.substring(idx + 1))
            if (k.isNotBlank()) dest[k] = v
        }
    }

    private fun decodePart(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
}
