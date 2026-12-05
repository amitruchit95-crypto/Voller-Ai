package com.example.supabase

import android.util.Log
import com.example.data.model.ChatMessage
import com.example.data.model.Conversation
import com.example.data.model.LibraryItem
import com.example.data.model.Project
import com.example.data.model.ScheduledTask
import com.example.data.model.UserProfile
import com.example.data.repository.VollerDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Supabase PostgreSQL + Supabase Storage implementation of VollerDataStore.
 * All requests authenticate with the user's Supabase JWT (RLS enforced server-side)
 * and automatically refresh expired tokens on HTTP 401.
 */
class SupabaseDataRepository(
    private val authManager: SupabaseAuthManager
) : VollerDataStore {

    private val client = authManager.httpClient
    private val profileFlow = MutableStateFlow(UserProfile())
    private val conversationsFlow = MutableStateFlow<List<Conversation>>(emptyList())
    private val projectsFlow = MutableStateFlow<List<Project>>(emptyList())
    private val libraryFlow = MutableStateFlow<List<LibraryItem>>(emptyList())
    private val scheduledFlow = MutableStateFlow<List<ScheduledTask>>(emptyList())
    private val messageFlows = ConcurrentHashMap<String, MutableStateFlow<List<ChatMessage>>>()

    private fun messageFlowFor(conversationId: String): MutableStateFlow<List<ChatMessage>> =
        messageFlows.getOrPut(conversationId) { MutableStateFlow(emptyList()) }

    private fun restUrl(table: String, params: Map<String, String> = emptyMap()): String {
        val builder = "${SupabaseConfig.projectUrl}/rest/v1/$table".toHttpUrl().newBuilder()
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    private suspend fun executeRest(
        method: String,
        url: String,
        body: String? = null,
        prefer: String? = null,
        retryOn401: Boolean = true
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!SupabaseConfig.isConfigured) {
            return@withContext Result.failure(IllegalStateException(SupabaseConfig.missingConfigMessage()))
        }
        val token = authManager.getValidAccessToken()
            ?: return@withContext Result.failure(IllegalStateException("Session expired. Please sign in again."))

        try {
            val reqBuilder = Request.Builder()
                .url(url)
                .addHeader("apikey", SupabaseConfig.publishableKey)
                .addHeader("Authorization", "Bearer $token")
                .addHeader("Accept", "application/json")
            if (!prefer.isNullOrBlank()) {
                reqBuilder.addHeader("Prefer", prefer)
            }
            val reqBody = body?.toRequestBody(JSON_MEDIA_TYPE)
            when (method) {
                "GET" -> reqBuilder.get()
                "POST" -> reqBuilder.post(reqBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
                "PATCH" -> reqBuilder.patch(reqBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
                "DELETE" -> reqBuilder.delete(reqBody)
                else -> reqBuilder.get()
            }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                val respBody = resp.body?.string().orEmpty()
                if (resp.code == 401 && retryOn401) {
                    val refreshed = authManager.getValidAccessToken(forceRefresh = true)
                    if (!refreshed.isNullOrBlank()) {
                        return@withContext executeRest(method, url, body, prefer, retryOn401 = false)
                    }
                }
                if (resp.isSuccessful) {
                    Result.success(respBody)
                } else {
                    val err = parsePostgrestError(resp.code, respBody)
                    Log.w(TAG, "Supabase REST $method $url failed (${resp.code}): $err")
                    Result.failure(IllegalStateException(err))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Supabase network error on $method", e)
            Result.failure(IllegalStateException(e.localizedMessage ?: "Unable to reach Supabase."))
        }
    }

    private fun parsePostgrestError(code: Int, rawBody: String): String {
        val json = runCatching { JSONObject(rawBody) }.getOrNull()
        val msg = json?.optString("message")?.takeIf { it.isNotBlank() }
            ?: json?.optString("error")?.takeIf { it.isNotBlank() }
            ?: rawBody.take(200)
        return when {
            code == 404 || msg.contains("PGRST205", ignoreCase = true) || msg.contains("does not exist", ignoreCase = true) ->
                "Supabase tables are not initialized yet. Run supabase/schema.sql in your Supabase SQL Editor."
            code == 401 ->
                "Your session expired. Please sign in again."
            code == 403 ->
                "Access denied by Supabase Row Level Security policy."
            else -> msg.ifBlank { "Supabase request failed (HTTP $code)." }
        }
    }

    // ==================== USER PROFILE ====================

    override suspend fun ensureUserProfile(
        userId: String,
        displayName: String?,
        email: String?,
        photoUrl: String?
    ): Result<Unit> {
        val existing = fetchProfile(userId)
        if (existing != null) {
            profileFlow.value = existing
            return Result.success(Unit)
        }
        val cleanName = displayName?.trim()?.take(80)?.ifBlank { null }
            ?: email?.substringBefore("@")?.take(80)?.ifBlank { "User" }
            ?: "User"
        val payload = JSONObject().apply {
            put("id", userId)
            if (!email.isNullOrBlank()) put("email", email.trim().take(160))
            put("display_name", cleanName)
            if (!photoUrl.isNullOrBlank()) put("photo_url", photoUrl.trim().take(500))
        }
        val url = restUrl("profiles", mapOf("on_conflict" to "id"))
        val res = executeRest(
            method = "POST",
            url = url,
            body = payload.toString(),
            prefer = "resolution=merge-duplicates,return=representation"
        )
        res.onSuccess { body ->
            val arr = runCatching { JSONArray(body) }.getOrNull()
            val obj = arr?.optJSONObject(0)
            if (obj != null) {
                profileFlow.value = obj.toUserProfile()
            } else {
                profileFlow.value = UserProfile(
                    id = userId,
                    userId = userId,
                    displayName = cleanName,
                    email = email,
                    photoUrl = photoUrl
                )
            }
        }
        return res.map { Unit }
    }

    private suspend fun fetchProfile(userId: String): UserProfile? {
        val url = restUrl("profiles", mapOf("id" to "eq.$userId", "select" to "*", "limit" to "1"))
        val res = executeRest("GET", url).getOrNull() ?: return null
        val arr = runCatching { JSONArray(res) }.getOrNull() ?: return null
        return arr.optJSONObject(0)?.toUserProfile()
    }

    override fun observeUserProfile(userId: String): Flow<UserProfile> =
        profileFlow.asStateFlow().onStart {
            fetchProfile(userId)?.let { profileFlow.value = it }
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
        val updates = JSONObject()
        voiceId?.takeIf { it in VALID_VOICES }?.let { updates.put("voice_id", it) }
        speechRate?.coerceIn(0.5, 2.0)?.let { updates.put("speech_rate", it) }
        language?.takeIf { it in VALID_LANGUAGES }?.let { updates.put("language", it) }
        themeMode?.takeIf { it in VALID_THEMES }?.let { updates.put("theme_mode", it) }
        reasoningMode?.takeIf { it in VALID_REASONING }?.let { updates.put("reasoning_mode", it) }
        autoScroll?.let { updates.put("auto_scroll", it) }
        saveHistory?.let { updates.put("save_history", it) }
        displayName?.trim()?.take(80)?.takeIf { it.isNotEmpty() }?.let { updates.put("display_name", it) }

        val url = restUrl("profiles", mapOf("id" to "eq.$userId"))
        val res = executeRest("PATCH", url, updates.toString(), prefer = "return=representation")
        res.onSuccess { body ->
            val obj = runCatching { JSONArray(body).optJSONObject(0) }.getOrNull()
            if (obj != null) {
                profileFlow.value = obj.toUserProfile()
            } else {
                profileFlow.value = profileFlow.value.copy(
                    voiceId = voiceId ?: profileFlow.value.voiceId,
                    speechRate = speechRate ?: profileFlow.value.speechRate,
                    language = language ?: profileFlow.value.language,
                    themeMode = themeMode ?: profileFlow.value.themeMode,
                    reasoningMode = reasoningMode ?: profileFlow.value.reasoningMode,
                    autoScroll = autoScroll ?: profileFlow.value.autoScroll,
                    saveHistory = saveHistory ?: profileFlow.value.saveHistory,
                    displayName = displayName ?: profileFlow.value.displayName
                )
            }
        }
        return res.map { Unit }
    }

    // ==================== CONVERSATIONS ====================

    private suspend fun refreshConversations(userId: String) {
        val url = restUrl(
            "conversations",
            mapOf(
                "user_id" to "eq.$userId",
                "select" to "*",
                "order" to "updated_at.desc"
            )
        )
        executeRest("GET", url).onSuccess { body ->
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return@onSuccess
            conversationsFlow.value = (0 until arr.length()).map { arr.getJSONObject(it).toConversation() }
        }
    }

    override fun observeConversations(userId: String): Flow<List<Conversation>> =
        conversationsFlow.asStateFlow().onStart { refreshConversations(userId) }

    override fun allocateConversationId(userId: String): String = UUID.randomUUID().toString()

    override suspend fun createConversation(
        userId: String,
        title: String,
        projectId: String?,
        preview: String,
        conversationId: String?
    ): Result<String> {
        val id = conversationId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("id", id)
            put("user_id", userId)
            put("title", title.trim().take(120).ifBlank { "New Chat" })
            if (!projectId.isNullOrBlank()) put("project_id", projectId)
            put("last_message_preview", preview.trim().take(300))
            put("message_count", 0L)
        }
        val res = executeRest("POST", restUrl("conversations"), payload.toString(), prefer = "return=representation")
        res.onSuccess { refreshConversations(userId) }
        return res.map { id }
    }

    override suspend fun renameConversation(userId: String, conversationId: String, newTitle: String): Result<Unit> {
        val clean = newTitle.trim().take(120)
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Title cannot be empty"))
        val payload = JSONObject().put("title", clean)
        val url = restUrl("conversations", mapOf("id" to "eq.$conversationId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshConversations(userId) }
        return res.map { Unit }
    }

    override suspend fun assignConversationToProject(
        userId: String,
        conversationId: String,
        projectId: String?
    ): Result<Unit> {
        val payload = JSONObject().put("project_id", projectId ?: JSONObject.NULL)
        val url = restUrl("conversations", mapOf("id" to "eq.$conversationId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshConversations(userId) }
        return res.map { Unit }
    }

    override suspend fun updateConversationMeta(
        userId: String,
        conversationId: String,
        preview: String,
        messageCount: Long,
        newTitle: String?
    ): Result<Unit> {
        val payload = JSONObject().apply {
            put("last_message_preview", preview.trim().take(300))
            put("message_count", messageCount.coerceIn(0L, 10000L))
            if (!newTitle.isNullOrBlank()) put("title", newTitle.trim().take(120))
        }
        val url = restUrl("conversations", mapOf("id" to "eq.$conversationId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshConversations(userId) }
        return res.map { Unit }
    }

    override suspend fun deleteConversation(userId: String, conversationId: String): Result<Unit> {
        val url = restUrl("conversations", mapOf("id" to "eq.$conversationId", "user_id" to "eq.$userId"))
        val res = executeRest("DELETE", url)
        res.onSuccess {
            messageFlows.remove(conversationId)
            refreshConversations(userId)
        }
        return res.map { Unit }
    }

    override suspend fun deleteAllConversations(userId: String): Result<Unit> {
        val url = restUrl("conversations", mapOf("user_id" to "eq.$userId"))
        val res = executeRest("DELETE", url)
        res.onSuccess {
            messageFlows.clear()
            conversationsFlow.value = emptyList()
        }
        return res.map { Unit }
    }

    // ==================== MESSAGES ====================

    private suspend fun refreshMessages(userId: String, conversationId: String) {
        val url = restUrl(
            "messages",
            mapOf(
                "conversation_id" to "eq.$conversationId",
                "user_id" to "eq.$userId",
                "select" to "*",
                "order" to "sequence.asc"
            )
        )
        executeRest("GET", url).onSuccess { body ->
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return@onSuccess
            messageFlowFor(conversationId).value =
                (0 until arr.length()).map { arr.getJSONObject(it).toChatMessage() }
        }
    }

    override fun observeMessages(userId: String, conversationId: String): Flow<List<ChatMessage>> =
        messageFlowFor(conversationId).asStateFlow().onStart {
            refreshMessages(userId, conversationId)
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
        val id = UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("id", id)
            put("conversation_id", conversationId)
            put("user_id", userId)
            put("role", role)
            put("content", content.take(65000))
            put("sequence", sequence.coerceIn(0L, 100000L))
            if (!attachmentName.isNullOrBlank()) put("attachment_name", attachmentName.trim().take(200))
            if (!attachmentType.isNullOrBlank()) put("attachment_type", attachmentType)
            if (!attachmentId.isNullOrBlank()) put("attachment_id", attachmentId)
        }
        val res = executeRest("POST", restUrl("messages"), payload.toString(), prefer = "return=representation")
        res.onSuccess {
            val newMsg = ChatMessage(
                id = id,
                role = role,
                content = content.take(65000),
                sequence = sequence,
                attachmentName = attachmentName,
                attachmentType = attachmentType,
                attachmentId = attachmentId
            )
            val flow = messageFlowFor(conversationId)
            flow.value = (flow.value.filterNot { it.id == id } + newMsg).sortedBy { it.sequence }
        }
        return res.map { id }
    }

    override suspend fun updateMessageContent(
        userId: String,
        conversationId: String,
        messageId: String,
        newContent: String
    ): Result<Unit> {
        val payload = JSONObject().put("content", newContent.take(65000))
        val url = restUrl("messages", mapOf("id" to "eq.$messageId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshMessages(userId, conversationId) }
        return res.map { Unit }
    }

    override suspend fun deleteMessagesFromSequence(
        userId: String,
        conversationId: String,
        fromSequenceExclusive: Long
    ): Result<Unit> {
        val url = restUrl(
            "messages",
            mapOf(
                "conversation_id" to "eq.$conversationId",
                "user_id" to "eq.$userId",
                "sequence" to "gt.$fromSequenceExclusive"
            )
        )
        val res = executeRest("DELETE", url)
        res.onSuccess { refreshMessages(userId, conversationId) }
        return res.map { Unit }
    }

    // ==================== PROJECTS ====================

    private suspend fun refreshProjects(userId: String) {
        val url = restUrl(
            "projects",
            mapOf("user_id" to "eq.$userId", "select" to "*", "order" to "updated_at.desc")
        )
        executeRest("GET", url).onSuccess { body ->
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return@onSuccess
            projectsFlow.value = (0 until arr.length()).map { arr.getJSONObject(it).toProject() }
        }
    }

    override fun observeProjects(userId: String): Flow<List<Project>> =
        projectsFlow.asStateFlow().onStart { refreshProjects(userId) }

    override suspend fun createProject(
        userId: String,
        name: String,
        description: String,
        instructions: String
    ): Result<String> {
        val id = UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("id", id)
            put("user_id", userId)
            put("name", name.trim().take(80))
            put("description", description.trim().take(300))
            put("instructions", instructions.trim().take(2000))
        }
        val res = executeRest("POST", restUrl("projects"), payload.toString(), prefer = "return=representation")
        res.onSuccess { refreshProjects(userId) }
        return res.map { id }
    }

    override suspend fun updateProject(
        userId: String,
        projectId: String,
        name: String,
        description: String,
        instructions: String
    ): Result<Unit> {
        val payload = JSONObject().apply {
            put("name", name.trim().take(80))
            put("description", description.trim().take(300))
            put("instructions", instructions.trim().take(2000))
        }
        val url = restUrl("projects", mapOf("id" to "eq.$projectId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshProjects(userId) }
        return res.map { Unit }
    }

    override suspend fun deleteProject(userId: String, projectId: String): Result<Unit> {
        val url = restUrl("projects", mapOf("id" to "eq.$projectId", "user_id" to "eq.$userId"))
        val res = executeRest("DELETE", url)
        res.onSuccess { refreshProjects(userId) }
        return res.map { Unit }
    }

    // ==================== LIBRARY & SUPABASE STORAGE ====================

    private suspend fun refreshLibrary(userId: String) {
        val url = restUrl(
            "library_items",
            mapOf("user_id" to "eq.$userId", "select" to "*", "order" to "created_at.desc")
        )
        executeRest("GET", url).onSuccess { body ->
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return@onSuccess
            libraryFlow.value = (0 until arr.length()).map { arr.getJSONObject(it).toLibraryItem() }
        }
    }

    override fun observeLibrary(userId: String): Flow<List<LibraryItem>> =
        libraryFlow.asStateFlow().onStart { refreshLibrary(userId) }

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
        val id = UUID.randomUUID().toString()
        var storagePath: String? = null
        if (rawBytesForCloudStorage != null && rawBytesForCloudStorage.isNotEmpty() && rawBytesForCloudStorage.size <= 25 * 1024 * 1024) {
            val safeExt = fileName.substringAfterLast('.', "bin").filter { it.isLetterOrDigit() }.take(8).ifBlank { "bin" }
            val objectPath = "$userId/${id}.$safeExt"
            if (uploadToPrivateStorage(objectPath, mimeType, rawBytesForCloudStorage)) {
                storagePath = objectPath
            }
        }
        val payload = JSONObject().apply {
            put("id", id)
            put("user_id", userId)
            put("file_name", fileName.trim().take(200).ifBlank { "Uploaded File" })
            put("mime_type", mimeType.trim().take(120).ifBlank { "application/octet-stream" })
            put("category", category)
            put("size_bytes", sizeBytes.coerceIn(0L, 52_428_800L))
            put("extracted_summary", extractedSummary.trim().take(4000))
            if (!storagePath.isNullOrBlank()) put("storage_path", storagePath)
            if (!localVaultKey.isNullOrBlank()) put("local_vault_key", localVaultKey.take(160))
            if (!conversationId.isNullOrBlank()) put("conversation_id", conversationId)
        }
        val res = executeRest("POST", restUrl("library_items"), payload.toString(), prefer = "return=representation")
        res.onSuccess { refreshLibrary(userId) }
        return res.map { id }
    }

    override suspend fun deleteLibraryItem(userId: String, itemId: String): Result<Unit> {
        val existing = libraryFlow.value.firstOrNull { it.id == itemId }
        val url = restUrl("library_items", mapOf("id" to "eq.$itemId", "user_id" to "eq.$userId"))
        val res = executeRest("DELETE", url)
        res.onSuccess {
            existing?.storagePath?.let { deleteFromPrivateStorage(it) }
            refreshLibrary(userId)
        }
        return res.map { Unit }
    }

    private suspend fun uploadToPrivateStorage(
        objectPath: String,
        mimeType: String,
        bytes: ByteArray
    ): Boolean = withContext(Dispatchers.IO) {
        val token = authManager.getValidAccessToken() ?: return@withContext false
        try {
            val url = "${SupabaseConfig.projectUrl}/storage/v1/object/${SupabaseConfig.STORAGE_BUCKET}/$objectPath"
            val req = Request.Builder()
                .url(url)
                .addHeader("apikey", SupabaseConfig.publishableKey)
                .addHeader("Authorization", "Bearer $token")
                .addHeader("x-upsert", "true")
                .post(bytes.toRequestBody(mimeType.toMediaType()))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.w(TAG, "Optional Supabase storage upload skipped: ${e.message}")
            false
        }
    }

    private suspend fun deleteFromPrivateStorage(objectPath: String) = withContext(Dispatchers.IO) {
        val token = authManager.getValidAccessToken() ?: return@withContext
        runCatching {
            val url = "${SupabaseConfig.projectUrl}/storage/v1/object/${SupabaseConfig.STORAGE_BUCKET}/$objectPath"
            val req = Request.Builder()
                .url(url)
                .addHeader("apikey", SupabaseConfig.publishableKey)
                .addHeader("Authorization", "Bearer $token")
                .delete()
                .build()
            client.newCall(req).execute().close()
        }
    }

    suspend fun downloadFromPrivateStorage(objectPath: String): ByteArray? = withContext(Dispatchers.IO) {
        val token = authManager.getValidAccessToken() ?: return@withContext null
        try {
            val url = "${SupabaseConfig.projectUrl}/storage/v1/object/authenticated/${SupabaseConfig.STORAGE_BUCKET}/$objectPath"
            val req = Request.Builder()
                .url(url)
                .addHeader("apikey", SupabaseConfig.publishableKey)
                .addHeader("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    // ==================== SCHEDULED TASKS ====================

    private suspend fun refreshScheduledTasks(userId: String) {
        val url = restUrl(
            "scheduled_tasks",
            mapOf("user_id" to "eq.$userId", "select" to "*", "order" to "created_at.desc")
        )
        executeRest("GET", url).onSuccess { body ->
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return@onSuccess
            scheduledFlow.value = (0 until arr.length()).map { arr.getJSONObject(it).toScheduledTask() }
        }
    }

    override fun observeScheduledTasks(userId: String): Flow<List<ScheduledTask>> =
        scheduledFlow.asStateFlow().onStart { refreshScheduledTasks(userId) }

    override suspend fun createScheduledTask(
        userId: String,
        title: String,
        prompt: String,
        scheduleLabel: String,
        cadence: String,
        nextRunAtMillis: Long
    ): Result<String> {
        val id = UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("id", id)
            put("user_id", userId)
            put("title", title.trim().take(100))
            put("prompt", prompt.trim().take(2000))
            put("schedule_label", scheduleLabel.trim().take(80))
            put("cadence", if (cadence in VALID_CADENCES) cadence else "daily")
            put("next_run_at_millis", nextRunAtMillis.coerceAtLeast(0L))
            put("enabled", true)
        }
        val res = executeRest("POST", restUrl("scheduled_tasks"), payload.toString(), prefer = "return=representation")
        res.onSuccess { refreshScheduledTasks(userId) }
        return res.map { id }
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
        val payload = JSONObject().apply {
            put("title", title.trim().take(100))
            put("prompt", prompt.trim().take(2000))
            put("schedule_label", scheduleLabel.trim().take(80))
            put("cadence", if (cadence in VALID_CADENCES) cadence else "daily")
            put("next_run_at_millis", nextRunAtMillis.coerceAtLeast(0L))
            put("enabled", enabled)
        }
        val url = restUrl("scheduled_tasks", mapOf("id" to "eq.$taskId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshScheduledTasks(userId) }
        return res.map { Unit }
    }

    override suspend fun toggleScheduledTask(userId: String, taskId: String, enabled: Boolean): Result<Unit> {
        val payload = JSONObject().put("enabled", enabled)
        val url = restUrl("scheduled_tasks", mapOf("id" to "eq.$taskId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshScheduledTasks(userId) }
        return res.map { Unit }
    }

    override suspend fun recordScheduledTaskRun(
        userId: String,
        taskId: String,
        summary: String,
        nextRunAtMillis: Long
    ): Result<Unit> {
        val payload = JSONObject().apply {
            put("last_run_summary", summary.trim().take(4000))
            put("next_run_at_millis", nextRunAtMillis.coerceAtLeast(0L))
        }
        val url = restUrl("scheduled_tasks", mapOf("id" to "eq.$taskId", "user_id" to "eq.$userId"))
        val res = executeRest("PATCH", url, payload.toString())
        res.onSuccess { refreshScheduledTasks(userId) }
        return res.map { Unit }
    }

    override suspend fun deleteScheduledTask(userId: String, taskId: String): Result<Unit> {
        val url = restUrl("scheduled_tasks", mapOf("id" to "eq.$taskId", "user_id" to "eq.$userId"))
        val res = executeRest("DELETE", url)
        res.onSuccess { refreshScheduledTasks(userId) }
        return res.map { Unit }
    }

    // ==================== JSON MAPPERS ====================

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }

    private fun JSONObject.toUserProfile(): UserProfile {
        val id = optString("id")
        return UserProfile(
            id = id,
            userId = id,
            displayName = optStringOrNull("display_name") ?: "User",
            email = optStringOrNull("email"),
            photoUrl = optStringOrNull("photo_url"),
            voiceId = optStringOrNull("voice_id") ?: "nova",
            speechRate = optDouble("speech_rate", 1.0),
            language = optStringOrNull("language") ?: "auto",
            themeMode = optStringOrNull("theme_mode") ?: "system",
            reasoningMode = optStringOrNull("reasoning_mode") ?: "balanced",
            autoScroll = optBoolean("auto_scroll", true),
            saveHistory = optBoolean("save_history", true)
        )
    }

    private fun JSONObject.toConversation(): Conversation = Conversation(
        id = optString("id"),
        title = optStringOrNull("title") ?: "New Chat",
        projectId = optStringOrNull("project_id"),
        lastMessagePreview = optStringOrNull("last_message_preview") ?: "",
        messageCount = optLong("message_count", 0L)
    )

    private fun JSONObject.toChatMessage(): ChatMessage = ChatMessage(
        id = optString("id"),
        role = optStringOrNull("role") ?: "user",
        content = optString("content"),
        sequence = optLong("sequence", 0L),
        attachmentName = optStringOrNull("attachment_name"),
        attachmentType = optStringOrNull("attachment_type"),
        attachmentId = optStringOrNull("attachment_id")
    )

    private fun JSONObject.toProject(): Project = Project(
        id = optString("id"),
        name = optString("name"),
        description = optString("description"),
        instructions = optString("instructions")
    )

    private fun JSONObject.toLibraryItem(): LibraryItem = LibraryItem(
        id = optString("id"),
        fileName = optString("file_name"),
        mimeType = optString("mime_type"),
        category = optStringOrNull("category") ?: "document",
        sizeBytes = optLong("size_bytes", 0L),
        extractedSummary = optString("extracted_summary"),
        localVaultKey = optStringOrNull("local_vault_key"),
        storagePath = optStringOrNull("storage_path"),
        conversationId = optStringOrNull("conversation_id")
    )

    private fun JSONObject.toScheduledTask(): ScheduledTask = ScheduledTask(
        id = optString("id"),
        title = optString("title"),
        prompt = optString("prompt"),
        scheduleLabel = optString("schedule_label"),
        cadence = optStringOrNull("cadence") ?: "daily",
        nextRunAtMillis = optLong("next_run_at_millis", 0L),
        enabled = optBoolean("enabled", true),
        lastRunSummary = optStringOrNull("last_run_summary")
    )

    private companion object {
        const val TAG = "SupabaseRepo"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val VALID_VOICES = setOf("nova", "aria", "clara", "orion", "atlas")
        val VALID_LANGUAGES = setOf("auto", "en", "hi", "gu", "es", "fr")
        val VALID_THEMES = setOf("system", "light", "dark")
        val VALID_REASONING = setOf("balanced", "deep")
        val VALID_CADENCES = setOf("once", "daily", "weekly")
    }
}
