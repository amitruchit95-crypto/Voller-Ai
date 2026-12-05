package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.model.ChatMessage
import com.example.data.model.Conversation
import com.example.data.model.LibraryItem
import com.example.data.model.Project
import com.example.data.model.ScheduledTask
import com.example.data.model.UserProfile
import com.example.firebase.OperationType
import com.example.firebase.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class VollerRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) : VollerDataStore {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(expectedUid: String? = null): String {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
        if (expectedUid != null) {
            check(uid == expectedUid) { "Signed-in user changed; refusing cross-user access." }
        }
        return uid
    }

    private fun userDoc(uid: String) = db.collection("users").document(uid)

    // ==================== USER PROFILE & SETTINGS ====================

    override suspend fun ensureUserProfile(
        userId: String,
        displayName: String?,
        email: String?,
        photoUrl: String?
    ): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            val docRef = userDoc(uid)
            val snap = docRef.get().await()
            val cleanName = (displayName?.trim()?.take(80)).takeIf { !it.isNullOrBlank() } ?: "User"
            val cleanEmail = email?.trim()?.take(160)?.takeIf { it.isNotBlank() }
            val cleanPhoto = photoUrl?.trim()?.take(500)?.takeIf { it.isNotBlank() }
            if (!snap.exists()) {
                val payload = mapOf(
                    "userId" to uid,
                    "displayName" to cleanName,
                    "email" to cleanEmail,
                    "photoUrl" to cleanPhoto,
                    "voiceId" to "nova",
                    "speechRate" to 1.0,
                    "language" to "auto",
                    "themeMode" to "system",
                    "reasoningMode" to "balanced",
                    "autoScroll" to true,
                    "saveHistory" to true,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null }
                docRef.set(payload).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    override fun observeUserProfile(userId: String): Flow<UserProfile> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid"
        emitAll(
            userDoc(uid).snapshots()
                .map { snapshot ->
                    snapshot.toObject(
                        UserProfile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ) ?: UserProfile(id = uid, userId = uid)
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.GET, path)
                    }
                    throw error
                }
        )
    }

    override suspend fun updateUserSettings(
        userId: String,
        voiceId: String?,
        speechRate: Double?,
        language: String?,
        themeMode: String?,
        reasoningMode: String?,
        autoScroll: Boolean?,
        saveHistory: Boolean?,
        displayName: String?
    ): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            val updates = mutableMapOf<String, Any>("updatedAt" to FieldValue.serverTimestamp())
            voiceId?.takeIf { it in VALID_VOICES }?.let { updates["voiceId"] = it }
            speechRate?.coerceIn(0.5, 2.0)?.let { updates["speechRate"] = it }
            language?.takeIf { it in VALID_LANGUAGES }?.let { updates["language"] = it }
            themeMode?.takeIf { it in VALID_THEMES }?.let { updates["themeMode"] = it }
            reasoningMode?.takeIf { it in VALID_REASONING }?.let { updates["reasoningMode"] = it }
            autoScroll?.let { updates["autoScroll"] = it }
            saveHistory?.let { updates["saveHistory"] = it }
            displayName?.trim()?.take(80)?.takeIf { it.isNotEmpty() }?.let { updates["displayName"] = it }

            userDoc(uid).update(updates).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    // ==================== CONVERSATIONS ====================

    override fun observeConversations(userId: String): Flow<List<Conversation>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/conversations"
        emitAll(
            userDoc(uid).collection("conversations")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        Conversation::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    override fun allocateConversationId(userId: String): String {
        val uid = requireUserId(userId)
        return userDoc(uid).collection("conversations").document().id
    }

    override suspend fun createConversation(
        userId: String,
        title: String,
        projectId: String?,
        preview: String,
        conversationId: String?
    ): Result<String> {
        val path = "users/$userId/conversations"
        return try {
            val uid = requireUserId(userId)
            val docRef = if (conversationId.isNullOrBlank()) {
                userDoc(uid).collection("conversations").document()
            } else {
                userDoc(uid).collection("conversations").document(conversationId)
            }
            val cleanTitle = title.trim().take(120).ifBlank { "New Chat" }
            val cleanPreview = preview.trim().take(300)
            val payload = mapOf(
                "title" to cleanTitle,
                "projectId" to projectId?.takeIf { it.isNotBlank() },
                "lastMessagePreview" to cleanPreview,
                "messageCount" to 0L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null }
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    override suspend fun renameConversation(userId: String, conversationId: String, newTitle: String): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId"
        return try {
            val uid = requireUserId(userId)
            require(conversationId.isNotBlank())
            val cleanTitle = newTitle.trim().take(120)
            require(cleanTitle.isNotEmpty()) { "Title cannot be empty" }
            userDoc(uid).collection("conversations").document(conversationId)
                .update(
                    mapOf(
                        "title" to cleanTitle,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun assignConversationToProject(
        userId: String,
        conversationId: String,
        projectId: String?
    ): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId"
        return try {
            val uid = requireUserId(userId)
            require(conversationId.isNotBlank())
            userDoc(uid).collection("conversations").document(conversationId)
                .update(
                    mapOf(
                        "projectId" to projectId,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun updateConversationMeta(
        userId: String,
        conversationId: String,
        preview: String,
        messageCount: Long,
        newTitle: String?
    ): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId"
        return try {
            val uid = requireUserId(userId)
            val updates = mutableMapOf<String, Any>(
                "lastMessagePreview" to preview.trim().take(300),
                "messageCount" to messageCount.coerceIn(0L, 10000L),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (!newTitle.isNullOrBlank()) {
                updates["title"] = newTitle.trim().take(120)
            }
            userDoc(uid).collection("conversations").document(conversationId).update(updates).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun deleteConversation(userId: String, conversationId: String): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId"
        return try {
            val uid = requireUserId(userId)
            val convRef = userDoc(uid).collection("conversations").document(conversationId)
            val msgs = convRef.collection("messages").get().await()
            val batch = db.batch()
            for (doc in msgs.documents) {
                batch.delete(doc.reference)
            }
            batch.delete(convRef)
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    override suspend fun deleteAllConversations(userId: String): Result<Unit> {
        val path = "users/$userId/conversations"
        return try {
            val uid = requireUserId(userId)
            val convs = userDoc(uid).collection("conversations").get().await()
            for (conv in convs.documents) {
                deleteConversation(uid, conv.id)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    // ==================== MESSAGES ====================

    override fun observeMessages(userId: String, conversationId: String): Flow<List<ChatMessage>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/conversations/$conversationId/messages"
        emitAll(
            userDoc(uid).collection("conversations").document(conversationId)
                .collection("messages")
                .orderBy("sequence", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ChatMessage::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    override suspend fun addMessage(
        userId: String,
        conversationId: String,
        role: String,
        content: String,
        sequence: Long,
        attachmentName: String?,
        attachmentType: String?,
        attachmentId: String?
    ): Result<String> {
        val path = "users/$userId/conversations/$conversationId/messages"
        return try {
            val uid = requireUserId(userId)
            require(role == "user" || role == "model")
            val docRef = userDoc(uid).collection("conversations")
                .document(conversationId).collection("messages").document()
            val payload = mapOf(
                "role" to role,
                "content" to content.take(65000),
                "sequence" to sequence.coerceIn(0L, 100000L),
                "attachmentName" to attachmentName?.trim()?.take(200)?.takeIf { it.isNotEmpty() },
                "attachmentType" to attachmentType?.takeIf { it in VALID_CATEGORIES },
                "attachmentId" to attachmentId?.takeIf { it.isNotBlank() },
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null }
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    override suspend fun updateMessageContent(
        userId: String,
        conversationId: String,
        messageId: String,
        newContent: String
    ): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId/messages/$messageId"
        return try {
            val uid = requireUserId(userId)
            userDoc(uid).collection("conversations").document(conversationId)
                .collection("messages").document(messageId)
                .update(
                    mapOf(
                        "content" to newContent.take(65000),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun deleteMessagesFromSequence(
        userId: String,
        conversationId: String,
        fromSequenceExclusive: Long
    ): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId/messages"
        return try {
            val uid = requireUserId(userId)
            val snap = userDoc(uid).collection("conversations").document(conversationId)
                .collection("messages")
                .whereGreaterThan("sequence", fromSequenceExclusive)
                .get().await()
            if (snap.documents.isNotEmpty()) {
                val batch = db.batch()
                for (doc in snap.documents) {
                    batch.delete(doc.reference)
                }
                batch.commit().await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    // ==================== PROJECTS ====================

    override fun observeProjects(userId: String): Flow<List<Project>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/projects"
        emitAll(
            userDoc(uid).collection("projects")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        Project::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    override suspend fun createProject(
        userId: String,
        name: String,
        description: String,
        instructions: String
    ): Result<String> {
        val path = "users/$userId/projects"
        return try {
            val uid = requireUserId(userId)
            val cleanName = name.trim().take(80)
            require(cleanName.isNotEmpty()) { "Project name cannot be empty" }
            val docRef = userDoc(uid).collection("projects").document()
            val payload = mapOf(
                "name" to cleanName,
                "description" to description.trim().take(300),
                "instructions" to instructions.trim().take(2000),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    override suspend fun updateProject(
        userId: String,
        projectId: String,
        name: String,
        description: String,
        instructions: String
    ): Result<Unit> {
        val path = "users/$userId/projects/$projectId"
        return try {
            val uid = requireUserId(userId)
            val cleanName = name.trim().take(80)
            require(cleanName.isNotEmpty())
            userDoc(uid).collection("projects").document(projectId)
                .update(
                    mapOf(
                        "name" to cleanName,
                        "description" to description.trim().take(300),
                        "instructions" to instructions.trim().take(2000),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun deleteProject(userId: String, projectId: String): Result<Unit> {
        val path = "users/$userId/projects/$projectId"
        return try {
            val uid = requireUserId(userId)
            userDoc(uid).collection("projects").document(projectId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    // ==================== LIBRARY & UPLOADED IMAGES ====================

    override fun observeLibrary(userId: String): Flow<List<LibraryItem>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/library"
        emitAll(
            userDoc(uid).collection("library")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        LibraryItem::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    override suspend fun addLibraryItem(
        userId: String,
        fileName: String,
        mimeType: String,
        category: String,
        sizeBytes: Long,
        extractedSummary: String,
        localVaultKey: String?,
        conversationId: String?,
        rawBytesForCloudStorage: ByteArray?
    ): Result<String> {
        val path = "users/$userId/library"
        return try {
            val uid = requireUserId(userId)
            require(category in VALID_CATEGORIES)
            val docRef = userDoc(uid).collection("library").document()
            val payload = mapOf(
                "fileName" to fileName.trim().take(200).ifBlank { "Uploaded File" },
                "mimeType" to mimeType.trim().take(120).ifBlank { "application/octet-stream" },
                "category" to category,
                "sizeBytes" to sizeBytes.coerceIn(0L, 52_428_800L),
                "extractedSummary" to extractedSummary.trim().take(4000),
                "localVaultKey" to localVaultKey?.take(160)?.takeIf { it.isNotBlank() },
                "conversationId" to conversationId?.takeIf { it.isNotBlank() },
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null }
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    override suspend fun deleteLibraryItem(userId: String, itemId: String): Result<Unit> {
        val path = "users/$userId/library/$itemId"
        return try {
            val uid = requireUserId(userId)
            userDoc(uid).collection("library").document(itemId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    // ==================== SCHEDULED AI TASKS ====================

    override fun observeScheduledTasks(userId: String): Flow<List<ScheduledTask>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/scheduled_tasks"
        emitAll(
            userDoc(uid).collection("scheduled_tasks")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ScheduledTask::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    override suspend fun createScheduledTask(
        userId: String,
        title: String,
        prompt: String,
        scheduleLabel: String,
        cadence: String,
        nextRunAtMillis: Long
    ): Result<String> {
        val path = "users/$userId/scheduled_tasks"
        return try {
            val uid = requireUserId(userId)
            val cleanTitle = title.trim().take(100)
            val cleanPrompt = prompt.trim().take(2000)
            val cleanLabel = scheduleLabel.trim().take(80)
            require(cleanTitle.isNotEmpty() && cleanPrompt.isNotEmpty() && cleanLabel.isNotEmpty())
            val safeCadence = if (cadence in VALID_CADENCES) cadence else "daily"
            val docRef = userDoc(uid).collection("scheduled_tasks").document()
            val payload = mapOf(
                "title" to cleanTitle,
                "prompt" to cleanPrompt,
                "scheduleLabel" to cleanLabel,
                "cadence" to safeCadence,
                "nextRunAtMillis" to nextRunAtMillis.coerceAtLeast(0L),
                "enabled" to true,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    override suspend fun updateScheduledTask(
        userId: String,
        taskId: String,
        title: String,
        prompt: String,
        scheduleLabel: String,
        cadence: String,
        nextRunAtMillis: Long,
        enabled: Boolean
    ): Result<Unit> {
        val path = "users/$userId/scheduled_tasks/$taskId"
        return try {
            val uid = requireUserId(userId)
            val cleanTitle = title.trim().take(100)
            val cleanPrompt = prompt.trim().take(2000)
            val cleanLabel = scheduleLabel.trim().take(80)
            require(cleanTitle.isNotEmpty() && cleanPrompt.isNotEmpty() && cleanLabel.isNotEmpty())
            val safeCadence = if (cadence in VALID_CADENCES) cadence else "daily"
            userDoc(uid).collection("scheduled_tasks").document(taskId)
                .update(
                    mapOf(
                        "title" to cleanTitle,
                        "prompt" to cleanPrompt,
                        "scheduleLabel" to cleanLabel,
                        "cadence" to safeCadence,
                        "nextRunAtMillis" to nextRunAtMillis.coerceAtLeast(0L),
                        "enabled" to enabled,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun toggleScheduledTask(userId: String, taskId: String, enabled: Boolean): Result<Unit> {
        val path = "users/$userId/scheduled_tasks/$taskId"
        return try {
            val uid = requireUserId(userId)
            userDoc(uid).collection("scheduled_tasks").document(taskId)
                .update(
                    mapOf(
                        "enabled" to enabled,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun recordScheduledTaskRun(
        userId: String,
        taskId: String,
        summary: String,
        nextRunAtMillis: Long
    ): Result<Unit> {
        val path = "users/$userId/scheduled_tasks/$taskId"
        return try {
            val uid = requireUserId(userId)
            userDoc(uid).collection("scheduled_tasks").document(taskId)
                .update(
                    mapOf(
                        "lastRunSummary" to summary.trim().take(4000),
                        "nextRunAtMillis" to nextRunAtMillis.coerceAtLeast(0L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    override suspend fun deleteScheduledTask(userId: String, taskId: String): Result<Unit> {
        val path = "users/$userId/scheduled_tasks/$taskId"
        return try {
            val uid = requireUserId(userId)
            userDoc(uid).collection("scheduled_tasks").document(taskId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    private companion object {
        val VALID_VOICES = setOf("nova", "aria", "clara", "orion", "atlas")
        val VALID_LANGUAGES = setOf("auto", "en", "hi", "gu", "es", "fr")
        val VALID_THEMES = setOf("system", "light", "dark")
        val VALID_REASONING = setOf("balanced", "deep")
        val VALID_CATEGORIES = setOf("document", "image", "video")
        val VALID_CADENCES = setOf("once", "daily", "weekly")
    }
}
