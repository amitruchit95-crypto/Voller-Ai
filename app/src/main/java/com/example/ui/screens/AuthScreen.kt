package com.example.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import com.example.R
import com.example.auth.attemptAutoSignIn
import com.example.auth.onGoogleSignInClicked
import com.example.supabase.AuthValidators
import com.example.supabase.SignUpOutcome
import com.example.supabase.SupabaseAuthManager
import com.example.ui.components.VollerBrandMark
import kotlinx.coroutines.launch

private enum class AuthScreenMode {
    SIGN_IN,
    SIGN_UP,
    VERIFICATION_PENDING,
    FORGOT_PASSWORD,
    RESET_PASSWORD
}

@Composable
fun AuthScreen(
    supabaseAuth: SupabaseAuthManager,
    isPasswordRecoveryMode: Boolean,
    authBannerMessage: String?,
    expiredCallbackError: String?,
    onClearBanner: () -> Unit,
    onAuthSuccess: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    var mode by rememberSaveable { mutableStateOf(AuthScreenMode.SIGN_IN) }
    var isGoogleLoading by remember { mutableStateOf(false) }
    var isEmailLoading by remember { mutableStateOf(false) }
    var isCheckingSession by remember { mutableStateOf(!isPasswordRecoveryMode) }

    var email by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var confirmVisible by remember { mutableStateOf(false) }

    var pendingVerificationEmail by rememberSaveable { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var infoMessage by remember { mutableStateOf<String?>(null) }
    var showInlineResend by remember { mutableStateOf(false) }

    LaunchedEffect(isPasswordRecoveryMode) {
        if (isPasswordRecoveryMode) {
            mode = AuthScreenMode.RESET_PASSWORD
            isCheckingSession = false
            password = ""
            confirmPassword = ""
            errorMessage = null
        }
    }

    LaunchedEffect(Unit) {
        if (!isPasswordRecoveryMode) {
            val restored = supabaseAuth.restoreSession()
            if (restored != null) {
                isCheckingSession = false
                onAuthSuccess()
                return@LaunchedEffect
            }
            attemptAutoSignIn(
                context = context,
                credentialManager = credentialManager,
                onAuthSuccess = {
                    isCheckingSession = false
                    onAuthSuccess()
                },
                onUnauthenticated = {
                    isCheckingSession = false
                },
                scope = scope,
                supabaseAuth = supabaseAuth
            )
        }
    }

    val anyLoading = isGoogleLoading || isEmailLoading || isCheckingSession

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 28.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Preserved VOLLER+ AI logo & branding (privacy/encryption footer cleanly removed)
                VollerBrandMark(size = 64.dp)

                Spacer(modifier = Modifier.height(20.dp))

                Text(
                    text = stringResource(R.string.brand_wordmark),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = MaterialTheme.colorScheme.onBackground
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.auth_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(28.dp))

                // Deep-link verification / recovery banners
                if (!expiredCallbackError.isNullOrBlank()) {
                    AuthAlertBox(
                        text = expiredCallbackError,
                        isError = true,
                        actionLabel = if (email.isNotBlank() || pendingVerificationEmail.isNotBlank()) "Resend link" else null,
                        onAction = {
                            val target = pendingVerificationEmail.ifBlank { email.trim() }
                            if (target.isNotBlank() && !isEmailLoading) {
                                isEmailLoading = true
                                scope.launch {
                                    supabaseAuth.resendVerificationEmail(target)
                                        .onSuccess {
                                            onClearBanner()
                                            infoMessage = "New verification email sent to $target."
                                        }
                                        .onFailure { errorMessage = it.message }
                                    isEmailLoading = false
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                }

                if (!authBannerMessage.isNullOrBlank()) {
                    AuthAlertBox(text = authBannerMessage, isError = false)
                    Spacer(modifier = Modifier.height(14.dp))
                }

                AnimatedContent(
                    targetState = mode,
                    transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                    label = "auth_mode_transition"
                ) { activeMode ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        when (activeMode) {
                            AuthScreenMode.SIGN_IN -> {
                                // Preserved Primary Continue with Google Button
                                Button(
                                    onClick = {
                                        if (anyLoading) return@Button
                                        errorMessage = null
                                        infoMessage = null
                                        showInlineResend = false
                                        onClearBanner()
                                        isGoogleLoading = true
                                        onGoogleSignInClicked(
                                            context = context,
                                            credentialManager = credentialManager,
                                            onAuthSuccess = {
                                                isGoogleLoading = false
                                                onAuthSuccess()
                                            },
                                            onAuthError = { msg ->
                                                isGoogleLoading = false
                                                errorMessage = msg
                                            },
                                            scope = scope,
                                            onAuthCancelled = { isGoogleLoading = false },
                                            supabaseAuth = supabaseAuth
                                        )
                                    },
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(16.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(54.dp)
                                        .testTag("google_sign_in_button")
                                ) {
                                    if (isGoogleLoading || isCheckingSession) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(20.dp),
                                            color = MaterialTheme.colorScheme.onPrimary,
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Text(
                                            text = if (isCheckingSession) "Restoring session..." else "Signing in...",
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Outlined.VerifiedUser,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text(
                                            text = stringResource(R.string.continue_with_google),
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(18.dp))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    HorizontalDivider(
                                        modifier = Modifier.weight(1f),
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                    Text(
                                        text = "or continue with email",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier.weight(1f),
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }

                                Spacer(modifier = Modifier.height(16.dp))

                                OutlinedTextField(
                                    value = email,
                                    onValueChange = {
                                        email = it
                                        errorMessage = null
                                        showInlineResend = false
                                    },
                                    label = { Text("Email address") },
                                    singleLine = true,
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(14.dp),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Email,
                                        imeAction = ImeAction.Next
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("auth_email_input")
                                )

                                Spacer(modifier = Modifier.height(10.dp))

                                OutlinedTextField(
                                    value = password,
                                    onValueChange = {
                                        password = it
                                        errorMessage = null
                                    },
                                    label = { Text("Password") },
                                    singleLine = true,
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(14.dp),
                                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(
                                            onClick = { passwordVisible = !passwordVisible },
                                            modifier = Modifier.testTag("toggle_password_visibility")
                                        ) {
                                            Icon(
                                                imageVector = if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                                contentDescription = if (passwordVisible) "Hide password" else "Show password"
                                            )
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        imeAction = ImeAction.Done
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onDone = {
                                            if (!anyLoading) {
                                                errorMessage = null
                                                infoMessage = null
                                                showInlineResend = false
                                                isEmailLoading = true
                                                scope.launch {
                                                    val res = supabaseAuth.signInWithEmail(email, password)
                                                    isEmailLoading = false
                                                    res.onSuccess {
                                                        password = ""
                                                        onAuthSuccess()
                                                    }.onFailure { err ->
                                                        val msg = err.message ?: "Sign in failed."
                                                        errorMessage = msg
                                                        if (msg.contains("verify your email", ignoreCase = true)) {
                                                            showInlineResend = true
                                                            pendingVerificationEmail = email.trim().lowercase()
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("auth_password_input")
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(
                                        onClick = {
                                            errorMessage = null
                                            infoMessage = null
                                            showInlineResend = false
                                            mode = AuthScreenMode.FORGOT_PASSWORD
                                        },
                                        enabled = !anyLoading,
                                        modifier = Modifier.testTag("forgot_password_button")
                                    ) {
                                        Text("Forgot password?", style = MaterialTheme.typography.labelMedium)
                                    }
                                }

                                Spacer(modifier = Modifier.height(6.dp))

                                OutlinedButton(
                                    onClick = {
                                        if (anyLoading) return@OutlinedButton
                                        errorMessage = null
                                        infoMessage = null
                                        showInlineResend = false
                                        onClearBanner()
                                        isEmailLoading = true
                                        scope.launch {
                                            val res = supabaseAuth.signInWithEmail(email, password)
                                            isEmailLoading = false
                                            res.onSuccess {
                                                password = ""
                                                onAuthSuccess()
                                            }.onFailure { err ->
                                                val msg = err.message ?: "Sign in failed."
                                                errorMessage = msg
                                                if (msg.contains("verify your email", ignoreCase = true)) {
                                                    showInlineResend = true
                                                    pendingVerificationEmail = email.trim().lowercase()
                                                }
                                            }
                                        }
                                    },
                                    enabled = !anyLoading && email.isNotBlank() && password.isNotBlank(),
                                    shape = RoundedCornerShape(16.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("email_sign_in_button")
                                ) {
                                    if (isEmailLoading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text("Signing in...", style = MaterialTheme.typography.labelLarge)
                                    } else {
                                        Text("Sign In with Email", style = MaterialTheme.typography.labelLarge)
                                    }
                                }

                                Spacer(modifier = Modifier.height(12.dp))

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = "New to Voller+ AI?",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(
                                        onClick = {
                                            errorMessage = null
                                            infoMessage = null
                                            showInlineResend = false
                                            password = ""
                                            confirmPassword = ""
                                            mode = AuthScreenMode.SIGN_UP
                                        },
                                        enabled = !anyLoading,
                                        modifier = Modifier.testTag("switch_to_sign_up_button")
                                    ) {
                                        Text("Create Account", style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }

                            AuthScreenMode.SIGN_UP -> {
                                Text(
                                    text = "Create your account",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Spacer(modifier = Modifier.height(14.dp))

                                OutlinedTextField(
                                    value = displayName,
                                    onValueChange = { displayName = it },
                                    label = { Text("Full name") },
                                    singleLine = true,
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("signup_name_input")
                                )
                                Spacer(modifier = Modifier.height(10.dp))

                                OutlinedTextField(
                                    value = email,
                                    onValueChange = {
                                        email = it
                                        errorMessage = null
                                    },
                                    label = { Text("Email address") },
                                    singleLine = true,
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(14.dp),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Email,
                                        imeAction = ImeAction.Next
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("signup_email_input")
                                )
                                Spacer(modifier = Modifier.height(10.dp))

                                val pwValidation = remember(password) { AuthValidators.validatePassword(password) }
                                OutlinedTextField(
                                    value = password,
                                    onValueChange = {
                                        password = it
                                        errorMessage = null
                                    },
                                    label = { Text("Password") },
                                    singleLine = true,
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(14.dp),
                                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                            Icon(
                                                imageVector = if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                                contentDescription = if (passwordVisible) "Hide password" else "Show password"
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("signup_password_input")
                                )
                                if (password.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    PasswordStrengthMeter(score = pwValidation.score, label = pwValidation.strengthLabel)
                                }
                                Spacer(modifier = Modifier.height(10.dp))

                                OutlinedTextField(
                                    value = confirmPassword,
                                    onValueChange = {
                                        confirmPassword = it
                                        errorMessage = null
                                    },
                                    label = { Text("Confirm password") },
                                    singleLine = true,
                                    enabled = !anyLoading,
                                    isError = confirmPassword.isNotEmpty() && confirmPassword != password,
                                    shape = RoundedCornerShape(14.dp),
                                    visualTransformation = if (confirmVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { confirmVisible = !confirmVisible }) {
                                            Icon(
                                                imageVector = if (confirmVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                                contentDescription = if (confirmVisible) "Hide confirm password" else "Show confirm password"
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("signup_confirm_password_input")
                                )

                                Spacer(modifier = Modifier.height(18.dp))

                                Button(
                                    onClick = {
                                        if (anyLoading) return@Button
                                        errorMessage = null
                                        infoMessage = null
                                        if (!AuthValidators.isValidEmail(email)) {
                                            errorMessage = "Please enter a valid email address."
                                            return@Button
                                        }
                                        if (!pwValidation.isValid) {
                                            errorMessage = pwValidation.errorMessage
                                            return@Button
                                        }
                                        if (password != confirmPassword) {
                                            errorMessage = "Passwords do not match."
                                            return@Button
                                        }
                                        isEmailLoading = true
                                        scope.launch {
                                            val res = supabaseAuth.signUpWithEmail(email, password, displayName)
                                            isEmailLoading = false
                                            res.onSuccess { outcome ->
                                                password = ""
                                                confirmPassword = ""
                                                when (outcome) {
                                                    is SignUpOutcome.SignedIn -> onAuthSuccess()
                                                    is SignUpOutcome.VerificationRequired -> {
                                                        pendingVerificationEmail = outcome.email
                                                        infoMessage = outcome.message
                                                        mode = AuthScreenMode.VERIFICATION_PENDING
                                                    }
                                                }
                                            }.onFailure { err ->
                                                errorMessage = err.message ?: "Registration failed."
                                            }
                                        }
                                    },
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("signup_submit_button")
                                ) {
                                    if (isEmailLoading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            color = MaterialTheme.colorScheme.onPrimary,
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text("Creating account...")
                                    } else {
                                        Text("Create Account", style = MaterialTheme.typography.labelLarge)
                                    }
                                }

                                Spacer(modifier = Modifier.height(10.dp))

                                TextButton(
                                    onClick = {
                                        errorMessage = null
                                        infoMessage = null
                                        mode = AuthScreenMode.SIGN_IN
                                    },
                                    enabled = !anyLoading
                                ) {
                                    Text("Already have an account? Sign In")
                                }
                            }

                            AuthScreenMode.VERIFICATION_PENDING -> {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(20.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.MarkEmailRead,
                                            contentDescription = null,
                                            modifier = Modifier.size(36.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = "Verify your email",
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                        Text(
                                            text = "We sent a verification link to $pendingVerificationEmail. Open the link on this device to complete registration.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        OutlinedButton(
                                            onClick = {
                                                if (isEmailLoading) return@OutlinedButton
                                                errorMessage = null
                                                infoMessage = null
                                                isEmailLoading = true
                                                scope.launch {
                                                    val res = supabaseAuth.resendVerificationEmail(pendingVerificationEmail)
                                                    isEmailLoading = false
                                                    res.onSuccess {
                                                        infoMessage = "Verification email resent to $pendingVerificationEmail."
                                                    }.onFailure { err ->
                                                        errorMessage = err.message ?: "Unable to resend verification email."
                                                    }
                                                }
                                            },
                                            enabled = !isEmailLoading,
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(48.dp)
                                                .testTag("resend_verification_button")
                                        ) {
                                            Text(if (isEmailLoading) "Sending..." else "Resend Verification Email")
                                        }
                                        TextButton(
                                            onClick = {
                                                errorMessage = null
                                                infoMessage = null
                                                mode = AuthScreenMode.SIGN_IN
                                            }
                                        ) {
                                            Text("Back to Sign In")
                                        }
                                    }
                                }
                            }

                            AuthScreenMode.FORGOT_PASSWORD -> {
                                Text(
                                    text = "Reset your password",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Enter your registered email to receive a secure password reset link.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(16.dp))

                                OutlinedTextField(
                                    value = email,
                                    onValueChange = {
                                        email = it
                                        errorMessage = null
                                    },
                                    label = { Text("Registered email") },
                                    singleLine = true,
                                    enabled = !anyLoading,
                                    shape = RoundedCornerShape(14.dp),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Email,
                                        imeAction = ImeAction.Done
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("forgot_email_input")
                                )
                                Spacer(modifier = Modifier.height(16.dp))

                                Button(
                                    onClick = {
                                        if (anyLoading) return@Button
                                        errorMessage = null
                                        infoMessage = null
                                        isEmailLoading = true
                                        scope.launch {
                                            val res = supabaseAuth.sendPasswordResetEmail(email)
                                            isEmailLoading = false
                                            res.onSuccess {
                                                infoMessage = "Password reset link sent to ${email.trim()}. Open the link on this device to set a new password."
                                            }.onFailure { err ->
                                                errorMessage = err.message ?: "Failed to send reset link."
                                            }
                                        }
                                    },
                                    enabled = !anyLoading && email.isNotBlank(),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("send_reset_email_button")
                                ) {
                                    Text(if (isEmailLoading) "Sending reset link..." else "Send Reset Link")
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                                TextButton(
                                    onClick = {
                                        errorMessage = null
                                        infoMessage = null
                                        mode = AuthScreenMode.SIGN_IN
                                    },
                                    enabled = !anyLoading
                                ) {
                                    Text("Back to Sign In")
                                }
                            }

                            AuthScreenMode.RESET_PASSWORD -> {
                                val pwValidation = remember(password) { AuthValidators.validatePassword(password) }
                                Text(
                                    text = "Set a new password",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Spacer(modifier = Modifier.height(14.dp))

                                OutlinedTextField(
                                    value = password,
                                    onValueChange = {
                                        password = it
                                        errorMessage = null
                                    },
                                    label = { Text("New password") },
                                    singleLine = true,
                                    enabled = !isEmailLoading,
                                    shape = RoundedCornerShape(14.dp),
                                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                            Icon(
                                                imageVector = if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                                contentDescription = null
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("reset_new_password_input")
                                )
                                if (password.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    PasswordStrengthMeter(score = pwValidation.score, label = pwValidation.strengthLabel)
                                }
                                Spacer(modifier = Modifier.height(10.dp))

                                OutlinedTextField(
                                    value = confirmPassword,
                                    onValueChange = {
                                        confirmPassword = it
                                        errorMessage = null
                                    },
                                    label = { Text("Confirm new password") },
                                    singleLine = true,
                                    enabled = !isEmailLoading,
                                    isError = confirmPassword.isNotEmpty() && confirmPassword != password,
                                    shape = RoundedCornerShape(14.dp),
                                    visualTransformation = if (confirmVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { confirmVisible = !confirmVisible }) {
                                            Icon(
                                                imageVector = if (confirmVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                                contentDescription = null
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("reset_confirm_password_input")
                                )
                                Spacer(modifier = Modifier.height(16.dp))

                                Button(
                                    onClick = {
                                        if (isEmailLoading) return@Button
                                        errorMessage = null
                                        if (!pwValidation.isValid) {
                                            errorMessage = pwValidation.errorMessage
                                            return@Button
                                        }
                                        if (password != confirmPassword) {
                                            errorMessage = "Passwords do not match."
                                            return@Button
                                        }
                                        isEmailLoading = true
                                        scope.launch {
                                            val res = supabaseAuth.updatePassword(password)
                                            isEmailLoading = false
                                            res.onSuccess {
                                                password = ""
                                                confirmPassword = ""
                                                onClearBanner()
                                                onAuthSuccess()
                                            }.onFailure { err ->
                                                errorMessage = err.message ?: "Failed to update password."
                                            }
                                        }
                                    },
                                    enabled = !isEmailLoading,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("reset_password_submit_button")
                                ) {
                                    Text(if (isEmailLoading) "Updating password..." else "Update Password")
                                }
                            }
                        }
                    }
                }

                if (infoMessage != null) {
                    Spacer(modifier = Modifier.height(14.dp))
                    AuthAlertBox(text = infoMessage.orEmpty(), isError = false)
                }

                if (errorMessage != null) {
                    Spacer(modifier = Modifier.height(14.dp))
                    AuthAlertBox(
                        text = errorMessage.orEmpty(),
                        isError = true,
                        actionLabel = if (showInlineResend) "Resend verification email" else null,
                        onAction = {
                            val target = pendingVerificationEmail.ifBlank { email.trim().lowercase() }
                            if (target.isNotBlank() && !isEmailLoading) {
                                isEmailLoading = true
                                scope.launch {
                                    supabaseAuth.resendVerificationEmail(target)
                                        .onSuccess {
                                            showInlineResend = false
                                            errorMessage = null
                                            infoMessage = "Verification email resent to $target."
                                        }
                                        .onFailure { err ->
                                            errorMessage = err.message ?: "Unable to resend verification email."
                                        }
                                    isEmailLoading = false
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PasswordStrengthMeter(score: Int, label: String) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        LinearProgressIndicator(
            progress = { (score / 4f).coerceIn(0.15f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp)),
            color = if (score >= 3) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
        Text(
            text = "Password strength: $label (8+ chars, upper, lower, number)",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun AuthAlertBox(
    text: String,
    isError: Boolean,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(
            1.dp,
            if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.25f) else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
            )
            if (actionLabel != null && onAction != null) {
                TextButton(
                    onClick = onAction,
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}
