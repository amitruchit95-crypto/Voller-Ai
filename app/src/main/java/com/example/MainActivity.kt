package com.example

import android.Manifest
import android.content.Context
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
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.ai.VollerAiService
import com.example.auth.authStateFlow
import com.example.auth.performSignOut
import com.example.data.model.AppDestination
import com.example.data.model.UiState
import com.example.data.repository.VollerRepository
import com.example.firebase.configureAppCheck
import com.example.media.AttachmentProcessor
import com.example.security.EncryptedVault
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Mandatory Firebase App Check wiring before any Compose UI, ViewModel, or Firebase call
        configureAppCheck(this, intent)

        enableEdgeToEdge()
        setContent {
            VollerAppRoot()
        }
    }
}

@Composable
private fun VollerAppRoot() {
    val auth = Firebase.auth
    val currentUser by auth.authStateFlow().collectAsStateWithLifecycle(initialValue = auth.currentUser)
    val user = currentUser

    if (user == null) {
        VollerTheme(themeMode = "system") {
            AuthScreen(onAuthSuccess = {})
        }
    } else {
        key(user.uid) {
            AuthenticatedWorkspace(currentUserId = user.uid)
        }
    }
}

@Composable
private fun AuthenticatedWorkspace(currentUserId: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val viewModel: VollerViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                val vault = EncryptedVault(app)
                VollerViewModel(
                    repository = VollerRepository(db),
                    aiService = VollerAiService(),
                    attachmentProcessor = AttachmentProcessor(app, vault),
                    encryptedVault = vault,
                    voiceEngine = VoiceEngine(app),
                    currentUserId = currentUserId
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
    val streamingText by viewModel.streamingText.collectAsStateWithLifecycle()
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
    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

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
        val uri = pendingCameraUri
        if (success && uri != null) {
            viewModel.navigateTo(AppDestination.CHAT)
            viewModel.attachImage(uri)
        }
        pendingCameraUri = null
    }

    val launchCameraCapture = {
        val uri = createTempCameraPhotoUri(context)
        pendingCameraUri = uri
        cameraCaptureLauncher.launch(uri)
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

    val triggerReelUpload = {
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
            val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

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
                    when (destination) {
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
                                streamingText = streamingText,
                                autoScroll = userProfile.autoScroll,
                                speakingMessageId = speakingMessageId,
                                errorBanner = errorBanner,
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
                                loadDecryptedBitmap = viewModel::loadEncryptedImageBitmap,
                                onBack = { viewModel.navigateTo(AppDestination.CHAT) },
                                onUploadImage = triggerGalleryImage,
                                onAskAboutImage = viewModel::askAboutLibraryItem,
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
                                phase = voicePhase,
                                soundLevel = voiceSoundLevel,
                                partialTranscript = voicePartialTranscript,
                                lastReply = liveVoiceLastReply,
                                voiceError = liveVoiceError,
                                onStartListening = viewModel::startLiveVoiceListening,
                                onInterruptOrToggle = viewModel::interruptOrToggleVoice,
                                onOpenVoiceSettings = { viewModel.navigateTo(AppDestination.SETTINGS) },
                                onEndSession = viewModel::endLiveVoice
                            )
                        }
                        AppDestination.SETTINGS -> {
                            SettingsScreen(
                                userProfile = userProfile,
                                vaultSizeBytes = vaultSizeBytes,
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
                                onSignOut = {
                                    performSignOut(
                                        credentialManager = credentialManager,
                                        scope = scope,
                                        onBeforeSignOut = viewModel::prepareForSignOut
                                    )
                                }
                            )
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
                    onUploadPaperSheet = triggerDocumentUpload,
                    onPickImageGallery = triggerGalleryImage,
                    onCaptureImageCamera = triggerCameraImage,
                    onShareReel = triggerReelUpload
                )
            }
        }
    }
}

private fun createTempCameraPhotoUri(context: Context): Uri {
    val photoDir = File(context.cacheDir, "camera_photos").apply {
        if (!exists()) mkdirs()
    }
    val file = File(photoDir, "voller_capture_${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file
    )
}
