package com.example.data.repository

import com.example.data.model.ChatMessage
import com.example.data.model.Conversation
import com.example.data.model.LibraryItem
import com.example.data.model.Project
import com.example.data.model.ScheduledTask
import com.example.data.model.UserProfile
import kotlinx.coroutines.flow.Flow

/**
 * Unified data repository interface implemented by both SupabaseDataRepository
 * (Supabase PostgreSQL + Storage + RLS) and VollerRepository (Firebase Firestore fallback).
 */
interface VollerDataStore {
    suspend fun ensureUserProfile(
        userId: String,
        displayName: String?,
        email: String?,
        photoUrl: String?
    ): Result<Unit>

    fun observeUserProfile(userId: String): Flow<UserProfile>

    suspend fun updateUserSettings(
        userId: String,
        voiceId: String? = null,
        speechRate: Double? = null,
        language: String? = null,
        themeMode: String? = null,
        reasoningMode: String? = null,
        autoScroll: Boolean? = null,
        saveHistory: Boolean? = null,
        displayName: String? = null
    ): Result<Unit>

    fun observeConversations(userId: String): Flow<List<Conversation>>
    fun allocateConversationId(userId: String): String
    suspend fun createConversation(
        userId: String,
        title: String,
        projectId: String? = null,
        preview: String = "",
        conversationId: String? = null
    ): Result<String>

    suspend fun renameConversation(userId: String, conversationId: String, newTitle: String): Result<Unit>
    suspend fun assignConversationToProject(userId: String, conversationId: String, projectId: String?): Result<Unit>
    suspend fun updateConversationMeta(
        userId: String,
        conversationId: String,
        preview: String,
        messageCount: Long,
        newTitle: String? = null
    ): Result<Unit>

    suspend fun deleteConversation(userId: String, conversationId: String): Result<Unit>
    suspend fun deleteAllConversations(userId: String): Result<Unit>

    fun observeMessages(userId: String, conversationId: String): Flow<List<ChatMessage>>
    suspend fun addMessage(
        userId: String,
        conversationId: String,
        role: String,
        content: String,
        sequence: Long,
        attachmentName: String? = null,
        attachmentType: String? = null,
        attachmentId: String? = null
    ): Result<String>

    suspend fun updateMessageContent(
        userId: String,
        conversationId: String,
        messageId: String,
        newContent: String
    ): Result<Unit>

    suspend fun deleteMessagesFromSequence(
        userId: String,
        conversationId: String,
        fromSequenceExclusive: Long
    ): Result<Unit>

    fun observeProjects(userId: String): Flow<List<Project>>
    suspend fun createProject(
        userId: String,
        name: String,
        description: String,
        instructions: String
    ): Result<String>

    suspend fun updateProject(
        userId: String,
        projectId: String,
        name: String,
        description: String,
        instructions: String
    ): Result<Unit>

    suspend fun deleteProject(userId: String, projectId: String): Result<Unit>

    fun observeLibrary(userId: String): Flow<List<LibraryItem>>
    suspend fun addLibraryItem(
        userId: String,
        fileName: String,
        mimeType: String,
        category: String,
        sizeBytes: Long,
        extractedSummary: String,
        localVaultKey: String?,
        conversationId: String?,
        rawBytesForCloudStorage: ByteArray? = null
    ): Result<String>

    suspend fun deleteLibraryItem(userId: String, itemId: String): Result<Unit>

    fun observeScheduledTasks(userId: String): Flow<List<ScheduledTask>>
    suspend fun createScheduledTask(
        userId: String,
        title: String,
        prompt: String,
        scheduleLabel: String,
        cadence: String,
        nextRunAtMillis: Long
    ): Result<String>

    suspend fun updateScheduledTask(
        userId: String,
        taskId: String,
        title: String,
        prompt: String,
        scheduleLabel: String,
        cadence: String,
        nextRunAtMillis: Long,
        enabled: Boolean
    ): Result<Unit>

    suspend fun toggleScheduledTask(userId: String, taskId: String, enabled: Boolean): Result<Unit>
    suspend fun recordScheduledTaskRun(
        userId: String,
        taskId: String,
        summary: String,
        nextRunAtMillis: Long
    ): Result<Unit>

    suspend fun deleteScheduledTask(userId: String, taskId: String): Result<Unit>
}
