package com.openclaw.assistant.speech

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

object TTSEngineUtils {

    data class EngineInfo(
        val name: String,
        val label: String,
        val icon: Int? = null // Optional icon resource
    )

    data class VoiceInfo(
        val name: String,
        val label: String,
        val localeTag: String,
        val requiresNetwork: Boolean
    )

    fun getAvailableEngines(context: Context): List<EngineInfo> {
        val pm = context.packageManager
        val intent = android.content.Intent("android.intent.action.TTS_SERVICE")
        val services = pm.queryIntentServices(intent, 0)

        return services.map { resolveInfo ->
            val serviceInfo = resolveInfo.serviceInfo
            val applicationInfo = serviceInfo.applicationInfo
            val label = applicationInfo.loadLabel(pm).toString()
            val packageName = serviceInfo.packageName

            val displayLabel = if (label == "Text-to-speech engine" || label == "TTS") {
                "$label ($packageName)"
            } else {
                label
            }

            EngineInfo(
                name = packageName,
                label = displayLabel
            )
        }.distinctBy { it.name }
    }

    /**
     * Enumerate voices exposed by the selected Android TTS engine for the
     * requested language. The temporary TTS instance is always shut down.
     */
    suspend fun getAvailableVoices(
        context: Context,
        engineName: String,
        languageTag: String
    ): List<VoiceInfo> = suspendCancellableCoroutine { continuation ->
        var engine: TextToSpeech? = null
        val appContext = context.applicationContext
        val requestedLocale = if (languageTag.isNotBlank()) {
            Locale.forLanguageTag(languageTag)
        } else {
            Locale.getDefault()
        }

        val onInit = TextToSpeech.OnInitListener { status ->
            val voices = if (status == TextToSpeech.SUCCESS) {
                runCatching {
                    engine?.voices.orEmpty()
                        .filter { it.locale.language.equals(requestedLocale.language, ignoreCase = true) }
                        .sortedWith(compareBy<Voice>({ it.isNetworkConnectionRequired }, { it.name }))
                        .map { voice ->
                            val mode = if (voice.isNetworkConnectionRequired) "online" else "offline"
                            VoiceInfo(
                                name = voice.name,
                                label = "${voice.name} · ${voice.locale.getDisplayName(voice.locale)} · $mode",
                                localeTag = voice.locale.toLanguageTag(),
                                requiresNetwork = voice.isNetworkConnectionRequired
                            )
                        }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            if (continuation.isActive) continuation.resume(voices)
            engine?.shutdown()
            engine = null
        }

        engine = if (engineName.isBlank()) {
            TextToSpeech(appContext, onInit)
        } else {
            TextToSpeech(appContext, onInit, engineName)
        }

        continuation.invokeOnCancellation {
            engine?.shutdown()
            engine = null
        }
    }

    fun getDefaultEngine(context: Context): String? {
        return try {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                "tts_default_synth"
            )
        } catch (e: Exception) {
            null
        }
    }
}
