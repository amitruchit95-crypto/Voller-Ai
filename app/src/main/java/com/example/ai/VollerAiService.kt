package com.example.ai

import android.util.Log
import com.example.data.model.ChatMessage
import com.example.data.model.PendingAttachment
import com.example.data.model.VollerLanguages
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

private const val TAG = "VollerAiService"
private const val FAST_MODEL = "gemini-3.5-flash-lite"
private const val DEEP_MODEL = "gemini-4-hydrogen"
private const val PRIMARY_TIMEOUT_MS = 18_000L
private const val FALLBACK_TIMEOUT_MS = 30_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

private data class ModelCacheKey(
    val modelName: String,
    val thinkingLevel: ThinkingLevel,
    val languageCode: String,
    val projectInstructions: String?,
    val voiceMode: Boolean
)

class VollerAiService {

    private val modelCache = java.util.concurrent.ConcurrentHashMap<ModelCacheKey, GenerativeModel>()

    private val titlePrimaryModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FAST_MODEL,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
                maxOutputTokens = 48
            }
        )
    }

    private fun buildSystemInstruction(
        languageCode: String,
        projectInstructions: String?,
        voiceMode: Boolean
    ): Content {
        val langName = VollerLanguages.findByCode(languageCode).label
        val langDirective = if (languageCode == "auto") {
            "Automatically match the user's exact language and style (English, Hindi, Hinglish, Gujarati, etc.)."
        } else {
            "Respond naturally in $langName unless the user asks for another language."
        }
        val projectBlock = if (!projectInstructions.isNullOrBlank()) {
            "\n\nPROJECT INSTRUCTIONS:\n$projectInstructions"
        } else {
            ""
        }

        if (voiceMode) {
            val voiceLanguageRule = when (languageCode) {
                "hi" -> "Speak in warm, everyday spoken Hindi (Devanagari script) like a real Indian friend talking face-to-face—not formal textbook Shuddh Hindi."
                "gu" -> "Speak in warm, everyday spoken Gujarati like a real friend talking naturally."
                "en" -> "Speak in warm, relaxed, everyday spoken English with natural contractions (I'm, don't, that's)."
                "es" -> "Speak in warm, everyday spoken Spanish."
                "fr" -> "Speak in warm, everyday spoken French."
                else -> "Match the user's spoken language naturally: if they speak Hindi or Hinglish, reply in warm everyday conversational Hindi/Hinglish (prefer Devanagari for Hindi phrases so voice pronunciation sounds 100% natural); if English, reply in warm everyday English with contractions; if Gujarati, natural spoken Gujarati."
            }
            return content {
                text(
                    """
                    You are VOLLER+, talking live out loud with the user like a warm, caring, intelligent human friend.
                    - $voiceLanguageRule
                    - Sound genuinely human, natural, empathetic, and relaxed—never robotic, stiff, or scripted.
                    - Never say "As an AI", "Certainly!", "Sure, here is...", or read out symbols.
                    - Keep replies crisp and spoken-friendly: usually 1 to 3 natural sentences with smooth rhythm (use commas and periods for natural breathing pauses). Expand only if the user asks for a story or detailed explanation.
                    - Never use bullet points, numbered lists, markdown formatting, asterisks, code blocks, emojis, or URLs—write only words meant to be spoken aloud.
                    - Respond directly to what the user just said and keep the conversation flowing naturally.$projectBlock
                    """.trimIndent()
                )
            }
        }

        return content {
            text(
                """
                You are VOLLER+ AI, a fast, sharp, and helpful personal AI assistant.
                - Be direct, clear, and concise by default—skip unnecessary filler so answers arrive fast. Expand with step-by-step details when solving math, code, or when asked for depth.
                - $langDirective
                - Format code in fenced Markdown blocks, structured data in Markdown tables, and math clearly.
                - Analyze uploaded PDFs, DOCX/TXT documents, images, handwritten notes, diagrams, and short videos/reels accurately.
                - Use conversation context for follow-ups. If uncertain or unreadable, state that honestly instead of guessing.$projectBlock
                """.trimIndent()
            )
        }
    }

    private fun getOrCreateModel(
        modelName: String,
        level: ThinkingLevel,
        languageCode: String,
        projectInstructions: String?,
        voiceMode: Boolean
    ): GenerativeModel {
        val key = ModelCacheKey(modelName, level, languageCode, projectInstructions, voiceMode)
        return modelCache.getOrPut(key) {
            Firebase.ai.generativeModel(
                modelName = modelName,
                systemInstruction = buildSystemInstruction(languageCode, projectInstructions, voiceMode),
                generationConfig = generationConfig {
                    thinkingConfig = thinkingConfig {
                        thinkingLevel = level
                    }
                    if (voiceMode) {
                        maxOutputTokens = 280
                    }
                }
            )
        }
    }

    private fun createPrimaryModel(
        reasoningMode: String,
        languageCode: String,
        projectInstructions: String?,
        voiceMode: Boolean
    ): GenerativeModel {
        return if (reasoningMode == "deep" && !voiceMode) {
            getOrCreateModel(DEEP_MODEL, ThinkingLevel.LOW, languageCode, projectInstructions, false)
        } else {
            getOrCreateModel(FAST_MODEL, ThinkingLevel.MINIMAL, languageCode, projectInstructions, voiceMode)
        }
    }

    private fun createFallbackModel(
        reasoningMode: String,
        languageCode: String,
        projectInstructions: String?,
        voiceMode: Boolean
    ): GenerativeModel {
        return if (reasoningMode == "deep" && !voiceMode) {
            getOrCreateModel(FAST_MODEL, ThinkingLevel.MINIMAL, languageCode, projectInstructions, false)
        } else {
            getOrCreateModel(DEEP_MODEL, ThinkingLevel.LOW, languageCode, projectInstructions, voiceMode)
        }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        onBeforeFallback: () -> Unit = {},
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        onBeforeFallback()
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    private fun buildUserTurnContent(
        promptText: String,
        attachments: List<PendingAttachment>
    ): Content = content("user") {
        for (att in attachments) {
            when (att.category) {
                "image" -> {
                    att.previewBitmap?.let { bmp ->
                        image(bmp)
                    }
                    text("[Attached Image: ${att.fileName}]")
                }
                "document" -> {
                    val bytes = att.inlineBytes
                    if (att.mimeType == "application/pdf" && bytes != null && bytes.size <= MAX_INLINE_BYTES) {
                        inlineData(bytes, "application/pdf")
                        text("[Attached PDF Document: ${att.fileName}]")
                    } else if (!att.extractedText.isNullOrBlank()) {
                        text(
                            "[Attached Document: ${att.fileName}]\n--- Document Content ---\n${att.extractedText.take(28_000)}\n--- End Document ---"
                        )
                    } else {
                        text("[Attached Document: ${att.fileName} (${att.mimeType})]")
                    }
                }
                "video" -> {
                    val bytes = att.inlineBytes
                    if (bytes != null && bytes.size <= MAX_INLINE_BYTES) {
                        inlineData(bytes, att.mimeType)
                        text("[Attached Reel / Short Video: ${att.fileName}. Analyze scenes, actions, and any spoken audio/transcript.]")
                    } else if (att.videoFrames.isNotEmpty()) {
                        att.videoFrames.forEachIndexed { idx, frame ->
                            image(frame)
                            text("Keyframe ${idx + 1} of ${att.videoFrames.size} from reel ${att.fileName}")
                        }
                        text("[Attached Reel Keyframes: ${att.fileName}. Summarize scenes, actions, and visual details.]")
                    } else {
                        text("[Attached Reel: ${att.fileName}]")
                    }
                }
            }
        }
        val effectivePrompt = promptText.ifBlank {
            when (attachments.firstOrNull()?.category) {
                "document" -> "Please read and analyze the attached document thoroughly. Summarize key sections and solve any questions step by step."
                "image" -> "Please analyze the attached image in detail, including any text, diagrams, charts, or objects."
                "video" -> "Please analyze the attached reel/video, describe the scenes and actions, summarize what happens, and extract any spoken transcript if audible."
                else -> "Hello"
            }
        }
        text(effectivePrompt)
    }

    /**
     * Streams a multi-turn response live with sanitized role alternation and split-timeout failover.
     */
    suspend fun streamReply(
        historyMessages: List<ChatMessage>,
        userPrompt: String,
        attachments: List<PendingAttachment>,
        reasoningMode: String,
        languageCode: String,
        projectInstructions: String?,
        voiceMode: Boolean = false,
        onChunk: (accumulatedText: String) -> Unit
    ): String {
        val primary = createPrimaryModel(reasoningMode, languageCode, projectInstructions, voiceMode)
        val fallback = createFallbackModel(reasoningMode, languageCode, projectInstructions, voiceMode)

        val historyLimit = if (voiceMode) 8 else 12
        val maxTurnChars = if (voiceMode) 600 else 1_600
        val sanitizedTurns = sanitizeHistoryTurns(historyMessages, historyLimit, maxTurnChars)
        val historyContent = sanitizedTurns.map { (role, textBody) ->
            content(role) { text(textBody) }
        }
        val userTurn = buildUserTurnContent(userPrompt, attachments)

        return runWithFallback(
            primary = primary,
            fallback = fallback,
            onBeforeFallback = { onChunk("") }
        ) { model ->
            val chat = model.startChat(history = historyContent)
            val buffer = StringBuilder()
            chat.sendMessageStream(userTurn).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onChunk(buffer.toString())
                }
            }
            val finalReply = buffer.toString().trim()
            if (finalReply.isEmpty()) {
                throw IllegalStateException("AI returned an empty response. Please tap Retry.")
            }
            finalReply
        }
    }

    /**
     * Executes a single scheduled task prompt cleanly with failover.
     */
    suspend fun runScheduledPrompt(
        prompt: String,
        languageCode: String
    ): String {
        val primary = createPrimaryModel("balanced", languageCode, null, voiceMode = false)
        val fallback = createFallbackModel("balanced", languageCode, null, voiceMode = false)
        return runWithFallback(primary, fallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }
    }

    /**
     * Generates a crisp 2-5 word conversation title from the user's opening prompt.
     */
    suspend fun generateConversationTitle(firstPrompt: String): String {
        val trimmed = firstPrompt.trim()
        if (trimmed.isBlank()) return "New Chat"
        return try {
            withTimeout(8_000L) {
                val response = titlePrimaryModel.generateContent(
                    "Generate a very concise 3 to 5 word title (no quotes, no punctuation at the end) summarizing this chat topic: ${trimmed.take(200)}"
                )
                response.text?.trim()?.removeSurrounding("\"")?.take(60)?.ifBlank { trimmed.take(42) }
                    ?: trimmed.take(42)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            trimmed.lines().firstOrNull()?.take(42)?.ifBlank { "New Chat" } ?: "New Chat"
        }
    }

    companion object {
        private const val MAX_INLINE_BYTES = 18 * 1024 * 1024 // 18MB safely under 20MB limit

        /**
         * Sanitizes multi-turn chat history for Gemini API strictness:
         * 1. Drops empty messages.
         * 2. Merges consecutive messages with the same role.
         * 3. Ensures history starts with "user" (never "model").
         * 4. Ensures history ends with "model" (so the upcoming user turn always alternates cleanly).
         */
        fun sanitizeHistoryTurns(
            historyMessages: List<ChatMessage>,
            limit: Int = 12,
            maxTurnChars: Int = 1_600
        ): List<Pair<String, String>> {
            val merged = mutableListOf<Pair<String, String>>()
            for (msg in historyMessages.takeLast(limit)) {
                val raw = msg.content.trim()
                if (raw.isEmpty()) continue
                val text = if (raw.length > maxTurnChars) raw.take(maxTurnChars) else raw
                val role = if (msg.role == "model") "model" else "user"
                if (merged.isEmpty()) {
                    if (role == "user") {
                        merged.add(role to text)
                    }
                    // Skip leading orphan "model" turns
                } else if (merged.last().first == role) {
                    val prev = merged.removeAt(merged.lastIndex)
                    merged.add(role to "${prev.second}\n\n$text")
                } else {
                    merged.add(role to text)
                }
            }
            // Drop a trailing "user" turn so sendMessageStream("user") never sends two consecutive user turns
            while (merged.isNotEmpty() && merged.last().first == "user") {
                merged.removeAt(merged.lastIndex)
            }
            return merged
        }

        private fun extractDiagnosticDetail(e: Throwable): String {
            val parts = mutableListOf<String>()
            var cur: Throwable? = e
            var depth = 0
            while (cur != null && depth < 3) {
                val msg = cur.message?.trim().orEmpty()
                if (msg.isNotEmpty() && parts.none { it.contains(msg, ignoreCase = true) }) {
                    parts.add(msg)
                }
                cur = cur.cause
                depth++
            }
            return parts.joinToString(" | ").take(240)
        }

        fun mapFriendlyAiError(e: Exception): String {
            val raw = extractDiagnosticDetail(e)
            val lower = raw.lowercase()
            return when {
                e is TimeoutCancellationException || "timed out" in lower || "timeout" in lower ->
                    "AI request timed out. Please check your connection and tap Retry."
                "app check" in lower || "attestation" in lower || "recaptcha" in lower -> {
                    val debugToken = com.example.firebase.localDebugAppCheckToken
                    if (com.example.BuildConfig.DEBUG && !debugToken.isNullOrBlank()) {
                        "Firebase App Check blocked this debug APK ($raw). Copy the debug token below and add it in Firebase Console → App Check → Apps → VOLLER+ AI → Manage debug tokens, then tap Retry."
                    } else {
                        "Firebase App Check verification failed (${com.example.firebase.activeAppCheckProvider}): $raw"
                    }
                }
                "quota" in lower || "429" in lower || "resource_exhausted" in lower ->
                    "AI service is temporarily busy (rate limit). Please wait a moment and tap Retry."
                "network" in lower || "unable to resolve host" in lower || "failed to connect" in lower ->
                    "No internet connection. Please reconnect and try again."
                raw.isNotBlank() -> raw
                else -> "AI response failed. Please tap Retry."
            }
        }
    }
}
