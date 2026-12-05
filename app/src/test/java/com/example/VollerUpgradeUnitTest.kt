package com.example

import com.example.ai.VollerAiService
import com.example.data.model.ChatMessage
import com.example.supabase.AuthCallbackEvent
import com.example.supabase.AuthValidators
import com.example.supabase.SupabaseConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VollerUpgradeUnitTest {

    @Test
    fun emailValidation_acceptsValidAndRejectsInvalid() {
        assertTrue(AuthValidators.isValidEmail("user@voller.ai"))
        assertTrue(AuthValidators.isValidEmail("first.last+tag@domain.co.in"))
        assertFalse(AuthValidators.isValidEmail(""))
        assertFalse(AuthValidators.isValidEmail("not-an-email"))
        assertFalse(AuthValidators.isValidEmail("user@"))
        assertFalse(AuthValidators.isValidEmail("@domain.com"))
    }

    @Test
    fun passwordValidation_enforcesStrengthRules() {
        assertFalse(AuthValidators.validatePassword("short1A").isValid)
        assertFalse(AuthValidators.validatePassword("alllowercase123").isValid)
        assertFalse(AuthValidators.validatePassword("ALLUPPERCASE123").isValid)
        assertFalse(AuthValidators.validatePassword("NoNumbersHere").isValid)

        val good = AuthValidators.validatePassword("VollerAI123")
        assertTrue(good.isValid)
        assertEquals(3, good.score)
        assertEquals("Good", good.strengthLabel)

        val strong = AuthValidators.validatePassword("Voller+AI!2026")
        assertTrue(strong.isValid)
        assertEquals(4, strong.score)
        assertEquals("Strong", strong.strengthLabel)
    }

    @Test
    fun parseCallbackUri_handlesRecoverySessionTokens() {
        val uri = "vollerai://auth/callback#access_token=abc123&refresh_token=ref456&expires_in=3600&type=recovery"
        val event = AuthValidators.parseCallbackUri(uri)
        assertTrue(event is AuthCallbackEvent.SessionTokens)
        val tokens = event as AuthCallbackEvent.SessionTokens
        assertEquals("abc123", tokens.accessToken)
        assertEquals("ref456", tokens.refreshToken)
        assertEquals(3600L, tokens.expiresInSeconds)
        assertEquals("recovery", tokens.type)
    }

    @Test
    fun parseCallbackUri_handlesTokenHashSignup() {
        val uri = "vollerai://auth/callback?token_hash=hash_xyz&type=signup"
        val event = AuthValidators.parseCallbackUri(uri)
        assertTrue(event is AuthCallbackEvent.TokenHashVerification)
        val verify = event as AuthCallbackEvent.TokenHashVerification
        assertEquals("hash_xyz", verify.tokenHash)
        assertEquals("signup", verify.type)
    }

    @Test
    fun parseCallbackUri_handlesExpiredLinkErrors() {
        val uri = "vollerai://auth/callback#error=access_denied&error_code=otp_expired&error_description=Email+link+is+invalid+or+has+expired"
        val event = AuthValidators.parseCallbackUri(uri)
        assertTrue(event is AuthCallbackEvent.Error)
        val err = event as AuthCallbackEvent.Error
        assertTrue(err.isExpired)
        assertEquals("otp_expired", err.code)
    }

    @Test
    fun parseCallbackUri_ignoresUnrelatedSchemes() {
        assertNull(AuthValidators.parseCallbackUri("https://example.com/auth"))
    }

    @Test
    fun supabaseConfig_rejectsPlaceholdersAndSecretKeys() {
        assertFalse(SupabaseConfig.isValidConfig("https://mwaojqqispdbwyxkdviy.supabase.co", "YOUR_SUPABASE_PUBLISHABLE_KEY"))
        assertFalse(SupabaseConfig.isValidConfig("https://mwaojqqispdbwyxkdviy.supabase.co", ""))
        assertFalse(SupabaseConfig.isValidConfig("https://mwaojqqispdbwyxkdviy.supabase.co", "sb_secret_never_allow_in_client"))
        assertFalse(SupabaseConfig.isValidConfig("http://insecure.supabase.co", "sb_publishable_valid_key_12345"))
        assertTrue(SupabaseConfig.isValidConfig("https://mwaojqqispdbwyxkdviy.supabase.co", "sb_publishable_valid_key_12345"))
    }

    @Test
    fun sanitizeHistoryTurns_enforcesGeminiRoleAlternation() {
        val messyHistory = listOf(
            ChatMessage(id = "0", role = "model", content = "Orphan leading model", sequence = 0),
            ChatMessage(id = "1", role = "user", content = "Hello", sequence = 1),
            ChatMessage(id = "2", role = "user", content = "Second user turn", sequence = 2),
            ChatMessage(id = "3", role = "model", content = "Reply 1", sequence = 3),
            ChatMessage(id = "4", role = "model", content = "", sequence = 4),
            ChatMessage(id = "5", role = "model", content = "Reply 2", sequence = 5),
            ChatMessage(id = "6", role = "user", content = "Trailing failed user turn", sequence = 6)
        )

        val sanitized = VollerAiService.sanitizeHistoryTurns(messyHistory, limit = 20)
        assertEquals(2, sanitized.size)
        assertEquals("user", sanitized[0].first)
        assertEquals("Hello\n\nSecond user turn", sanitized[0].second)
        assertEquals("model", sanitized[1].first)
        assertEquals("Reply 1\n\nReply 2", sanitized[1].second)
    }

    @Test
    fun supabaseDefaultPublicConfig_isReadyOutOfTheBox() {
        assertTrue(SupabaseConfig.isConfigured)
        assertEquals("https://mwaojqqispdbwyxkdviy.supabase.co", SupabaseConfig.projectUrl)
        assertTrue(SupabaseConfig.publishableKey.startsWith("sb_publishable_"))
    }

    @Test
    fun mapFriendlyAiError_preservesRootAppCheckDiagnostic() {
        val wrapped = IllegalStateException("App Check error", RuntimeException("HTTP 403 App attestation failed"))
        val mapped = VollerAiService.mapFriendlyAiError(wrapped)
        assertTrue(mapped.contains("HTTP 403 App attestation failed"))
    }
}
