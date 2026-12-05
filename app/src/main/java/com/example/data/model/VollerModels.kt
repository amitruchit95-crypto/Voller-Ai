package com.example.data.model

import android.graphics.Bitmap
import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "User",
    val email: String? = null,
    val photoUrl: String? = null,
    val voiceId: String = "nova",
    val speechRate: Double = 1.0,
    val language: String = "auto",
    val themeMode: String = "system",
    val reasoningMode: String = "balanced",
    val autoScroll: Boolean = true,
    val saveHistory: Boolean = true,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class Project(
    @DocumentId val id: String = "",
    val name: String = "",
    val description: String = "",
    val instructions: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class Conversation(
    @DocumentId val id: String = "",
    val title: String = "New Chat",
    val projectId: String? = null,
    val lastMessagePreview: String = "",
    val messageCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class ChatMessage(
    @DocumentId val id: String = "",
    val role: String = "user",
    val content: String = "",
    val sequence: Long = 0L,
    val attachmentName: String? = null,
    val attachmentType: String? = null,
    val attachmentId: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class LibraryItem(
    @DocumentId val id: String = "",
    val fileName: String = "",
    val mimeType: String = "",
    val category: String = "document",
    val sizeBytes: Long = 0L,
    val extractedSummary: String = "",
    val localVaultKey: String? = null,
    val storagePath: String? = null,
    val conversationId: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class ScheduledTask(
    @DocumentId val id: String = "",
    val title: String = "",
    val prompt: String = "",
    val scheduleLabel: String = "",
    val cadence: String = "daily",
    val nextRunAtMillis: Long = 0L,
    val enabled: Boolean = true,
    val lastRunSummary: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

data class VoiceOption(
    val id: String,
    val name: String,
    val gender: String,
    val description: String,
    val pitch: Float,
    val geminiVoiceName: String = "Aoede"
)

object VollerVoiceCatalog {
    val allVoices: List<VoiceOption> = listOf(
        VoiceOption("nova", "Nova", "Female", "Natural warm female voice (Default)", 1.01f, "Aoede"),
        VoiceOption("aria", "Aria", "Female", "Expressive & conversational female", 1.04f, "Zephyr"),
        VoiceOption("clara", "Clara", "Female", "Clear, composed & articulate female", 0.99f, "Kore"),
        VoiceOption("orion", "Orion", "Male", "Calm & friendly male voice", 0.95f, "Puck"),
        VoiceOption("atlas", "Atlas", "Male", "Deep & steady male voice", 0.88f, "Charon")
    )

    fun findById(id: String): VoiceOption =
        allVoices.firstOrNull { it.id == id } ?: allVoices.first()
}

data class LanguageOption(
    val code: String,
    val label: String,
    val bcp47: String
)

object VollerLanguages {
    val allLanguages: List<LanguageOption> = listOf(
        LanguageOption("auto", "Auto-detect", "en-US"),
        LanguageOption("en", "English", "en-US"),
        LanguageOption("hi", "Hindi (हिन्दी)", "hi-IN"),
        LanguageOption("gu", "Gujarati (ગુજરાતી)", "gu-IN"),
        LanguageOption("es", "Spanish (Español)", "es-ES"),
        LanguageOption("fr", "French (Français)", "fr-FR")
    )

    fun findByCode(code: String): LanguageOption =
        allLanguages.firstOrNull { it.code == code } ?: allLanguages.first()
}

data class PendingAttachment(
    val localId: String,
    val fileName: String,
    val mimeType: String,
    val category: String, // "document" | "image" | "video"
    val sizeBytes: Long,
    val previewBitmap: Bitmap? = null,
    val extractedText: String? = null,
    val inlineBytes: ByteArray? = null,
    val videoFrames: List<Bitmap> = emptyList(),
    val localVaultKey: String? = null,
    val libraryItemId: String? = null,
    val summary: String = ""
)

enum class AppDestination {
    CHAT,
    LIBRARY,
    PROJECTS,
    IMAGES,
    SCHEDULED,
    SETTINGS,
    LIVE_VOICE
}
