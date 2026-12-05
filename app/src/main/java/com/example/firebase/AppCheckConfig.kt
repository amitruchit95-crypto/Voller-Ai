package com.example.firebase

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.BuildConfig
import com.example.R
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory
import java.util.UUID

private const val TAG = "AppCheckInit"

// App Check contract keys defined by the Firebase SDK and runtime harness.
private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"

@Volatile
private var appCheckInstalled: Boolean = false

@Volatile
var activeAppCheckProvider: String = "uninitialized"
    private set

@Volatile
var localDebugAppCheckToken: String? = null
    private set

fun configureAppCheck(context: Context, intent: Intent?) {
    try {
        val appContext = context.applicationContext
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            FirebaseApp.initializeApp(appContext)
        }

        val incomingDebugToken = if (BuildConfig.DEBUG) {
            intent?.getStringExtra(DEBUG_TOKEN_EXTRA)?.trim()
        } else {
            null
        }

        // Avoid redundant provider re-installation on Activity recreation unless a fresh debug token arrived
        if (appCheckInstalled && incomingDebugToken.isNullOrEmpty()) {
            return
        }

        if (BuildConfig.DEBUG) {
            val persistenceKey = FirebaseApp.getInstance().persistenceKey
            val prefs = appContext.getSharedPreferences(
                "$DEBUG_STORE_PREFIX$persistenceKey",
                Context.MODE_PRIVATE
            )

            val activeToken = if (!incomingDebugToken.isNullOrEmpty()) {
                // CRITICAL: Synchronous commit() ensures the debug token is persisted before DebugAppCheckProviderFactory reads it.
                prefs.edit()
                    .putString(DEBUG_SECRET_KEY, incomingDebugToken)
                    .commit()
                activeAppCheckProvider = "debug-intent"
                Log.d(TAG, "App Check debug secret configured from launch Intent extra.")
                incomingDebugToken
            } else {
                val existing = prefs.getString(DEBUG_SECRET_KEY, null)?.trim()
                if (!existing.isNullOrEmpty()) {
                    activeAppCheckProvider = "debug-local"
                    existing
                } else {
                    val generated = UUID.randomUUID().toString()
                    prefs.edit()
                        .putString(DEBUG_SECRET_KEY, generated)
                        .commit()
                    activeAppCheckProvider = "debug-local"
                    Log.w(TAG, "Generated local App Check debug secret for physical debug device.")
                    generated
                }
            }

            localDebugAppCheckToken = activeToken
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
            appCheckInstalled = true
            Log.d(TAG, "DebugAppCheckProviderFactory installed ($activeAppCheckProvider).")
        } else {
            localDebugAppCheckToken = null
            if (installRecaptchaProvider(appContext)) {
                appCheckInstalled = true
                activeAppCheckProvider = "recaptcha-release"
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to initialize Firebase App Check", e)
    }
}

private fun installRecaptchaProvider(context: Context): Boolean {
    val resId = context.resources.getIdentifier(
        RECAPTCHA_SITE_KEY_RES,
        "string",
        context.packageName
    )
    val siteKey = when {
        resId != 0 -> runCatching { context.getString(resId) }.getOrNull()
        else -> runCatching { context.getString(R.string.recaptcha_site_key) }.getOrNull()
    }.orEmpty().trim()

    if (siteKey.isNotBlank()) {
        FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
            RecaptchaAppCheckProviderFactory.getInstance(siteKey)
        )
        Log.d(TAG, "RecaptchaAppCheckProviderFactory installed.")
        return true
    } else {
        Log.e(TAG, "recaptcha_site_key string resource is missing or blank.")
    }
    return false
}
