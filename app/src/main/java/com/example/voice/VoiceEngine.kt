package com.example.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.example.data.model.VollerLanguages
import com.example.data.model.VollerVoiceCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

enum class LiveVoicePhase {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING
}

class VoiceEngine(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null

    private var currentVoiceId: String = "nova"
    private var currentSpeechRate: Float = 1.0f
    private var currentLanguageCode: String = "auto"

    private val _phase = MutableStateFlow(LiveVoicePhase.IDLE)
    val phase: StateFlow<LiveVoicePhase> = _phase.asStateFlow()

    private val _soundLevel = MutableStateFlow(0f)
    val soundLevel: StateFlow<Float> = _soundLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _isSpeakingMessageId = MutableStateFlow<String?>(null)
    val isSpeakingMessageId: StateFlow<String?> = _isSpeakingMessageId.asStateFlow()

    private var onSpeechFinalized: ((String) -> Unit)? = null
    private var onSpeechError: ((String) -> Unit)? = null
    private var onSpeakCompleted: (() -> Unit)? = null

    init {
        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                applyVoicePreferences(currentVoiceId, currentSpeechRate, currentLanguageCode)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        _phase.value = LiveVoicePhase.SPEAKING
                    }

                    override fun onDone(utteranceId: String?) {
                        _isSpeakingMessageId.value = null
                        _soundLevel.value = 0f
                        if (_phase.value == LiveVoicePhase.SPEAKING) {
                            _phase.value = LiveVoicePhase.IDLE
                        }
                        mainHandler.post { onSpeakCompleted?.invoke() }
                    }

                    @Deprecated("Deprecated in Android API")
                    override fun onError(utteranceId: String?) {
                        _isSpeakingMessageId.value = null
                        _soundLevel.value = 0f
                        if (_phase.value == LiveVoicePhase.SPEAKING) {
                            _phase.value = LiveVoicePhase.IDLE
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        _isSpeakingMessageId.value = null
                        _soundLevel.value = 0f
                        if (_phase.value == LiveVoicePhase.SPEAKING) {
                            _phase.value = LiveVoicePhase.IDLE
                        }
                    }
                })
            } else {
                Log.w(TAG, "TextToSpeech initialization returned status=$status")
            }
        }
    }

    fun applyVoicePreferences(voiceId: String, speechRate: Float, languageCode: String) {
        currentVoiceId = voiceId
        currentSpeechRate = speechRate.coerceIn(0.6f, 1.8f)
        currentLanguageCode = languageCode

        val engine = tts ?: return
        if (!ttsReady) return

        val voiceOption = VollerVoiceCatalog.findById(voiceId)
        val langOption = VollerLanguages.findByCode(languageCode)
        val targetLocale = Locale.forLanguageTag(langOption.bcp47)
        engine.language = targetLocale
        engine.setSpeechRate(currentSpeechRate)
        engine.setPitch(voiceOption.pitch)

        try {
            val installedVoices = engine.voices?.filter { !it.isNetworkConnectionRequired || it.quality >= Voice.QUALITY_NORMAL }.orEmpty()
            val langPrefix = targetLocale.language
            val matchingLang = installedVoices.filter { it.locale?.language == langPrefix }
                .ifEmpty { installedVoices.filter { it.locale?.language == "en" } }
                .ifEmpty { installedVoices }

            val wantFemale = voiceOption.gender.equals("Female", ignoreCase = true)
            val gendered = matchingLang.filter { voice ->
                val name = voice.name.lowercase()
                val features = voice.features?.joinToString(" ")?.lowercase().orEmpty()
                val looksFemale = name.contains("female") || name.contains("sfg") || name.contains("tpf") ||
                    name.contains("iob") || name.contains("iol") || name.contains("x-sfg") ||
                    name.contains("x-tpc") || name.contains("wavenet-f") || name.contains("wavenet-c") ||
                    name.contains("wavenet-e") || features.contains("female")
                val looksMale = name.contains("male") && !name.contains("female") ||
                    name.contains("iom") || name.contains("tpd") || name.contains("x-iol") ||
                    name.contains("wavenet-b") || name.contains("wavenet-d") ||
                    features.contains("male") && !features.contains("female")
                if (wantFemale) looksFemale || !looksMale else looksMale
            }.ifEmpty { matchingLang }

            val sortedByQuality = gendered.sortedByDescending { it.quality }
            val indexOffset = when (voiceId) {
                "aria" -> 1
                "clara" -> 2
                "atlas" -> 1
                else -> 0
            }
            val chosen = sortedByQuality.getOrNull(indexOffset % sortedByQuality.size.coerceAtLeast(1))
                ?: sortedByQuality.firstOrNull()
            if (chosen != null) {
                engine.voice = chosen
            }
        } catch (e: Exception) {
            Log.w(TAG, "Voice selection fallback to default locale voice", e)
        }
    }

    fun speak(
        text: String,
        messageId: String? = null,
        onComplete: (() -> Unit)? = null
    ) {
        val clean = sanitizeForSpeech(text)
        if (clean.isBlank() || !ttsReady) {
            onComplete?.invoke()
            return
        }
        onSpeakCompleted = onComplete
        _isSpeakingMessageId.value = messageId
        _phase.value = LiveVoicePhase.SPEAKING
        applyVoicePreferences(currentVoiceId, currentSpeechRate, currentLanguageCode)
        val utteranceId = UUID.randomUUID().toString()
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    fun previewVoice(voiceId: String, speechRate: Float, languageCode: String) {
        applyVoicePreferences(voiceId, speechRate, languageCode)
        val voiceName = VollerVoiceCatalog.findById(voiceId).name
        speak("Hi, I am $voiceName, your Voller Plus AI voice companion. How can I help you today?")
    }

    fun stopSpeaking() {
        onSpeakCompleted = null
        _isSpeakingMessageId.value = null
        tts?.stop()
        _soundLevel.value = 0f
        if (_phase.value == LiveVoicePhase.SPEAKING) {
            _phase.value = LiveVoicePhase.IDLE
        }
    }

    fun startListening(
        languageCode: String,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainHandler.post {
            stopSpeaking()
            stopListeningInternal()

            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                _phase.value = LiveVoicePhase.IDLE
                onError("Speech recognition service is not available on this device.")
                return@post
            }

            onSpeechFinalized = onResult
            onSpeechError = onError
            _partialTranscript.value = ""
            _phase.value = LiveVoicePhase.LISTENING

            val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _phase.value = LiveVoicePhase.LISTENING
                }

                override fun onBeginningOfSpeech() {}

                override fun onRmsChanged(rmsdB: Float) {
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.05f, 1f)
                    _soundLevel.value = normalized
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    _soundLevel.value = 0f
                }

                override fun onError(error: Int) {
                    _soundLevel.value = 0f
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "I didn't catch that. Tap the mic to speak again."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected. Tap to speak."
                        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Network issue during voice recognition."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
                        else -> "Voice recognition paused. Tap to speak."
                    }
                    _phase.value = LiveVoicePhase.IDLE
                    onSpeechError?.invoke(msg)
                }

                override fun onResults(results: Bundle?) {
                    _soundLevel.value = 0f
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val best = matches?.firstOrNull()?.trim().orEmpty()
                    if (best.isNotEmpty()) {
                        _partialTranscript.value = best
                        _phase.value = LiveVoicePhase.THINKING
                        onSpeechFinalized?.invoke(best)
                    } else {
                        _phase.value = LiveVoicePhase.IDLE
                        onSpeechError?.invoke("Didn't hear anything. Tap to try again.")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val partial = matches?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotEmpty()) {
                        _partialTranscript.value = partial
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val bcp47 = VollerLanguages.findByCode(languageCode).bcp47
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, bcp47)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            try {
                recognizer.startListening(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start SpeechRecognizer", e)
                _phase.value = LiveVoicePhase.IDLE
                onError("Unable to start microphone listener.")
            }
        }
    }

    fun setThinkingPhase() {
        _phase.value = LiveVoicePhase.THINKING
        _soundLevel.value = 0f
    }

    fun stopAll() {
        mainHandler.post {
            stopSpeaking()
            stopListeningInternal()
            _phase.value = LiveVoicePhase.IDLE
            _partialTranscript.value = ""
        }
    }

    private fun stopListeningInternal() {
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            speechRecognizer = null
        }
    }

    fun release() {
        stopAll()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }

    private fun sanitizeForSpeech(markdown: String): String {
        return markdown
            .replace(Regex("```[\\s\\S]*?```"), " Here is the code snippet shown on screen. ")
            .replace(Regex("`([^`]+)`"), "$1")
            .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
            .replace(Regex("\\*([^*]+)\\*"), "$1")
            .replace(Regex("#{1,6}\\s*"), "")
            .replace(Regex("\\$\\$([^$]+)\\$\\$"), "$1")
            .replace(Regex("\\$([^$]+)\\$"), "$1")
            .replace(Regex("\\|[-: ]+\\|"), "")
            .replace("|", ", ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(3600)
    }

    private companion object {
        const val TAG = "VoiceEngine"
    }
}
