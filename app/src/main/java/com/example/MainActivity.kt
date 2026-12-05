package com.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.ai.VollerAiService
import com.example.auth.authStateFlow
import com.example.auth.performSignOut
import com.example.data.model.AppDestination
import com.example.data.model.UiState
import com.example.data.repository.VollerDataStore
import com.example.data.repository.VollerRepository
import com.example.firebase.configureAppCheck
import com.example.media.AttachmentProcessor
import com.example.security.EncryptedVault
import com.example.supabase.SupabaseAuthManager
import com.example.supabase.SupabaseDataRepository
import com.example.ui.components.AttachmentBottomSheet
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.ChatScreen
import com.example.ui.screens.ImagesScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.LiveVoiceScreen
import com.example.ui.screens.ProjectsScreen
import com.example.ui.screens.ScheduledScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SidebarDrawerContent
import com.example.ui.theme.VollerTheme
import com.example.ui.viewmodel.VollerViewModel
import com.example.voice.VoiceEngine
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {

    private lateinit var encryptedVault: EncryptedVault
    private lateinit var supabaseAuth: SupabaseAuthManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Mandatory Firebase App Check wiring before any Compose UI, ViewModel, or Firebase call
        configureAppCheck(this, intent)

        encryptedVault = EncryptedVault(applicationContext)
        supabaseAuth = SupabaseAuthManager(applicationContext, encryptedVault)
        handleIncomingAuthIntent(intent)

        enableEdgeToEdge()
        setContent {
            VollerAppRoot(
                supabaseAuth = supabaseAuth,
                encryptedVault = encryptedVault
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra("FIREBASE_APPCHECK_DEBUG_TOKEN")) {
            configureAppCheck(this, intent)
        }
        handleIncomingAuthIntent(intent)
    }

    private fun handleIncomingAuthIntent(intent: Intent?) {
        val dataUri = intent?.data ?: return
        if (dataUri.scheme == "vollerai") {
            lifecycleScope.launch {
                supabaseAuth.handleAuthCallbackUri(dataUri)
            }
        }
    }
}

@Composable
private fun VollerAppRoot(
    supabaseAuth: SupabaseAuthManager,
    encryptedVault: EncryptedVault
) {
    val firebaseAuth = Firebase.auth
    val firebaseUser by firebaseAuth.authStateFlow().collectAsStateWithLifecycle(initialValue = firebaseAuth.currentUser)
    val supabaseSession by supabaseAuth.session.collectAsStateWithLifecycle()
    val isPasswordRecoveryMode by supabaseAuth.isPasswordRecoveryMode.collectAsStateWithLifecycle()
    val authBannerMessage by supabaseAuth.authBannerMessage.collectAsStateWithLifecycle()
    val expiredCallbackError by supabaseAuth.expiredCallbackError.collectAsStateWithLifecycle()

    // Restore persisted Supabase session on cold start even if Firebase user is null
    LaunchedEffect(Unit) {
        if (supabaseSession == null) {
            supabaseAuth.restoreSession()
        }
    }

    val sbSession = supabaseSession
    val fbUser = firebaseUser
    val showAuthScreen = isPasswordRecoveryMode || (sbSession == null && fbUser == null)

    if (showAuthScreen) {
        VollerTheme(themeMode = "system") {
            AuthScreen(
                supabaseAuth = supabaseAuth,
                isPasswordRecoveryMode = isPasswordRecoveryMode,
                authBannerMessage = authBannerMessage,
                expiredCallbackError = expiredCallbackError,
                onClearBanner = supabaseAuth::clearBanner,
                onAuthSuccess = {}
            )
        }
    } else {
        val activeUserId = sbSession?.userId ?: fbUser!!.uid
        val isSupabaseActive = sbSession != null
        val workspaceKey = "${if (isSupabaseActive) "sb" else "fb"}_$activeUserId"

        key(workspaceKey) {
            AuthenticatedWorkspace(
                currentUserId = activeUserId,
                isSupabaseActive = isSupabaseActive,
                emailVerified = sbSession?.emailVerified ?: (fbUser?.isEmailVerified ?: true),
                pendingNewEmail = sbSession?.pendingNewEmail,
                initialDisplayName = sbSession?.displayName ?: fbUser?.displayName,
                initialEmail = sbSession?.email ?: fbUser?.email,
                initialPhotoUrl = sbSession?.photoUrl ?: fbUser?.photoUrl?.toString(),
                supabaseAuth = supabaseAuth,
                encryptedVault = encryptedVault
            )
        }
    }
}

@Composable
private fun AuthenticatedWorkspace(
    currentUserId: String,
    isSupabaseActive: Boolean,
    emailVerified: Boolean,
    pendingNewEmail: String?,
    initialDisplayName: String?,
    initialEmail: String?,
    initialPhotoUrl: String?,
    supabaseAuth: SupabaseAuthManager,
    encryptedVault: EncryptedVault
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val viewModel: VollerViewModel = viewModel(
        key = "${if (isSupabaseActive) "sb" else "fb"}_$currentUserId",
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val dataStore: VollerDataStore = if (isSupabaseActive) {
                    SupabaseDataRepository(supabaseAuth)
                } else {
                    val databaseId = app.getString(R.string.firestore_database_id)
                    VollerRepository(FirebaseFirestore.getInstance(databaseId))
                }
                VollerViewModel(
                    repository = dataStore,
                    aiService = VollerAiService(),
                    attachmentProcessor = AttachmentProcessor(app, encryptedVault),
                    encryptedVault = encryptedVault,
                    voiceEngine = VoiceEngine(app),
                    currentUserId = currentUserId,
                    supabaseAuth = supabaseAuth,
                    initialDisplayName = initialDisplayName,
                    initialEmail = initialEmail,
                    initialPhotoUrl = initialPhotoUrl
                )
            }
        }
    )

    val userProfile by viewModel.userProfile.collectAsStateWithLifecycle()
    val destination by viewModel.destination.collectAsStateWithLifecycle()
    val activeConversationId by viewModel.activeConversationId.collectAsStateWithLifecycle()
    val activeProjectId by viewModel.activeProjectId.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val inputText by viewModel.inputText.collectAsStateWithLifecycle()
    val pendingAttachments by viewModel.pendingAttachments.collectAsStateWithLifecycle()
    val uploadProgress by viewModel.uploadProgress.collectAsStateWithLifecycle()
    val isGenerating by viewModel.isGenerating.collectAsStateWithLifecycle()
    val errorBanner by viewModel.errorBanner.collectAsStateWithLifecycle()
    val statusToast by viewModel.statusToast.collectAsStateWithLifecycle()
    val vaultSizeBytes by viewModel.vaultSizeBytes.collectAsStateWithLifecycle()
    val runningTaskId by viewModel.runningTaskId.collectAsStateWithLifecycle()

    val conversationsState by viewModel.conversationsState.collectAsStateWithLifecycle()
    val projectsState by viewModel.projectsState.collectAsStateWithLifecycle()
    val libraryState by viewModel.libraryState.collectAsStateWithLifecycle()
    val scheduledTasksState by viewModel.scheduledTasksState.collectAsStateWithLifecycle()
    val messagesState by viewModel.messagesState.collectAsStateWithLifecycle()

    val voicePhase by viewModel.voicePhase.collectAsStateWithLifecycle()
    val voiceSoundLevel by viewModel.voiceSoundLevel.collectAsStateWithLifecycle()
    val voicePartialTranscript by viewModel.voicePartialTranscript.collectAsStateWithLifecycle()
    val speakingMessageId by viewModel.speakingMessageId.collectAsStateWithLifecycle()
    val liveVoiceLastReply by viewModel.liveVoiceLastReply.collectAsStateWithLifecycle()
    val liveVoiceError by viewModel.liveVoiceError.collectAsStateWithLifecycle()

    val conversations = (conversationsState as? UiState.Success)?.data.orEmpty()
    val projects = (projectsState as? UiState.Success)?.data.orEmpty()
    val activeConversation = conversations.firstOrNull { it.id == activeConversationId }
    val activeProject = projects.firstOrNull { it.id == activeProjectId }

    var showAttachmentSheet by remember { mutableStateOf(false) }
    var pendingCameraUriString by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCameraFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val cameraPrefs = remember(context) {
        context.applicationContext.getSharedPreferences(CAMERA_PENDING_PREFS, Context.MODE_PRIVATE)
    }

    // Surface email verification / auth banners inside workspace as snackbar
    val authBanner by supabaseAuth.authBannerMessage.collectAsStateWithLifecycle()
    LaunchedEffect(authBanner) {
        if (!authBanner.isNullOrBlank()) {
            snackbarHostState.showSnackbar(authBanner.orEmpty())
            supabaseAuth.clearBanner()
        }
    }

    LaunchedEffect(statusToast) {
        val msg = statusToast
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearStatusToast()
        }
    }

    // --- Media & Document Pickers (Zero broad storage permissions: Photo Picker + SAF + Camera) ---
    val documentPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.navigateTo(AppDestination.CHAT)
            viewModel.attachDocuments(uris)
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.navigateTo(AppDestination.CHAT)
            viewModel.attachImage(uri)
        }
    }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.navigateTo(AppDestination.CHAT)
            viewModel.attachVideo(uri)
        }
    }

    val cameraCaptureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uriStr = pendingCameraUriString ?: cameraPrefs.getString(KEY_PENDING_CAMERA_URI, null)
        val filePath = pendingCameraFilePath ?: cameraPrefs.getString(KEY_PENDING_CAMERA_PATH, null)
        pendingCameraUriString = null
        pendingCameraFilePath = null
        cameraPrefs.edit().clear().commit()

        val uri = uriStr?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val capturedFile = filePath?.let { File(it) }
        val hasWrittenFile = capturedFile != null && capturedFile.exists() && capturedFile.length() > 0L

        if ((success || hasWrittenFile) && uri != null) {
            viewModel.navigateTo(AppDestination.CHAT)
            viewModel.attachImage(uri)
        } else {
            if (capturedFile != null && capturedFile.exists() && capturedFile.length() == 0L) {
                capturedFile.delete()
            }
            if (success) {
                scope.launch {
                    snackbarHostState.showSnackbar("Could not read captured photo. Please try again.")
                }
            }
        }
    }

    val launchCameraCapture: () -> Unit = {
        try {
            val (uri, filePath) = createTempCameraPhotoUri(context)
            pendingCameraUriString = uri.toString()
            pendingCameraFilePath = filePath
            cameraPrefs.edit()
                .putString(KEY_PENDING_CAMERA_URI, uri.toString())
                .putString(KEY_PENDING_CAMERA_PATH, filePath)
                .commit()
            cameraCaptureLauncher.launch(uri)
        } catch (_: Exception) {
            pendingCameraUriString = null
            pendingCameraFilePath = null
            cameraPrefs.edit().clear().commit()
            scope.launch {
                snackbarHostState.showSnackbar("Unable to open camera on this device.")
            }
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            scope.launch {
                snackbarHostState.showSnackbar("Camera permission is needed to take a photo.")
            }
        }
    }

    val triggerDocumentUpload = {
        documentPickerLauncher.launch(
            arrayOf(
                "application/pdf",
                "text/plain",
                "application/msword",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            )
        )
    }

    val triggerGalleryImage = {
        imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    val triggerCameraImage = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            launchCameraCapture()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val triggerVideoUpload = {
        videoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    // BackHandler on secondary screens returns to Chat
    BackHandler(enabled = destination != AppDestination.CHAT) {
        if (destination == AppDestination.LIVE_VOICE) {
            viewModel.endLiveVoice()
        } else {
            viewModel.navigateTo(AppDestination.CHAT)
        }
    }

    VollerTheme(themeMode = userProfile.themeMode) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isWideScreen = maxWidth >= 840.dp

            val sidebarComposable: @Composable (onItemSelected: () -> Unit) -> Unit = { closeDrawer ->
                SidebarDrawerContent(
                    userProfile = userProfile,
                    currentDestination = destination,
                    activeConversationId = activeConversationId,
                    conversations = conversations,
                    projects = projects,
                    searchQuery = searchQuery,
                    onSearchChange = viewModel::updateSearchQuery,
                    onNewChat = {
                        viewModel.startNewChat()
                        closeDrawer()
                    },
                    onSelectSection = { section ->
                        viewModel.navigateTo(section)
                        closeDrawer()
                    },
                    onSelectConversation = { convId ->
                        viewModel.openConversation(convId)
                        closeDrawer()
                    },
                    onRenameConversation = viewModel::renameConversation,
                    onAssignProject = viewModel::assignConversationToProject,
                    onDeleteConversation = viewModel::deleteConversation,
                    onOpenSettings = {
                        viewModel.navigateTo(AppDestination.SETTINGS)
                        closeDrawer()
                    },
                    modifier = Modifier.width(300.dp)
                )
            }

            val mainContent: @Composable () -> Unit = {
                Box(modifier = Modifier.fillMaxSize()) {
                    Crossfade(
                        targetState = destination,
                        animationSpec = tween(durationMillis = 150),
                        label = "destination_crossfade"
                    ) { activeDest ->
                        when (activeDest) {
                            AppDestination.CHAT -> {
                                ChatScreen(
                                    showSidebarButton = !isWideScreen,
                                    activeConversation = activeConversation,
                                    activeProject = activeProject,
                                    recentConversations = conversations,
                                    messagesState = messagesState,
                                    inputText = inputText,
                                    pendingAttachments = pendingAttachments,
                                    uploadProgress = uploadProgress,
                                    isGenerating = isGenerating,
                                    streamingTextFlow = viewModel.streamingText,
                                    autoScroll = userProfile.autoScroll,
                                    speakingMessageId = speakingMessageId,
                                    errorBanner = errorBanner,
                                    loadMessageImageBitmap = viewModel::loadMessageImageBitmap,
                                    onOpenSidebar = { scope.launch { drawerState.open() } },
                                    onNewChat = { viewModel.startNewChat() },
                                    onSelectConversation = viewModel::openConversation,
                                    onInputChange = viewModel::updateInputText,
                                    onOpenAttachmentMenu = { showAttachmentSheet = true },
                                    onRemoveAttachment = viewModel::removePendingAttachment,
                                    onSendMessage = viewModel::sendCurrentMessage,
                                    onStopGenerating = viewModel::stopGenerating,
                                    onOpenLiveVoice = viewModel::openLiveVoice,
                                    onRegenerateLast = viewModel::regenerateLastResponse,
                                    onEditMessage = viewModel::editUserMessage,
                                    onToggleSpeak = viewModel::toggleSpeakMessage,
                                    onSaveImageToDevice = viewModel::saveMessageImageToDevice,
                                    onRetryError = viewModel::retryLastFailedMessage,
                                    onDismissError = viewModel::dismissError,
                                    onCopyToast = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
                                )
                            }
                            AppDestination.LIBRARY -> {
                                LibraryScreen(
                                    libraryState = libraryState,
                                    onBack = { viewModel.navigateTo(AppDestination.CHAT) },
                                    onUploadDocument = triggerDocumentUpload,
                                    onAskAboutItem = viewModel::askAboutLibraryItem,
                                    onDeleteItem = viewModel::deleteLibraryItem
                                )
                            }
                            AppDestination.PROJECTS -> {
                                ProjectsScreen(
                                    projectsState = projectsState,
                                    conversations = conversations,
                                    onBack = { viewModel.navigateTo(AppDestination.CHAT) },
                                    onCreateProject = viewModel::createProject,
                                    onUpdateProject = viewModel::updateProject,
                                    onDeleteProject = viewModel::deleteProject,
                                    onStartChatInProject = { projId -> viewModel.startNewChat(projectId = projId) },
                                    onOpenConversation = viewModel::openConversation
                                )
                            }
                            AppDestination.IMAGES -> {
                                ImagesScreen(
                                    libraryState = libraryState,
                                    loadItemBitmap = viewModel::loadLibraryItemBitmap,
                                    onBack = { viewModel.navigateTo(AppDestination.CHAT) },
                                    onUploadImage = triggerGalleryImage,
                                    onAskAboutImage = viewModel::askAboutLibraryItem,
                                    onSaveImageToDevice = viewModel::saveLibraryImageToDevice,
                                    onDeleteImage = viewModel::deleteLibraryItem
                                )
                            }
                            AppDestination.SCHEDULED -> {
                                ScheduledScreen(
                                    tasksState = scheduledTasksState,
                                    runningTaskId = runningTaskId,
                                    onBack = { viewModel.navigateTo(AppDestination.CHAT) },
                                    onCreateTask = viewModel::createScheduledTask,
                                    onUpdateTask = viewModel::updateScheduledTask,
                                    onToggleTask = viewModel::toggleScheduledTask,
                                    onRunNow = viewModel::runScheduledTaskNow,
                                    onDeleteTask = viewModel::deleteScheduledTask
                                )
                            }
                            AppDestination.LIVE_VOICE -> {
                                LiveVoiceScreen(
                                    voiceId = userProfile.voiceId,
                                    speechRate = userProfile.speechRate,
                                    languageCode = userProfile.language,
                                    phase = voicePhase,
                                    soundLevel = voiceSoundLevel,
                                    partialTranscript = voicePartialTranscript,
                                    lastReply = liveVoiceLastReply,
                                    voiceError = liveVoiceError,
                                    onStartListening = viewModel::startLiveVoiceListening,
                                    onInterruptOrToggle = viewModel::interruptOrToggleVoice,
                                    onSelectLanguage = { lang -> viewModel.updateSettings(language = lang) },
                                    onOpenVoiceSettings = { viewModel.navigateTo(AppDestination.SETTINGS) },
                                    onEndSession = viewModel::endLiveVoice
                                )
                            }
                            AppDestination.SETTINGS -> {
                                SettingsScreen(
                                    userProfile = userProfile,
                                    vaultSizeBytes = vaultSizeBytes,
                                    isSupabaseAccount = isSupabaseActive,
                                    emailVerified = emailVerified,
                                    pendingNewEmail = pendingNewEmail,
                                    onBack = { viewModel.navigateTo(AppDestination.CHAT) },
                                    onSelectVoice = { id -> viewModel.updateSettings(voiceId = id) },
                                    onPreviewVoice = viewModel::previewSelectedVoice,
                                    onChangeSpeechRate = { rate -> viewModel.updateSettings(speechRate = rate) },
                                    onSelectLanguage = { lang -> viewModel.updateSettings(language = lang) },
                                    onSelectTheme = { mode -> viewModel.updateSettings(themeMode = mode) },
                                    onSelectReasoningMode = { r -> viewModel.updateSettings(reasoningMode = r) },
                                    onToggleAutoScroll = { v -> viewModel.updateSettings(autoScroll = v) },
                                    onToggleSaveHistory = { v -> viewModel.updateSettings(saveHistory = v) },
                                    onClearEncryptedCache = viewModel::clearLocalEncryptedCache,
                                    onDeleteAllChats = viewModel::deleteAllChats,
                                    onUpdateEmail = viewModel::updateAccountEmail,
                                    onUpdatePassword = viewModel::updateAccountPassword,
                                    onResendVerification = viewModel::resendAccountVerificationEmail,
                                    onRefreshAccountStatus = viewModel::refreshAccountStatus,
                                    onDeleteAccount = { onErr ->
                                        viewModel.deleteUserAccount(
                                            onDeleted = {
                                                performSignOut(
                                                    credentialManager = credentialManager,
                                                    scope = scope,
                                                    supabaseAuth = supabaseAuth,
                                                    onBeforeSignOut = viewModel::prepareForSignOut
                                                )
                                            },
                                            onError = onErr
                                        )
                                    },
                                    onSignOut = {
                                        performSignOut(
                                            credentialManager = credentialManager,
                                            scope = scope,
                                            supabaseAuth = supabaseAuth,
                                            onBeforeSignOut = viewModel::prepareForSignOut
                                        )
                                    }
                                )
                            }
                        }
                    }

                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 84.dp)
                    )
                }
            }

            if (isWideScreen && destination != AppDestination.LIVE_VOICE) {
                Row(modifier = Modifier.fillMaxSize()) {
                    sidebarComposable {}
                    VerticalDivider(modifier = Modifier.fillMaxHeight())
                    Box(modifier = Modifier.weight(1f)) {
                        mainContent()
                    }
                }
            } else {
                ModalNavigationDrawer(
                    drawerState = drawerState,
                    gesturesEnabled = destination != AppDestination.LIVE_VOICE,
                    drawerContent = {
                        ModalDrawerSheet(modifier = Modifier.width(304.dp)) {
                            sidebarComposable {
                                scope.launch { drawerState.close() }
                            }
                        }
                    }
                ) {
                    mainContent()
                }
            }

            if (showAttachmentSheet) {
                AttachmentBottomSheet(
                    onDismiss = { showAttachmentSheet = false },
                    onPickImageGallery = triggerGalleryImage,
                    onCaptureImageCamera = triggerCameraImage,
                    onUploadDocument = triggerDocumentUpload,
                    onUploadVideo = triggerVideoUpload
                )
            }
        }
    }
}

private const val CAMERA_PENDING_PREFS = "voller_camera_pending"
private const val KEY_PENDING_CAMERA_URI = "pending_camera_uri"
private const val KEY_PENDING_CAMERA_PATH = "pending_camera_path"

private fun createTempCameraPhotoUri(context: Context): Pair<Uri, String> {
    val photoDir = File(context.cacheDir, "camera_photos").apply {
        if (!exists()) mkdirs()
    }
    val file = File(photoDir, "voller_capture_${System.currentTimeMillis()}.jpg")
    if (!file.exists()) {
        runCatching { file.createNewFile() }
    }
    val uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file
    )
    return uri to file.absolutePath
}
