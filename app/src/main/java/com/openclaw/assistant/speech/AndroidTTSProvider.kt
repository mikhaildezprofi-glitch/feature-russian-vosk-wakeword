package com.openclaw.assistant.speech

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.openclaw.assistant.R
import com.openclaw.assistant.data.SettingsRepository
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.callbackFlow
import java.util.Locale
import java.util.UUID

private const val TAG = "AndroidTTSProvider"

private val SENTENCE_ENDERS = listOf("。", "．", ". ", "! ", "? ", "！", "？")
private val COMMA_ENDERS = listOf("。", "，", ", ")

/**
 * Android native TTS provider (wrapper around TextToSpeech)
 */
class AndroidTTSProvider(private val context: Context) : TTSProvider {
    
    private var tts: TextToSpeech? = null
    @Volatile private var isInitialized = false
    @Volatile private var isShutdown = false
    @Volatile private var activeUtteranceId: String? = null
    private var activeUtteranceCancel: (() -> Unit)? = null
    private val utteranceLock = Any()
    private val settings = SettingsRepository.getInstance(context)
    
    init {
        initialize()
    }
    
    private fun initialize() {
        val preferredEngine = settings.ttsEngine
        
        if (preferredEngine.isNotEmpty()) {
            Log.d(TAG, "Initializing with preferred engine: $preferredEngine")
            tts = TextToSpeech(context.applicationContext, { status ->
                if (status == TextToSpeech.SUCCESS) {
                    Log.d(TAG, "Initialized with preferred engine")
                    onInitSuccess()
                } else if (!isShutdown) {
                    Log.w(TAG, "Preferred engine failed, falling back to default")
                    tryDefaultEngine()
                }
            }, preferredEngine)
        } else {
            tryDefaultEngine()
        }
    }
    
    private fun tryDefaultEngine() {
        if (isShutdown) return
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                Log.d(TAG, "Initialized with default engine")
                onInitSuccess()
            } else if (!isShutdown) {
                Log.e(TAG, "Failed to initialize TTS")
            }
        }
    }

    private fun onInitSuccess() {
        synchronized(utteranceLock) {
            if (isShutdown) {
                tts?.shutdown()
                tts = null
                return
            }
            isInitialized = true
            setupVoice()
        }
    }
    
    private fun setupVoice() {
        val tts = this.tts ?: return

        // Route assistant speech with assistant/speech attributes instead of
        // relying on the TTS engine's generic media defaults.
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val audioAttributesResult = tts.setAudioAttributes(audioAttributes)
        if (audioAttributesResult != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS engine did not accept assistant audio attributes (result=$audioAttributesResult)")
        }

        val languageTag = settings.speechLanguage
        val locale = if (languageTag.isNotEmpty()) {
            Locale.forLanguageTag(languageTag)
        } else {
            Locale.getDefault()
        }
        
        val result = tts.setLanguage(locale)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.setLanguage(Locale.US)
        }
        
        // Set speed
        tts.setSpeechRate(settings.ttsSpeed)
        tts.setPitch(1.0f)
        
        // Prefer the user's explicitly selected voice when it is still
        // available for the active language; otherwise retain automatic selection.
        try {
            val targetLang = tts.language?.language
            val voices = tts.voices
            val selectedVoice = voices?.firstOrNull {
                it.name == settings.ttsVoiceName && it.locale.language == targetLang
            }
            val bestVoice = selectedVoice
                ?: voices?.filter { it.locale.language == targetLang }
                    ?.firstOrNull { !it.isNetworkConnectionRequired }
                ?: voices?.firstOrNull { it.locale.language == targetLang }

            bestVoice?.let { tts.voice = it }
        } catch (e: Exception) {
            Log.w(TAG, "Error selecting voice: ${e.message}")
        }
    }
    
    override suspend fun speak(text: String): Boolean {
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength()
        } catch (e: Exception) {
            3900
        }

        val chunks = splitText(text, maxLen * 9 / 10)
        if (chunks.isEmpty()) return false

        for (chunk in chunks) {
            var completed = false
            var failed = false
            speakWithProgress(chunk).collect { state ->
                when (state) {
                    is TTSState.Done -> completed = true
                    is TTSState.Error -> failed = true
                    else -> Unit
                }
            }
            if (!completed || failed) return false
        }
        return true
    }

    override fun stop() {
        synchronized(utteranceLock) {
            activeUtteranceId = null
            activeUtteranceCancel?.invoke()
            activeUtteranceCancel = null
            tts?.stop()
        }
    }
    
    override fun shutdown() {
        synchronized(utteranceLock) {
            isShutdown = true
            activeUtteranceId = null
            activeUtteranceCancel?.invoke()
            activeUtteranceCancel = null
            tts?.stop()
            tts?.shutdown()
            tts = null
            isInitialized = false
        }
    }
    
    override fun isAvailable(): Boolean = isInitialized
    
    override fun getType(): String = TTSProviderType.LOCAL
    
    override fun getDisplayName(): String = context.getString(R.string.tts_provider_local_name)
    
    override fun isConfigured(): Boolean = true // Local TTS is always configured
    
    override fun getConfigurationError(): String? = null
    
    override fun speakWithProgress(text: String): Flow<TTSState> = callbackFlow {
        val utteranceId = UUID.randomUUID().toString()

        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId == this@AndroidTTSProvider.activeUtteranceId) {
                    trySend(TTSState.Speaking)
                }
            }
            override fun onDone(utteranceId: String?) {
                if (finishUtteranceIfCurrent(utteranceId)) {
                    trySend(TTSState.Done)
                    close()
                }
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (finishUtteranceIfCurrent(utteranceId)) {
                    trySend(TTSState.Error(context.getString(R.string.tts_error_stopped)))
                    close()
                }
            }
            override fun onError(utteranceId: String?) {
                if (finishUtteranceIfCurrent(utteranceId)) {
                    trySend(TTSState.Error(context.getString(R.string.tts_error_generic)))
                    close()
                }
            }
        }

        if (!isInitialized || tts == null) {
            trySend(TTSState.Error(context.getString(R.string.tts_error_not_initialized)))
            close()
            return@callbackFlow
        }

        setupVoice()
        trySend(TTSState.Preparing)
        synchronized(utteranceLock) {
            // Only one platform TTS listener exists. Complete the previous flow
            // before replacing it so an interrupted utterance cannot hang forever.
            if (activeUtteranceId != null) {
                activeUtteranceId = null
                activeUtteranceCancel?.invoke()
                activeUtteranceCancel = null
            }
            activeUtteranceId = utteranceId
            activeUtteranceCancel = {
                trySend(TTSState.Error(context.getString(R.string.tts_error_stopped)))
                close()
            }
            tts?.setOnUtteranceProgressListener(listener)
            val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                if (activeUtteranceId == utteranceId) {
                    activeUtteranceId = null
                    activeUtteranceCancel = null
                }
                trySend(TTSState.Error(context.getString(R.string.tts_error_generic)))
                close()
            }
        }

        awaitClose {
            stopUtteranceIfCurrent(utteranceId)
        }
    }

    private fun finishUtteranceIfCurrent(callbackUtteranceId: String?): Boolean {
        if (callbackUtteranceId == null) return false
        return synchronized(utteranceLock) {
            if (activeUtteranceId != callbackUtteranceId) {
                false
            } else {
                activeUtteranceId = null
                activeUtteranceCancel = null
                true
            }
        }
    }

    private fun stopUtteranceIfCurrent(utteranceId: String) {
        synchronized(utteranceLock) {
            if (activeUtteranceId == utteranceId) {
                activeUtteranceId = null
                activeUtteranceCancel = null
                tts?.stop()
            }
        }
    }

    private fun splitText(text: String, maxLength: Int): List<String> {
        if (text.length <= maxLength) return listOf(text)
        
        val chunks = mutableListOf<String>()
        var remaining = text
        
        while (remaining.isNotEmpty()) {
            if (remaining.length <= maxLength) {
                chunks.add(remaining)
                break
            }
            
            val searchRange = remaining.substring(0, maxLength)
            val splitIndex = findBestSplitPoint(searchRange)
            
            if (splitIndex > 0) {
                chunks.add(remaining.substring(0, splitIndex).trim())
                remaining = remaining.substring(splitIndex).trim()
            } else {
                chunks.add(remaining.substring(0, maxLength).trim())
                remaining = remaining.substring(maxLength).trim()
            }
        }
        
        return chunks.filter { it.isNotBlank() }
    }
    
    private fun findBestSplitPoint(text: String): Int {
        val paragraphBreak = text.lastIndexOf("\n\n")
        if (paragraphBreak > text.length / 2) return paragraphBreak + 2
        
        var bestPos = -1
        for (ender in SENTENCE_ENDERS) {
            val pos = text.lastIndexOf(ender)
            if (pos > bestPos) bestPos = pos + ender.length
        }
        if (bestPos > text.length / 3) return bestPos
        
        val lineBreak = text.lastIndexOf("\n")
        if (lineBreak > text.length / 3) return lineBreak + 1
        
        for (ender in COMMA_ENDERS) {
            val pos = text.lastIndexOf(ender)
            if (pos > bestPos) bestPos = pos + ender.length
        }
        if (bestPos > text.length / 3) return bestPos
        
        val space = text.lastIndexOf(" ")
        if (space > text.length / 3) return space + 1
        
        return -1
    }
}
