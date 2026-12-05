package com.example.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice as AndroidTtsVoice
import android.util.Log
import com.example.data.model.VollerLanguages
import com.example.data.model.VollerVoiceCatalog
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.Voice as GeminiVoice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

enum class LiveVoicePhase {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING
}

class VoiceEngine(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null

    private var currentVoiceId: String = "nova"
    private var currentSpeechRate: Float = 1.0f
    private var currentLanguageCode: String = "auto"

    private val ttsModelCache = ConcurrentHashMap<String, GenerativeModel>()
    @Volatile
    private var activeSpeakJob: Job? = null
    @Volatile
    private var activeAudioTrack: AudioTrack? = null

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
        initLocalTts()
    }

    private fun initLocalTts() {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                applyLocalVoicePreferences(currentVoiceId, currentSpeechRate, currentLanguageCode, null)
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
                Log.w(TAG, "Local TextToSpeech initialization returned status=$status")
            }
        }
    }

    fun applyVoicePreferences(voiceId: String, speechRate: Float, languageCode: String) {
        currentVoiceId = voiceId
        currentSpeechRate = speechRate.coerceIn(0.7f, 1.6f)
        currentLanguageCode = languageCode
        applyLocalVoicePreferences(voiceId, currentSpeechRate, languageCode, null)
    }

    @OptIn(PublicPreviewAPI::class)
    private fun getOrCreateGeminiTtsModel(geminiVoiceName: String): GenerativeModel {
        return ttsModelCache.getOrPut(geminiVoiceName) {
            Firebase.ai.generativeModel(
                modelName = GEMINI_TTS_MODEL,
                generationConfig = generationConfig {
                    responseModalities = listOf(ResponseModality.AUDIO)
                    speechConfig = SpeechConfig(
                        voice = GeminiVoice(geminiVoiceName)
                    )
                }
            )
        }
    }

    /**
     * Speaks text using Gemini 3.8 Flash-Lite Neural TTS (streaming raw 24kHz PCM to AudioTrack)
     * for genuinely natural human pronunciation across English, Hindi, Hinglish, Gujarati, and 100+ languages.
     * Falls back seamlessly to high-quality local Android neural TTS if cloud TTS is unavailable.
     */
    fun speak(
        text: String,
        messageId: String? = null,
        onComplete: (() -> Unit)? = null
    ) {
        val clean = sanitizeForSpeech(text)
        if (clean.isBlank()) {
            onComplete?.invoke()
            return
        }

        stopSpeakingInternal()
        onSpeakCompleted = onComplete
        _isSpeakingMessageId.value = messageId
        _phase.value = LiveVoicePhase.SPEAKING

        val voiceOption = VollerVoiceCatalog.findById(currentVoiceId)
        val rateSnapshot = currentSpeechRate
        val langSnapshot = currentLanguageCode

        activeSpeakJob = voiceScope.launch {
            val streamedOk = try {
                streamGeminiHumanVoice(
                    text = clean,
                    geminiVoiceName = voiceOption.geminiVoiceName,
                    speechRate = rateSnapshot
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Gemini neural TTS unavailable, switching to local neural TTS: ${e.message}")
                false
            }

            if (!isActive) return@launch

            if (streamedOk) {
                _isSpeakingMessageId.value = null
                _soundLevel.value = 0f
                if (_phase.value == LiveVoicePhase.SPEAKING) {
                    _phase.value = LiveVoicePhase.IDLE
                }
                val callback = onSpeakCompleted
                onSpeakCompleted = null
                mainHandler.post { callback?.invoke() }
            } else {
                withContext(Dispatchers.Main) {
                    speakWithLocalTtsFallback(clean, voiceOption.id, rateSnapshot, langSnapshot)
                }
            }
        }
    }

    private suspend fun streamGeminiHumanVoice(
        text: String,
        geminiVoiceName: String,
        speechRate: Float
    ): Boolean {
        val model = getOrCreateGeminiTtsModel(geminiVoiceName)
        val prompt = content { text(text) }

        val minBuf = AudioTrack.getMinBufferSize(
            GEMINI_TTS_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(GEMINI_TTS_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 3)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeAudioTrack = audioTrack
        var receivedAnyAudio = false
        var startedPlayback = false

        try {
            if (speechRate != 1.0f) {
                runCatching {
                    audioTrack.playbackParams = PlaybackParams().setSpeed(speechRate.coerceIn(0.75f, 1.5f))
                }
            }

            withTimeout(GEMINI_TTS_TIMEOUT_MS) {
                model.generateContentStream(prompt).collect { chunk ->
                    currentCoroutineContextCheck()
                    val parts = chunk.candidates.firstOrNull()?.content?.parts.orEmpty()
                    for (part in parts) {
                        if (part is InlineDataPart) {
                            val rawBytes = part.inlineData
                            if (rawBytes.isEmpty()) continue
                            val pcm = stripWavHeaderIfPresent(rawBytes)
                            if (pcm.isEmpty()) continue

                            if (!startedPlayback) {
                                audioTrack.play()
                                startedPlayback = true
                                _phase.value = LiveVoicePhase.SPEAKING
                            }
                            receivedAnyAudio = true
                            _soundLevel.value = computePcmSoundLevel(pcm)
                            writePcmFully(audioTrack, pcm)
                        }
                    }
                }
            }

            if (startedPlayback && receivedAnyAudio) {
                // Allow the final buffered tail to play out naturally before stopping
                runCatching { audioTrack.stop() }
                _soundLevel.value = 0f
            }
            return receivedAnyAudio
        } finally {
            releaseAudioTrack(audioTrack)
            if (activeAudioTrack === audioTrack) {
                activeAudioTrack = null
            }
        }
    }

    private fun currentCoroutineContextCheck() {
        if (activeSpeakJob?.isActive == false) {
            throw CancellationException("Speech cancelled")
        }
    }

    private fun stripWavHeaderIfPresent(bytes: ByteArray): ByteArray {
        if (bytes.size > 44 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        ) {
            return bytes.copyOfRange(44, bytes.size)
        }
        return bytes
    }

    private fun writePcmFully(track: AudioTrack, pcm: ByteArray) {
        var offset = 0
        while (offset < pcm.size && activeSpeakJob?.isActive == true) {
            val chunkLen = (pcm.size - offset).coerceAtMost(4096)
            val written = track.write(pcm, offset, chunkLen, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
    }

    private fun computePcmSoundLevel(pcm: ByteArray): Float {
        if (pcm.size < 2) return 0.15f
        var sumSq = 0.0
        var samples = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val normalized = sample / 32768.0
            sumSq += normalized * normalized
            samples++
            i += 4 // sample every 2nd frame for ultra-fast RMS
        }
        if (samples == 0) return 0.15f
        val rms = sqrt(sumSq / samples).toFloat()
        return (rms * 4.2f).coerceIn(0.12f, 1.0f)
    }

    private fun releaseAudioTrack(track: AudioTrack?) {
        if (track == null) return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
            }
        }
        runCatching { track.release() }
    }

    private fun speakWithLocalTtsFallback(
        cleanText: String,
        voiceId: String,
        speechRate: Float,
        languageCode: String
    ) {
        if (!ttsReady || tts == null) {
            _isSpeakingMessageId.value = null
            _soundLevel.value = 0f
            _phase.value = LiveVoicePhase.IDLE
            val cb = onSpeakCompleted
            onSpeakCompleted = null
            cb?.invoke()
            return
        }
        applyLocalVoicePreferences(voiceId, speechRate, languageCode, cleanText)
        val utteranceId = UUID.randomUUID().toString()
        tts?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun applyLocalVoicePreferences(
        voiceId: String,
        speechRate: Float,
        languageCode: String,
        utteranceText: String?
    ) {
        val engine = tts ?: return
        if (!ttsReady) return

        val voiceOption = VollerVoiceCatalog.findById(voiceId)
        val targetLocale = resolveSpokenLocale(languageCode, utteranceText)
        engine.language = targetLocale
        engine.setSpeechRate(speechRate.coerceIn(0.75f, 1.5f))
        engine.setPitch(voiceOption.pitch)

        try {
            val installedVoices = engine.voices.orEmpty()
            val langPrefix = targetLocale.language
            val region = targetLocale.country
            val exactRegion = installedVoices.filter {
                it.locale?.language == langPrefix && (region.isBlank() || it.locale?.country.equals(region, ignoreCase = true))
            }
            val matchingLang = exactRegion.ifEmpty {
                installedVoices.filter { it.locale?.language == langPrefix }
            }.ifEmpty {
                installedVoices.filter { it.locale?.language == "en" }
            }.ifEmpty { installedVoices }

            val wantFemale = voiceOption.gender.equals("Female", ignoreCase = true)
            val gendered = matchingLang.filter { voice ->
                val name = voice.name.lowercase()
                val features = voice.features?.joinToString(" ")?.lowercase().orEmpty()
                val looksFemale = name.contains("female") || name.contains("sfg") || name.contains("tpf") ||
                    name.contains("iob") || name.contains("iol") || name.contains("x-sfg") ||
                    name.contains("x-tpc") || name.contains("wavenet-f") || name.contains("wavenet-c") ||
                    name.contains("wavenet-e") || name.contains("hid") || features.contains("female")
                val looksMale = (name.contains("male") && !name.contains("female")) ||
                    name.contains("iom") || name.contains("tpd") || name.contains("x-iol") ||
                    name.contains("wavenet-b") || name.contains("wavenet-d") ||
                    (features.contains("male") && !features.contains("female"))
                if (wantFemale) looksFemale || !looksMale else looksMale
            }.ifEmpty { matchingLang }

            // Prefer neural / network / high-quality voices for the most natural local speech
            val ranked = gendered.sortedWith(
                compareByDescending<AndroidTtsVoice> {
                    val n = it.name.lowercase()
                    when {
                        n.contains("wavenet") || n.contains("neural") || n.contains("journey") -> 3
                        n.contains("network") -> 2
                        else -> 1
                    }
                }.thenByDescending { it.quality }
            )
            val indexOffset = when (voiceId) {
                "aria" -> 1
                "clara" -> 2
                "atlas" -> 1
                else -> 0
            }
            val chosen = ranked.getOrNull(indexOffset % ranked.size.coerceAtLeast(1)) ?: ranked.firstOrNull()
            if (chosen != null) {
                engine.voice = chosen
            }
        } catch (e: Exception) {
            Log.w(TAG, "Local voice selection fallback", e)
        }
    }

    private fun resolveSpokenLocale(languageCode: String, text: String?): Locale {
        if (languageCode != "auto") {
            return Locale.forLanguageTag(VollerLanguages.findByCode(languageCode).bcp47)
        }
        val sample = text.orEmpty()
        if (sample.any { it in '\u0900'..'\u097F' }) {
            return Locale.forLanguageTag("hi-IN")
        }
        if (sample.any { it in '\u0A80'..'\u0AFF' }) {
            return Locale.forLanguageTag("gu-IN")
        }
        val lowerWords = sample.lowercase().split(Regex("[^a-z]+")).toSet()
        if (HINGLISH_MARKERS.count { it in lowerWords } >= 2) {
            return Locale.forLanguageTag("hi-IN")
        }
        return Locale.getDefault().takeIf { it.language.isNotBlank() } ?: Locale.forLanguageTag("en-IN")
    }

    fun previewVoice(voiceId: String, speechRate: Float, languageCode: String) {
        applyVoicePreferences(voiceId, speechRate, languageCode)
        val voiceName = VollerVoiceCatalog.findById(voiceId).name
        val greeting = when (languageCode) {
            "hi" -> "नमस्ते! मैं $voiceName हूँ, आपका Voller Plus दोस्त। बताइए, आज क्या बात करनी है?"
            "gu" -> "નમસ્તે! હું $voiceName છું, તમારો Voller Plus સાથી. બોલો, આજે શું મદદ કરું?"
            else -> "Hey! I'm $voiceName, your Voller Plus companion. What's on your mind today?"
        }
        speak(greeting)
    }

    fun stopSpeaking() {
        stopSpeakingInternal()
        if (_phase.value == LiveVoicePhase.SPEAKING) {
            _phase.value = LiveVoicePhase.IDLE
        }
    }

    private fun stopSpeakingInternal() {
        onSpeakCompleted = null
        activeSpeakJob?.cancel()
        activeSpeakJob = null
        releaseAudioTrack(activeAudioTrack)
        activeAudioTrack = null
        _isSpeakingMessageId.value = null
        runCatching { tts?.stop() }
        _soundLevel.value = 0f
    }

    fun startListening(
        languageCode: String,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainHandler.post {
            stopSpeakingInternal()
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
                        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't quite catch that. Tap the orb to speak again."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected. Tap the orb when ready."
                        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Network issue during voice recognition."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
                        else -> "Voice paused. Tap to speak."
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

            val recognitionLocale = if (languageCode == "auto") {
                Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
            } else {
                VollerLanguages.findByCode(languageCode).bcp47
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, recognitionLocale)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, recognitionLocale)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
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
            stopSpeakingInternal()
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
        voiceScope.cancel()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }

    private fun sanitizeForSpeech(markdown: String): String {
        return markdown
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("`([^`]+)`"), "$1")
            .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
            .replace(Regex("\\*([^*]+)\\*"), "$1")
            .replace(Regex("#{1,6}\\s*"), "")
            .replace(Regex("\\$\\$([^$]+)\\$\\$"), "$1")
            .replace(Regex("\\$([^$]+)\\$"), "$1")
            .replace(Regex("\\|[-: ]+\\|"), "")
            .replace("|", ", ")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(2200)
    }

    private companion object {
        const val TAG = "VoiceEngine"
        const val GEMINI_TTS_MODEL = "gemini-3.8-flash-lite-tts"
        const val GEMINI_TTS_SAMPLE_RATE = 24_000
        const val GEMINI_TTS_TIMEOUT_MS = 22_000L

        val HINGLISH_MARKERS = setOf(
            "haan", "nahi", "kya", "kaise", "bhai", "yaar", "aap", "main", "tum",
            "theek", "accha", "acha", "bilkul", "zaroor", "samajh", "chalo", "baat",
            "karo", "karna", "hai", "hain", "mera", "meri", "tera", "bolo", "batao"
        )
    }
}
