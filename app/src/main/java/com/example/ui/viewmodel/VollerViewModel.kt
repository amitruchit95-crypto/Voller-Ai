package com.example.ui.viewmodel

import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.VollerAiService
import com.example.data.model.AppDestination
import com.example.data.model.ChatMessage
import com.example.data.model.Conversation
import com.example.data.model.LibraryItem
import com.example.data.model.PendingAttachment
import com.example.data.model.Project
import com.example.data.model.ScheduledTask
import com.example.data.model.UiState
import com.example.data.model.UserProfile
import com.example.data.repository.VollerDataStore
import com.example.media.AttachmentProcessor
import com.example.security.EncryptedVault
import com.example.supabase.SupabaseAuthManager
import com.example.supabase.SupabaseDataRepository
import com.example.voice.LiveVoicePhase
import com.example.voice.VoiceEngine
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VollerViewModel(
    private val repository: VollerDataStore,
    private val aiService: VollerAiService,
    private val attachmentProcessor: AttachmentProcessor,
    private val encryptedVault: EncryptedVault,
    private val voiceEngine: VoiceEngine,
    private val currentUserId: String,
    private val supabaseAuth: SupabaseAuthManager? = null,
    private val initialDisplayName: String? = null,
    private val initialEmail: String? = null,
    private val initialPhotoUrl: String? = null
) : ViewModel() {

    private val _destination = MutableStateFlow(AppDestination.CHAT)
    val destination: StateFlow<AppDestination> = _destination.asStateFlow()

    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    private val _activeProjectId = MutableStateFlow<String?>(null)
    val activeProjectId: StateFlow<String?> = _activeProjectId.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    private val _pendingAttachments = MutableStateFlow<List<PendingAttachment>>(emptyList())
    val pendingAttachments: StateFlow<List<PendingAttachment>> = _pendingAttachments.asStateFlow()

    private val _uploadProgress = MutableStateFlow<Float?>(null)
    val uploadProgress: StateFlow<Float?> = _uploadProgress.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _streamingText = MutableStateFlow("")
    val streamingText: StateFlow<String> = _streamingText.asStateFlow()

    private val _errorBanner = MutableStateFlow<String?>(null)
    val errorBanner: StateFlow<String?> = _errorBanner.asStateFlow()

    private val _statusToast = MutableStateFlow<String?>(null)
    val statusToast: StateFlow<String?> = _statusToast.asStateFlow()

    private val _vaultSizeBytes = MutableStateFlow(0L)
    val vaultSizeBytes: StateFlow<Long> = _vaultSizeBytes.asStateFlow()

    private val _runningTaskId = MutableStateFlow<String?>(null)
    val runningTaskId: StateFlow<String?> = _runningTaskId.asStateFlow()

    // Live Voice UI states
    val voicePhase: StateFlow<LiveVoicePhase> = voiceEngine.phase
    val voiceSoundLevel: StateFlow<Float> = voiceEngine.soundLevel
    val voicePartialTranscript: StateFlow<String> = voiceEngine.partialTranscript
    val speakingMessageId: StateFlow<String?> = voiceEngine.isSpeakingMessageId

    private val _liveVoiceLastReply = MutableStateFlow("")
    val liveVoiceLastReply: StateFlow<String> = _liveVoiceLastReply.asStateFlow()

    private val _liveVoiceError = MutableStateFlow<String?>(null)
    val liveVoiceError: StateFlow<String?> = _liveVoiceError.asStateFlow()

    private var activeGenerationJob: Job? = null
    private var lastFailedPrompt: String? = null
    private var lastFailedAttachments: List<PendingAttachment> = emptyList()
    private var isLiveVoiceActive = false

    // Optimistic / ephemeral messages per conversation so messages appear immediately
    // with zero flicker and remain visible even if cloud persistence encounters a transient error.
    private val _ephemeralMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    private val _optimisticMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())

    // ==================== DATA STREAMS ====================

    val userProfile: StateFlow<UserProfile> = repository.observeUserProfile(currentUserId)
        .catch { error ->
            val fsError = unwrapFirestoreError(error)
            if (fsError == null && error is CancellationException) throw error
            Log.w(TAG, "Error observing profile", fsError ?: error)
            emit(
                UserProfile(
                    id = currentUserId,
                    userId = currentUserId,
                    displayName = initialDisplayName ?: "User",
                    email = initialEmail,
                    photoUrl = initialPhotoUrl
                )
            )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = UserProfile(
                id = currentUserId,
                userId = currentUserId,
                displayName = initialDisplayName ?: "User",
                email = initialEmail,
                photoUrl = initialPhotoUrl
            )
        )

    val conversationsState: StateFlow<UiState<List<Conversation>>> =
        repository.observeConversations(currentUserId)
            .map<List<Conversation>, UiState<List<Conversation>>> { UiState.Success(it) }
            .catch { error ->
                val fsError = unwrapFirestoreError(error)
                if (fsError == null && error is CancellationException) throw error
                emit(UiState.Error((fsError ?: error).message ?: "Failed to load chats"))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = UiState.Loading
            )

    val projectsState: StateFlow<UiState<List<Project>>> =
        repository.observeProjects(currentUserId)
            .map<List<Project>, UiState<List<Project>>> { UiState.Success(it) }
            .catch { error ->
                val fsError = unwrapFirestoreError(error)
                if (fsError == null && error is CancellationException) throw error
                emit(UiState.Error((fsError ?: error).message ?: "Failed to load projects"))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = UiState.Loading
            )

    val libraryState: StateFlow<UiState<List<LibraryItem>>> =
        repository.observeLibrary(currentUserId)
            .map<List<LibraryItem>, UiState<List<LibraryItem>>> { UiState.Success(it) }
            .catch { error ->
                val fsError = unwrapFirestoreError(error)
                if (fsError == null && error is CancellationException) throw error
                emit(UiState.Error((fsError ?: error).message ?: "Failed to load library"))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = UiState.Loading
            )

    val scheduledTasksState: StateFlow<UiState<List<ScheduledTask>>> =
        repository.observeScheduledTasks(currentUserId)
            .map<List<ScheduledTask>, UiState<List<ScheduledTask>>> { UiState.Success(it) }
            .catch { error ->
                val fsError = unwrapFirestoreError(error)
                if (fsError == null && error is CancellationException) throw error
                emit(UiState.Error((fsError ?: error).message ?: "Failed to load scheduled tasks"))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = UiState.Loading
            )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val messagesState: StateFlow<UiState<List<ChatMessage>>> =
        _activeConversationId.flatMapLatest { convId ->
            if (convId == null) {
                _ephemeralMessages.map { UiState.Success(it) }
            } else {
                combine(
                    repository.observeMessages(currentUserId, convId)
                        .catch { error ->
                            val fsError = unwrapFirestoreError(error)
                            if (fsError == null && error is CancellationException) throw error
                            Log.w(TAG, "Message stream warning", fsError ?: error)
                            emit(emptyList())
                        },
                    _optimisticMessages.map { it[convId].orEmpty() }
                ) { persisted, optimistic ->
                    val merged = mergeMessages(persisted, optimistic)
                    UiState.Success(merged) as UiState<List<ChatMessage>>
                }
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = UiState.Success(emptyList())
        )

    init {
        viewModelScope.launch {
            repository.ensureUserProfile(
                userId = currentUserId,
                displayName = initialDisplayName,
                email = initialEmail,
                photoUrl = initialPhotoUrl
            ).onFailure { err ->
                Log.w(TAG, "Profile sync note: ${err.message}")
            }
            refreshVaultSize()
        }
        viewModelScope.launch {
            userProfile.collect { profile ->
                voiceEngine.applyVoicePreferences(
                    voiceId = profile.voiceId,
                    speechRate = profile.speechRate.toFloat(),
                    languageCode = profile.language
                )
            }
        }
    }

    private fun mergeMessages(
        persisted: List<ChatMessage>,
        optimistic: List<ChatMessage>
    ): List<ChatMessage> {
        if (optimistic.isEmpty()) return persisted
        val existingKeys = persisted.map { it.sequence to it.role }.toSet()
        val pendingOnly = optimistic.filterNot { (it.sequence to it.role) in existingKeys }
        if (pendingOnly.isEmpty()) return persisted
        return (persisted + pendingOnly).sortedBy { it.sequence }
    }

    private fun appendOptimisticMessage(convId: String, msg: ChatMessage) {
        val currentMap = _optimisticMessages.value
        val existing = currentMap[convId].orEmpty().filterNot { it.sequence == msg.sequence && it.role == msg.role }
        _optimisticMessages.value = currentMap + (convId to (existing + msg).sortedBy { it.sequence })
    }

    private fun clearOptimisticForConversation(convId: String) {
        _optimisticMessages.value = _optimisticMessages.value - convId
    }

    private fun unwrapFirestoreError(error: Throwable): FirebaseFirestoreException? =
        generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()

    fun refreshVaultSize() {
        viewModelScope.launch {
            _vaultSizeBytes.value = encryptedVault.totalEncryptedBytes()
        }
    }

    // ==================== NAVIGATION ====================

    fun navigateTo(dest: AppDestination) {
        if (_destination.value == AppDestination.LIVE_VOICE && dest != AppDestination.LIVE_VOICE) {
            isLiveVoiceActive = false
            voiceEngine.stopAll()
        }
        _destination.value = dest
    }

    fun startNewChat(projectId: String? = null) {
        stopGenerating()
        _activeConversationId.value = null
        _activeProjectId.value = projectId
        _ephemeralMessages.value = emptyList()
        _pendingAttachments.value = emptyList()
        _errorBanner.value = null
        _destination.value = AppDestination.CHAT
    }

    fun openConversation(conversationId: String) {
        stopGenerating()
        _activeConversationId.value = conversationId
        val conv = (conversationsState.value as? UiState.Success)?.data?.firstOrNull { it.id == conversationId }
        _activeProjectId.value = conv?.projectId
        _errorBanner.value = null
        _destination.value = AppDestination.CHAT
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun updateInputText(text: String) {
        _inputText.value = text
    }

    fun dismissError() {
        _errorBanner.value = null
    }

    fun clearStatusToast() {
        _statusToast.value = null
    }

    // ==================== IMAGE LOADING & SAVING ====================

    suspend fun loadMessageImageBitmap(message: ChatMessage): Bitmap? {
        val attId = message.attachmentId ?: return null
        attachmentProcessor.getCachedBitmap(attId)?.let { return it }

        // Look up matching library item for localVaultKey or Supabase storagePath
        val libraryItems = (libraryState.value as? UiState.Success)?.data.orEmpty()
        val item = libraryItems.firstOrNull { it.id == attId || it.localVaultKey == attId }
        if (item != null) {
            return loadLibraryItemBitmap(item)?.also { bmp ->
                attachmentProcessor.putCachedBitmap(attId, bmp)
            }
        }
        // Fallback: attId might itself be a vaultKey (e.g. ephemeral mode)
        return attachmentProcessor.loadEncryptedBitmap(attId)?.also { bmp ->
            attachmentProcessor.putCachedBitmap(attId, bmp)
        }
    }

    suspend fun loadLibraryItemBitmap(item: LibraryItem): Bitmap? {
        val vaultKey = item.localVaultKey
        if (!vaultKey.isNullOrBlank()) {
            attachmentProcessor.loadEncryptedBitmap(vaultKey)?.let { return it }
        }
        val storagePath = item.storagePath
        if (!storagePath.isNullOrBlank() && repository is SupabaseDataRepository) {
            attachmentProcessor.getCachedBitmap(storagePath)?.let { return it }
            val bytes = repository.downloadFromPrivateStorage(storagePath)
            if (bytes != null) {
                return attachmentProcessor.decodeBytesAndCache(storagePath, bytes)
            }
        }
        return null
    }

    fun saveMessageImageToDevice(message: ChatMessage) {
        viewModelScope.launch {
            val bmp = loadMessageImageBitmap(message)
            if (bmp == null) {
                _errorBanner.value = "Unable to load image for saving."
                return@launch
            }
            attachmentProcessor.saveImageToDeviceGallery(
                bitmap = bmp,
                titleHint = message.attachmentName?.substringBeforeLast('.') ?: "voller_ai"
            ).onSuccess { msg ->
                _statusToast.value = msg
            }.onFailure { err ->
                _errorBanner.value = err.message ?: "Failed to save image to gallery."
            }
        }
    }

    fun saveLibraryImageToDevice(item: LibraryItem) {
        viewModelScope.launch {
            val bmp = loadLibraryItemBitmap(item)
            if (bmp == null) {
                _errorBanner.value = "Unable to load image for saving."
                return@launch
            }
            attachmentProcessor.saveImageToDeviceGallery(
                bitmap = bmp,
                titleHint = item.fileName.substringBeforeLast('.')
            ).onSuccess { msg ->
                _statusToast.value = msg
            }.onFailure { err ->
                _errorBanner.value = err.message ?: "Failed to save image to gallery."
            }
        }
    }

    // ==================== ATTACHMENTS (+ MENU) ====================

    fun attachDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _errorBanner.value = null
            for (uri in uris) {
                _uploadProgress.value = 0.05f
                val result = attachmentProcessor.processDocument(uri) { progress ->
                    _uploadProgress.value = progress
                }
                result.onSuccess { att ->
                    _pendingAttachments.value = _pendingAttachments.value + att
                    refreshVaultSize()
                }.onFailure { err ->
                    _errorBanner.value = err.message ?: "Failed to attach document."
                }
            }
            _uploadProgress.value = null
        }
    }

    fun attachImage(uri: Uri) {
        viewModelScope.launch {
            _errorBanner.value = null
            _uploadProgress.value = 0.05f
            val result = attachmentProcessor.processImage(uri) { progress ->
                _uploadProgress.value = progress
            }
            result.onSuccess { att ->
                _pendingAttachments.value = _pendingAttachments.value + att
                refreshVaultSize()
            }.onFailure { err ->
                _errorBanner.value = err.message ?: "Failed to attach image."
            }
            _uploadProgress.value = null
        }
    }

    fun attachVideo(uri: Uri) {
        viewModelScope.launch {
            _errorBanner.value = null
            _uploadProgress.value = 0.05f
            val result = attachmentProcessor.processVideo(uri) { progress ->
                _uploadProgress.value = progress
            }
            result.onSuccess { att ->
                _pendingAttachments.value = _pendingAttachments.value + att
                refreshVaultSize()
            }.onFailure { err ->
                _errorBanner.value = err.message ?: "Failed to process video."
            }
            _uploadProgress.value = null
        }
    }

    fun removePendingAttachment(localId: String) {
        _pendingAttachments.value = _pendingAttachments.value.filterNot { it.localId == localId }
    }

    fun askAboutLibraryItem(item: LibraryItem) {
        viewModelScope.launch {
            startNewChat()
            val vaultKey = item.localVaultKey
            val decryptedBytes = if (!vaultKey.isNullOrBlank()) encryptedVault.readDecrypted(vaultKey) else null
            val bitmap = if (item.category == "image") loadLibraryItemBitmap(item) else null

            val att = PendingAttachment(
                localId = item.id.ifBlank { System.currentTimeMillis().toString() },
                fileName = item.fileName,
                mimeType = item.mimeType,
                category = item.category,
                sizeBytes = item.sizeBytes,
                previewBitmap = bitmap,
                extractedText = item.extractedSummary.takeIf { item.category == "document" && item.mimeType != "application/pdf" },
                inlineBytes = if (item.mimeType == "application/pdf" || item.category == "video") decryptedBytes else null,
                localVaultKey = item.localVaultKey,
                libraryItemId = item.id,
                summary = item.extractedSummary
            )
            _pendingAttachments.value = listOf(att)
            _inputText.value = when (item.category) {
                "image" -> "Analyze this image in detail."
                "video" -> "Summarize this video and explain its scenes."
                else -> "Explain and summarize ${item.fileName}."
            }
        }
    }

    suspend fun loadEncryptedImageBitmap(vaultKey: String?): Bitmap? {
        if (vaultKey.isNullOrBlank()) return null
        return attachmentProcessor.loadEncryptedBitmap(vaultKey)
    }

    // ==================== CORE STREAMING CHAT ====================

    fun sendCurrentMessage() {
        val text = _inputText.value.trim()
        val attachments = _pendingAttachments.value
        if (_isGenerating.value) return
        if (text.isEmpty() && attachments.isEmpty()) return

        _inputText.value = ""
        _pendingAttachments.value = emptyList()
        _errorBanner.value = null
        executeChatTurn(prompt = text, attachments = attachments, voiceMode = false)
    }

    fun retryLastFailedMessage() {
        val prompt = lastFailedPrompt ?: return
        val atts = lastFailedAttachments
        if (_isGenerating.value) return
        _errorBanner.value = null
        val currentMessages = (messagesState.value as? UiState.Success)?.data.orEmpty()
        val lastMsg = currentMessages.lastOrNull()
        val alreadyPersisted = lastMsg != null && lastMsg.role == "user" &&
            (lastMsg.content == prompt || (prompt.isBlank() && !lastMsg.attachmentName.isNullOrBlank()))
        executeChatTurn(
            prompt = prompt,
            attachments = atts,
            voiceMode = false,
            skipUserMessageWrite = alreadyPersisted,
            overrideHistory = if (alreadyPersisted) currentMessages.dropLast(1) else null
        )
    }

    fun stopGenerating() {
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        val partial = _streamingText.value
        if (_isGenerating.value && partial.isNotBlank()) {
            val convId = _activeConversationId.value
            val currentMessages = (messagesState.value as? UiState.Success)?.data.orEmpty()
            val nextSeq = (currentMessages.maxOfOrNull { it.sequence } ?: 0L) + 1L
            viewModelScope.launch {
                val partialMsg = ChatMessage(
                    id = "opt_m_$nextSeq",
                    role = "model",
                    content = partial,
                    sequence = nextSeq
                )
                if (convId != null && userProfile.value.saveHistory) {
                    appendOptimisticMessage(convId, partialMsg)
                    repository.addMessage(currentUserId, convId, "model", partial, nextSeq)
                    repository.updateConversationMeta(currentUserId, convId, partial.take(120), nextSeq)
                } else {
                    _ephemeralMessages.value = _ephemeralMessages.value + partialMsg
                }
            }
        }
        _isGenerating.value = false
        _streamingText.value = ""
    }

    private fun executeChatTurn(
        prompt: String,
        attachments: List<PendingAttachment>,
        voiceMode: Boolean,
        skipUserMessageWrite: Boolean = false,
        overrideHistory: List<ChatMessage>? = null,
        onVoiceReplyReady: ((String) -> Unit)? = null
    ) {
        if (_isGenerating.value) return
        lastFailedPrompt = prompt
        lastFailedAttachments = attachments

        activeGenerationJob = viewModelScope.launch {
            _isGenerating.value = true
            _streamingText.value = ""
            _errorBanner.value = null

            val profile = userProfile.value
            val saveHistory = profile.saveHistory
            val activeProject = (projectsState.value as? UiState.Success)?.data
                ?.firstOrNull { it.id == _activeProjectId.value }

            val existingMessages = overrideHistory
                ?: (messagesState.value as? UiState.Success)?.data.orEmpty()

            val existingConvId = _activeConversationId.value
            val convId = existingConvId ?: if (saveHistory) repository.allocateConversationId(currentUserId) else null
            val effectiveUserDisplayText = prompt.ifBlank {
                attachments.joinToString(", ") { "Shared ${it.fileName}" }
            }
            val baseSequence = (existingMessages.maxOfOrNull { it.sequence } ?: 0L) + 1L
            val userSequence = baseSequence
            val modelSequence = if (skipUserMessageWrite) baseSequence else baseSequence + 1L
            val firstAtt = attachments.firstOrNull()

            try {
                if (saveHistory && convId != null && existingConvId == null) {
                    _activeConversationId.value = convId
                }

                // Immediately surface user message optimistically for instant, glitch-free UX
                if (!skipUserMessageWrite) {
                    val userMsg = ChatMessage(
                        id = "opt_u_$userSequence",
                        role = "user",
                        content = effectiveUserDisplayText,
                        sequence = userSequence,
                        attachmentName = firstAtt?.fileName,
                        attachmentType = firstAtt?.category,
                        attachmentId = firstAtt?.libraryItemId ?: firstAtt?.localVaultKey
                    )
                    if (saveHistory && convId != null) {
                        appendOptimisticMessage(convId, userMsg)
                    } else {
                        _ephemeralMessages.value = _ephemeralMessages.value + userMsg
                    }
                }

                // Persist conversation/attachments/user message in parallel with live AI streaming.
                // Any cloud persistence error is captured cleanly without discarding the AI reply.
                val persistenceDeferred = if (saveHistory && convId != null) {
                    async {
                        withContext(NonCancellable) {
                            runCatching {
                                if (existingConvId == null) {
                                    repository.createConversation(
                                        userId = currentUserId,
                                        title = effectiveUserDisplayText.take(48).ifBlank { "New Chat" },
                                        projectId = _activeProjectId.value,
                                        preview = effectiveUserDisplayText.take(140),
                                        conversationId = convId
                                    ).getOrThrow()
                                }

                                var firstLibraryId: String? = firstAtt?.libraryItemId
                                val unsavedAttachments = attachments.filter { it.libraryItemId == null }
                                if (unsavedAttachments.isNotEmpty()) {
                                    val savedIds = coroutineScope {
                                        unsavedAttachments.map { att ->
                                            async {
                                                val rawBytes = att.inlineBytes
                                                    ?: att.localVaultKey?.let { encryptedVault.readDecrypted(it) }
                                                repository.addLibraryItem(
                                                    userId = currentUserId,
                                                    fileName = att.fileName,
                                                    mimeType = att.mimeType,
                                                    category = att.category,
                                                    sizeBytes = att.sizeBytes,
                                                    extractedSummary = att.summary.ifBlank { att.fileName },
                                                    localVaultKey = att.localVaultKey,
                                                    conversationId = convId,
                                                    rawBytesForCloudStorage = rawBytes
                                                ).getOrNull()
                                            }
                                        }.awaitAll()
                                    }
                                    if (firstLibraryId == null) {
                                        firstLibraryId = savedIds.firstOrNull { it != null }
                                    }
                                }

                                if (!skipUserMessageWrite) {
                                    repository.addMessage(
                                        userId = currentUserId,
                                        conversationId = convId,
                                        role = "user",
                                        content = effectiveUserDisplayText,
                                        sequence = userSequence,
                                        attachmentName = firstAtt?.fileName,
                                        attachmentType = firstAtt?.category,
                                        attachmentId = firstLibraryId
                                    ).getOrThrow()
                                }
                            }
                        }
                    }
                } else null

                // Throttle streaming state emissions to ~65ms intervals so Compose layout stays 60fps smooth
                var lastEmitTimeMs = 0L
                val fullReply = aiService.streamReply(
                    historyMessages = existingMessages,
                    userPrompt = prompt,
                    attachments = attachments,
                    reasoningMode = profile.reasoningMode,
                    languageCode = profile.language,
                    projectInstructions = activeProject?.instructions,
                    voiceMode = voiceMode,
                    onChunk = { accumulated ->
                        val now = System.currentTimeMillis()
                        if (accumulated.isEmpty() || now - lastEmitTimeMs >= 65L) {
                            lastEmitTimeMs = now
                            _streamingText.value = accumulated
                        }
                    }
                )

                if (fullReply.isBlank()) {
                    _isGenerating.value = false
                    _streamingText.value = ""
                    _errorBanner.value = "Voller+ AI returned an empty response. Please tap Retry."
                } else {
                    lastFailedPrompt = null
                    lastFailedAttachments = emptyList()
                    val modelMsg = ChatMessage(
                        id = "opt_m_$modelSequence",
                        role = "model",
                        content = fullReply,
                        sequence = modelSequence
                    )

                    // Atomically swap streaming item -> final message with ZERO duplicate flash or DB wait
                    if (saveHistory && convId != null) {
                        appendOptimisticMessage(convId, modelMsg)
                    } else {
                        _ephemeralMessages.value = _ephemeralMessages.value + modelMsg
                    }
                    _isGenerating.value = false
                    _streamingText.value = ""

                    // Fire voice playback IMMEDIATELY without waiting on cloud history writes
                    onVoiceReplyReady?.invoke(fullReply)

                    // Persist assistant reply, metadata, and smart title asynchronously in the background
                    if (saveHistory && convId != null) {
                        viewModelScope.launch {
                            withContext(NonCancellable) {
                                val persistOutcome = persistenceDeferred?.await()
                                if (persistOutcome?.isFailure == true) {
                                    Log.w(TAG, "Cloud history persistence warning: ${persistOutcome.exceptionOrNull()?.message}")
                                }
                                if (existingConvId == null && persistOutcome?.isSuccess == true) {
                                    launch {
                                        val smartTitle = aiService.generateConversationTitle(effectiveUserDisplayText)
                                        repository.renameConversation(currentUserId, convId, smartTitle)
                                    }
                                }
                                val saveRes = repository.addMessage(
                                    userId = currentUserId,
                                    conversationId = convId,
                                    role = "model",
                                    content = fullReply,
                                    sequence = modelSequence
                                )
                                if (saveRes.isSuccess) {
                                    repository.updateConversationMeta(
                                        userId = currentUserId,
                                        conversationId = convId,
                                        preview = fullReply.replace(MARKDOWN_STRIP_REGEX, "").take(140),
                                        messageCount = modelSequence
                                    )
                                } else {
                                    Log.w(TAG, "Background reply sync warning: ${saveRes.exceptionOrNull()?.message}")
                                }
                            }
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI generation timed out", e)
                val friendly = VollerAiService.mapFriendlyAiError(e)
                _errorBanner.value = friendly
                if (voiceMode) _liveVoiceError.value = friendly
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Chat turn failed", e)
                val friendly = VollerAiService.mapFriendlyAiError(e)
                _errorBanner.value = friendly
                if (voiceMode) _liveVoiceError.value = friendly
            } finally {
                _isGenerating.value = false
                _streamingText.value = ""
                activeGenerationJob = null
            }
        }
    }

    fun regenerateLastResponse() {
        if (_isGenerating.value) return
        val messages = (messagesState.value as? UiState.Success)?.data.orEmpty()
        if (messages.isEmpty()) return
        val lastUserIndex = messages.indexOfLast { it.role == "user" }
        if (lastUserIndex < 0) return

        val lastUserMsg = messages[lastUserIndex]
        val historyBeforeUser = messages.take(lastUserIndex)
        val convId = _activeConversationId.value

        viewModelScope.launch {
            if (convId != null && userProfile.value.saveHistory) {
                clearOptimisticForConversation(convId)
                repository.deleteMessagesFromSequence(currentUserId, convId, lastUserMsg.sequence)
            } else {
                _ephemeralMessages.value = messages.take(lastUserIndex + 1)
            }
            executeChatTurn(
                prompt = lastUserMsg.content,
                attachments = emptyList(),
                voiceMode = false,
                skipUserMessageWrite = true,
                overrideHistory = historyBeforeUser
            )
        }
    }

    fun editUserMessage(message: ChatMessage, newContent: String) {
        val cleaned = newContent.trim()
        if (cleaned.isEmpty() || _isGenerating.value) return
        val messages = (messagesState.value as? UiState.Success)?.data.orEmpty()
        val msgIndex = messages.indexOfFirst { it.id == message.id }
        if (msgIndex < 0) return

        val historyBefore = messages.take(msgIndex)
        val convId = _activeConversationId.value

        viewModelScope.launch {
            if (convId != null && userProfile.value.saveHistory) {
                clearOptimisticForConversation(convId)
                repository.updateMessageContent(currentUserId, convId, message.id, cleaned)
                repository.deleteMessagesFromSequence(currentUserId, convId, message.sequence)
            } else {
                val updated = message.copy(content = cleaned)
                _ephemeralMessages.value = historyBefore + updated
            }
            executeChatTurn(
                prompt = cleaned,
                attachments = emptyList(),
                voiceMode = false,
                skipUserMessageWrite = true,
                overrideHistory = historyBefore
            )
        }
    }

    // ==================== CONVERSATION MANAGEMENT ====================

    fun renameConversation(conversationId: String, newTitle: String) {
        viewModelScope.launch {
            repository.renameConversation(currentUserId, conversationId, newTitle)
                .onSuccess { _statusToast.value = "Conversation renamed" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Rename failed" }
        }
    }

    fun assignConversationToProject(conversationId: String, projectId: String?) {
        viewModelScope.launch {
            repository.assignConversationToProject(currentUserId, conversationId, projectId)
                .onSuccess { _statusToast.value = "Updated project assignment" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to move conversation" }
        }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            if (_activeConversationId.value == conversationId) {
                startNewChat()
            }
            clearOptimisticForConversation(conversationId)
            repository.deleteConversation(currentUserId, conversationId)
                .onSuccess { _statusToast.value = "Conversation deleted" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Delete failed" }
        }
    }

    // ==================== PROJECTS ====================

    fun createProject(name: String, description: String, instructions: String) {
        viewModelScope.launch {
            repository.createProject(currentUserId, name, description, instructions)
                .onSuccess { _statusToast.value = "Project created" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to create project" }
        }
    }

    fun updateProject(projectId: String, name: String, description: String, instructions: String) {
        viewModelScope.launch {
            repository.updateProject(currentUserId, projectId, name, description, instructions)
                .onSuccess { _statusToast.value = "Project updated" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to update project" }
        }
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch {
            if (_activeProjectId.value == projectId) _activeProjectId.value = null
            repository.deleteProject(currentUserId, projectId)
                .onSuccess { _statusToast.value = "Project deleted" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to delete project" }
        }
    }

    // ==================== LIBRARY & IMAGES ====================

    fun deleteLibraryItem(item: LibraryItem) {
        viewModelScope.launch {
            encryptedVault.deleteEncrypted(item.localVaultKey)
            repository.deleteLibraryItem(currentUserId, item.id)
                .onSuccess {
                    refreshVaultSize()
                    _statusToast.value = "Deleted ${item.fileName}"
                }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to delete item" }
        }
    }

    // ==================== SCHEDULED TASKS ====================

    fun createScheduledTask(
        title: String,
        prompt: String,
        scheduleLabel: String,
        cadence: String,
        nextRunAtMillis: Long
    ) {
        viewModelScope.launch {
            repository.createScheduledTask(
                currentUserId, title, prompt, scheduleLabel, cadence, nextRunAtMillis
            )
                .onSuccess { _statusToast.value = "Scheduled task created" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to create task" }
        }
    }

    fun updateScheduledTask(
        taskId: String,
        title: String,
        prompt: String,
        scheduleLabel: String,
        cadence: String,
        nextRunAtMillis: Long,
        enabled: Boolean
    ) {
        viewModelScope.launch {
            repository.updateScheduledTask(
                currentUserId, taskId, title, prompt, scheduleLabel, cadence, nextRunAtMillis, enabled
            )
                .onSuccess { _statusToast.value = "Task updated" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to update task" }
        }
    }

    fun toggleScheduledTask(taskId: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.toggleScheduledTask(currentUserId, taskId, enabled)
        }
    }

    fun deleteScheduledTask(taskId: String) {
        viewModelScope.launch {
            repository.deleteScheduledTask(currentUserId, taskId)
                .onSuccess { _statusToast.value = "Scheduled task deleted" }
        }
    }

    fun runScheduledTaskNow(task: ScheduledTask) {
        if (_runningTaskId.value != null) return
        viewModelScope.launch {
            _runningTaskId.value = task.id
            try {
                val result = aiService.runScheduledPrompt(task.prompt, userProfile.value.language)
                val nextRun = when (task.cadence) {
                    "daily" -> System.currentTimeMillis() + 86_400_000L
                    "weekly" -> System.currentTimeMillis() + 7 * 86_400_000L
                    else -> task.nextRunAtMillis
                }
                repository.recordScheduledTaskRun(currentUserId, task.id, result, nextRun)
                _statusToast.value = "Completed \"${task.title}\""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _errorBanner.value = VollerAiService.mapFriendlyAiError(e)
            } finally {
                _runningTaskId.value = null
            }
        }
    }

    // ==================== LIVE VOICE & TTS ====================

    fun toggleSpeakMessage(message: ChatMessage) {
        if (speakingMessageId.value == message.id) {
            voiceEngine.stopSpeaking()
        } else {
            voiceEngine.speak(message.content, messageId = message.id)
        }
    }

    fun previewSelectedVoice(voiceId: String) {
        val profile = userProfile.value
        voiceEngine.previewVoice(voiceId, profile.speechRate.toFloat(), profile.language)
    }

    fun openLiveVoice() {
        isLiveVoiceActive = true
        _liveVoiceError.value = null
        _destination.value = AppDestination.LIVE_VOICE
    }

    fun startLiveVoiceListening() {
        isLiveVoiceActive = true
        _liveVoiceError.value = null
        voiceEngine.startListening(
            languageCode = userProfile.value.language,
            onResult = { transcript ->
                if (!isLiveVoiceActive) return@startListening
                voiceEngine.setThinkingPhase()
                executeChatTurn(
                    prompt = transcript,
                    attachments = emptyList(),
                    voiceMode = true,
                    onVoiceReplyReady = { reply ->
                        _liveVoiceLastReply.value = reply
                        if (isLiveVoiceActive) {
                            voiceEngine.speak(reply) {
                                if (isLiveVoiceActive && _destination.value == AppDestination.LIVE_VOICE) {
                                    startLiveVoiceListening()
                                }
                            }
                        }
                    }
                )
            },
            onError = { msg ->
                _liveVoiceError.value = msg
            }
        )
    }

    fun interruptOrToggleVoice() {
        when (voicePhase.value) {
            LiveVoicePhase.SPEAKING -> {
                voiceEngine.stopSpeaking()
                startLiveVoiceListening()
            }
            LiveVoicePhase.THINKING -> {
                stopGenerating()
                voiceEngine.stopAll()
                startLiveVoiceListening()
            }
            LiveVoicePhase.LISTENING -> {
                voiceEngine.stopAll()
            }
            LiveVoicePhase.IDLE -> {
                startLiveVoiceListening()
            }
        }
    }

    fun endLiveVoice() {
        isLiveVoiceActive = false
        stopGenerating()
        voiceEngine.stopAll()
        _destination.value = AppDestination.CHAT
    }

    // ==================== SETTINGS & ACCOUNT MANAGEMENT ====================

    fun updateSettings(
        voiceId: String? = null,
        speechRate: Double? = null,
        language: String? = null,
        themeMode: String? = null,
        reasoningMode: String? = null,
        autoScroll: Boolean? = null,
        saveHistory: Boolean? = null,
        displayName: String? = null
    ) {
        viewModelScope.launch {
            repository.updateUserSettings(
                userId = currentUserId,
                voiceId = voiceId,
                speechRate = speechRate,
                language = language,
                themeMode = themeMode,
                reasoningMode = reasoningMode,
                autoScroll = autoScroll,
                saveHistory = saveHistory,
                displayName = displayName
            ).onFailure {
                _errorBanner.value = it.localizedMessage ?: "Unable to save settings"
            }
        }
    }

    fun updateAccountEmail(newEmail: String, onResult: (Result<String>) -> Unit) {
        val sb = supabaseAuth
        if (sb == null || sb.session.value == null) {
            onResult(Result.failure(IllegalStateException("Email updates are managed through your Supabase Email account.")))
            return
        }
        viewModelScope.launch {
            val res = sb.updateEmail(newEmail)
            res.onSuccess { msg -> _statusToast.value = msg }
            onResult(res)
        }
    }

    fun updateAccountPassword(newPassword: String, onResult: (Result<Unit>) -> Unit) {
        val sb = supabaseAuth
        if (sb == null || sb.session.value == null) {
            onResult(Result.failure(IllegalStateException("Password updates are available for Supabase Email accounts.")))
            return
        }
        viewModelScope.launch {
            val res = sb.updatePassword(newPassword)
            res.onSuccess { _statusToast.value = "Password updated successfully" }
            onResult(res)
        }
    }

    fun resendAccountVerificationEmail() {
        val sb = supabaseAuth ?: return
        val email = sb.session.value?.email ?: userProfile.value.email ?: return
        viewModelScope.launch {
            sb.resendVerificationEmail(email)
                .onSuccess { _statusToast.value = "Verification email sent to $email" }
                .onFailure { _errorBanner.value = it.message ?: "Failed to resend verification email" }
        }
    }

    fun refreshAccountStatus() {
        val sb = supabaseAuth ?: return
        viewModelScope.launch {
            sb.refreshCurrentUser()
                .onSuccess { _statusToast.value = "Account status refreshed" }
                .onFailure { _errorBanner.value = it.message ?: "Unable to refresh account" }
        }
    }

    fun deleteUserAccount(onDeleted: () -> Unit, onError: (String) -> Unit) {
        val sb = supabaseAuth
        viewModelScope.launch {
            if (sb != null && sb.session.value != null) {
                val res = sb.deleteAccount()
                res.onSuccess {
                    encryptedVault.clearAll()
                    onDeleted()
                }.onFailure { err ->
                    onError(err.message ?: "Account deletion failed.")
                }
            } else {
                // Google/Firebase-only session: clear user conversations & vault, then sign out
                repository.deleteAllConversations(currentUserId)
                encryptedVault.clearAll()
                onDeleted()
            }
        }
    }

    fun clearLocalEncryptedCache() {
        viewModelScope.launch {
            val count = encryptedVault.clearAll()
            refreshVaultSize()
            _statusToast.value = "Cleared $count encrypted local file${if (count == 1) "" else "s"}"
        }
    }

    fun deleteAllChats() {
        viewModelScope.launch {
            startNewChat()
            _optimisticMessages.value = emptyMap()
            repository.deleteAllConversations(currentUserId)
                .onSuccess { _statusToast.value = "All conversations cleared" }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to clear history" }
        }
    }

    fun prepareForSignOut() {
        isLiveVoiceActive = false
        stopGenerating()
        voiceEngine.stopAll()
    }

    override fun onCleared() {
        super.onCleared()
        activeGenerationJob?.cancel()
        voiceEngine.release()
    }

    private companion object {
        const val TAG = "VollerViewModel"
        val MARKDOWN_STRIP_REGEX = Regex("[#*`]+")
    }
}
