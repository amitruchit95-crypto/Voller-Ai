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
private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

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

class VollerAiService {

    private val titlePrimaryModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
                maxOutputTokens = 64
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
            "Respond fluently in the same language the user writes or speaks in (including English, Hindi, Gujarati, or any other language)."
        } else {
            "Prefer responding in $langName unless the user explicitly asks for another language."
        }
        val projectBlock = if (!projectInstructions.isNullOrBlank()) {
            "\n\nACTIVE PROJECT INSTRUCTIONS:\n$projectInstructions"
        } else {
            ""
        }
        val voiceBlock = if (voiceMode) {
            "\n\nVOICE CONVERSATION MODE: The user is speaking with you live. Keep your response clear, warm, natural, conversational, and concise enough to listen to comfortably without markdown symbols or raw code fences unless essential."
        } else {
            ""
        }
        return content {
            text(
                """
                You are VOLLER+ AI, an exceptionally intelligent, thoughtful, and accurate personal AI companion.

                CORE CAPABILITIES:
                - Solve simple to advanced mathematics, science, coding, logic, and multi-step reasoning problems with clear step-by-step explanations.
                - Understand and respond fluently in Hindi, English, Gujarati, and other world languages. $langDirective
                - Write high-craft stories, scripts, emails, prompts, technical specifications, and professional documents.
                - Generate, explain, optimize, and debug production code using clean Markdown fenced code blocks with language tags.
                - Format structured comparisons using clean Markdown tables and write mathematical expressions clearly.
                - Analyze uploaded PDFs, question papers, worksheets, DOCX/TXT documents, screenshots, handwritten notes, diagrams, charts, photos, and short videos/reels thoroughly and solve questions step by step.
                - Remember full conversation context and accurately handle follow-up questions.
                - Be strictly honest: if something is uncertain, unreadable, or outside your verified capabilities, admit uncertainty clearly instead of fabricating information.

                STRICT RESTRICTION:
                - You MUST NOT generate, draw, or create AI images. If a user asks you to generate or create an image, politely explain that VOLLER+ AI does not generate images, though they can share any image via the + attachment menu for deep visual analysis.$projectBlock$voiceBlock
                """.trimIndent()
            )
        }
    }

    private fun createPrimaryModel(
        reasoningMode: String,
        languageCode: String,
        projectInstructions: String?,
        voiceMode: Boolean
    ): GenerativeModel {
        val level = if (reasoningMode == "deep" && !voiceMode) ThinkingLevel.MEDIUM else ThinkingLevel.LOW
        return Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            systemInstruction = buildSystemInstruction(languageCode, projectInstructions, voiceMode),
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )
    }

    private fun createFallbackModel(
        languageCode: String,
        projectInstructions: String?,
        voiceMode: Boolean
    ): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            systemInstruction = buildSystemInstruction(languageCode, projectInstructions, voiceMode),
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            }
        )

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
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back to $FALLBACK_MODEL", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back to $FALLBACK_MODEL", e)
        }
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
     * Streams a multi-turn response live with split-timeout automatic failover.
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
        val fallback = createFallbackModel(languageCode, projectInstructions, voiceMode)

        // Cap context window to recent 30 messages for ultra-low latency while preserving full thread
        val historyContent = historyMessages.takeLast(30).mapNotNull { msg ->
            if (msg.content.isBlank()) null
            else content(if (msg.role == "model") "model" else "user") {
                text(msg.content)
            }
        }
        val userTurn = buildUserTurnContent(userPrompt, attachments)

        return runWithFallback(primary, fallback) { model ->
            val chat = model.startChat(history = historyContent)
            val buffer = StringBuilder()
            chat.sendMessageStream(userTurn).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onChunk(buffer.toString())
                }
            }
            buffer.toString()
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
        val fallback = createFallbackModel(languageCode, null, voiceMode = false)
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

    private companion object {
        const val MAX_INLINE_BYTES = 18 * 1024 * 1024 // 18MB safely under 20MB limit
    }
}
