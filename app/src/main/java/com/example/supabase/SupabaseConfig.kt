package com.example.supabase

import com.example.BuildConfig

/**
 * Central Supabase public client configuration sourced from BuildConfig.
 * Only public publishable keys are permitted here — PostgreSQL Row Level Security (RLS)
 * protects all user data. Never place service_role or sb_secret_* keys in the Android app.
 */
object SupabaseConfig {
    const val REDIRECT_URL: String = "vollerai://auth/callback"
    const val STORAGE_BUCKET: String = "voller-media"

    val projectUrl: String
        get() = BuildConfig.SUPABASE_PROJECT_URL.trim().trimEnd('/')

    val publishableKey: String
        get() = BuildConfig.SUPABASE_PUBLIC_KEY.trim()

    val isConfigured: Boolean
        get() = isValidConfig(projectUrl, publishableKey)

    fun isValidConfig(url: String, key: String): Boolean {
        val cleanUrl = url.trim().trimEnd('/')
        val cleanKey = key.trim()
        if (!cleanUrl.startsWith("https://") || cleanUrl.length < 15) return false
        if (cleanKey.isBlank()) return false
        if (cleanKey.startsWith("YOUR_") || cleanKey.contains("PLACEHOLDER", ignoreCase = true)) return false
        // Guardrail: never allow a service_role or secret key in the client app
        if (cleanKey.startsWith("sb_secret_") || cleanKey.contains("service_role", ignoreCase = true)) return false
        return true
    }

    fun missingConfigMessage(): String =
        "Supabase configuration is invalid. Verify SUPABASE_PROJECT_URL and SUPABASE_PUBLIC_KEY."
}
