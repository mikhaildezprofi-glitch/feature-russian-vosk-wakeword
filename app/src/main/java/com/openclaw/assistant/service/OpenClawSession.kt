package com.openclaw.assistant.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.service.voice.VoiceInteractionSession
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.LayoutInflater
import com.openclaw.assistant.BuildConfig
import com.google.firebase.crashlytics.FirebaseCrashlytics
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.os.Build
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.openclaw.assistant.R
import com.openclaw.assistant.OpenClawApplication
import com.openclaw.assistant.backend.VoiceBackendSelector
import com.openclaw.assistant.data.SettingsRepository
import com.openclaw.assistant.api.OpenClawClient
import com.openclaw.assistant.speech.SpeechRecognizerRecoveryPolicy
import com.openclaw.assistant.speech.SpeechRecognizerManager
import com.openclaw.assistant.speech.TTSManager
import com.openclaw.assistant.speech.TTSState
import com.openclaw.assistant.speech.SpeechResult
import com.openclaw.assistant.speech.TTSUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import com.openclaw.assistant.ui.theme.OpenClawAssistantTheme

/**
 * Voice Interaction Session
 * Handles actual voice interaction
 */
class OpenClawSession(
    context: Context,
    initialSessionArgs: Bundle? = null
) : VoiceInteractionSession(context),
    androidx.lifecycle.LifecycleOwner,
    androidx.savedstate.SavedStateRegistryOwner,
    androidx.lifecycle.ViewModelStoreOwner {

    companion object {
        private const val TAG = "OpenClawSession"
        private const val INITIAL_FILLER_DELAY_MS = 750L
        private const val INTERRUPT_LISTEN_DELAY_MS = 350L
    }

    private val settings = SettingsRepository.getInstance(context)
    private var sessionArgs: Bundle? = initialSessionArgs
    private val apiClient = OpenClawClient()
    private lateinit var speechManager: SpeechRecognizerManager
    private lateinit var ttsManager: TTSManager
    
    // Repository
    private val chatRepository = com.openclaw.assistant.data.repository.ChatRepository.getInstance(context)
    private var currentSessionId: String? = null
    // Invalidates delayed UI callbacks from older recognition attempts.
    private var listeningAttemptId = 0L
    
    private var scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var initialFillerPhraseJob: Job? = null
    private var auxiliarySpeechJob: Job? = null
    @Volatile private var ignoreNextTtsStop = false
    private val interruptReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != "com.openclaw.assistant.ACTION_INTERRUPT_TTS") return
            if (currentState.value != AssistantState.SPEAKING &&
                currentState.value != AssistantState.PREPARING_SPEECH) return
            Log.d(TAG, "Barge-in interrupt received in OpenClawSession")
            interruptAndListen()
        }
    }

    // UI State
    private var currentState = mutableStateOf(AssistantState.IDLE)
    private var displayText = mutableStateOf("")
    private var userQuery = mutableStateOf("") // User's spoken text
    private var partialText = mutableStateOf("")
    private var errorMessage = mutableStateOf<String?>(null)
    private var audioLevel = mutableStateOf(0f) // Audio level for visualization

    private fun effectiveVoiceTarget(): String {
        return sessionArgs?.getString(OpenClawAssistantService.EXTRA_VOICE_TARGET)
            ?.takeIf { it == SettingsRepository.VOICE_TARGET_OPENCLAW || it == SettingsRepository.VOICE_TARGET_HERMES }
            ?: if (settings.wakewordConnectionType == SettingsRepository.CONNECTION_TYPE_GATEWAY) {
                SettingsRepository.VOICE_TARGET_OPENCLAW
            } else {
                SettingsRepository.VOICE_TARGET_HERMES
            }
    }

    private fun isOpenClawVoiceTarget(): Boolean {
        return effectiveVoiceTarget() == SettingsRepository.VOICE_TARGET_OPENCLAW
    }

    // WakeLock to keep CPU alive during voice conversation when screen is off
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRenewalJob: Job? = null

    override fun onCreate() {
        Log.e(TAG, "Session onCreate start")
        super.onCreate()
        
        // Initialize lifecycle and saved state here (once per session lifetime)
        try {
            savedStateRegistryController.performAttach()
        } catch (e: Exception) {
            Log.w(TAG, "SavedStateRegistry already attached?", e)
        }
        
        try {
            savedStateRegistryController.performRestore(null)
        } catch (e: Exception) {
            Log.w(TAG, "SavedStateRegistry already restored?", e)
        }

        try {
            lifecycleRegistry.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_CREATE)
        } catch (e: Exception) {
             Log.w(TAG, "Lifecycle ON_CREATE failed", e)
        }

        speechManager = SpeechRecognizerManager(context)
        ttsManager = TTSManager(context)
        val initialized = ttsManager.initializeCurrentProvider()
        Log.e(TAG, "Session TTS: initialized=$initialized ready=${ttsManager.isReady()} error=${ttsManager.getErrorMessage()}")
        androidx.core.content.ContextCompat.registerReceiver(
            context,
            interruptReceiver,
            android.content.IntentFilter("com.openclaw.assistant.ACTION_INTERRUPT_TTS"),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private val lifecycleRegistry = androidx.lifecycle.LifecycleRegistry(this)
    private val savedStateRegistryController = androidx.savedstate.SavedStateRegistryController.create(this)
    
    // Audio Cue
    private val toneGenerator = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 100)
    private val toneGeneratorReleased = AtomicBoolean(false)

    private fun playTone(tone: Int, durationMs: Int = -1) {
        if (toneGeneratorReleased.get()) return
        try {
            if (durationMs == -1) toneGenerator.startTone(tone)
            else toneGenerator.startTone(tone, durationMs)
        } catch (e: RuntimeException) {
            Log.w(TAG, "ToneGenerator already released", e)
        }
    }

    // AudioFocus management
    private var audioFocusRequest: android.media.AudioFocusRequest? = null
    private var legacyAudioFocusHeld = false

    // Session foreground service keeps process alive during conversation (prevents MIUI/HyperOS freeze)

    override val lifecycle: androidx.lifecycle.Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: androidx.savedstate.SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override fun onCreateContentView(): View {
        Log.e(TAG, "Session onCreateContentView")
        val composeView = ComposeView(context).apply {
            Log.e(TAG, "Initializing ComposeView with owners")
            // Set ViewTree owners using extensions
            try {
                setViewTreeLifecycleOwner(this@OpenClawSession)
                setViewTreeViewModelStoreOwner(this@OpenClawSession)
                setViewTreeSavedStateRegistryOwner(this@OpenClawSession)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set ViewTree owners", e)
            }
            
            setContent {
                AssistantUI(
                    state = currentState.value,
                    displayText = displayText.value,
                    userQuery = userQuery.value,
                    partialText = partialText.value,
                    errorMessage = errorMessage.value,
                    audioLevel = audioLevel.value,
                    onClose = {
                        isUserDismissed = true
                        finish()
                    },
                    onRetry = { retrySession() },
                    onInterrupt = { interruptAndListen() }
                )
            }
        }
        return composeView
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val resumeExistingVoiceSession = currentState.value == AssistantState.LISTENING ||
                currentState.value == AssistantState.THINKING ||
                currentState.value == AssistantState.SPEAKING ||
                currentState.value == AssistantState.PREPARING_SPEECH ||
                currentState.value == AssistantState.PROCESSING

        if (!resumeExistingVoiceSession) {
            sessionArgs = args
            ownerVoiceDiagnosticJob?.cancel()
            ownerVoiceDiagnosticPending = true
        }

        // Recreate scope if it was cancelled by a previous onHide()
        if (!scope.isActive) {
            scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        }

        // An active hidden session still owns its recognizer. Replacing it here
        // would detach the running listening flow from its manager.
        if (!resumeExistingVoiceSession) {
            if (this::speechManager.isInitialized) {
                try {
                    speechManager.destroy()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to destroy existing SpeechRecognizerManager before recreation", e)
                }
            }
            speechManager = SpeechRecognizerManager(context)
        }

        lifecycleRegistry.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_RESUME)

        // VoiceInteractionSession can be re-entered after the user revokes microphone
        // access in system settings. Do not start a microphone foreground service
        // or a recognizer when RECORD_AUDIO is no longer granted.
        if (!hasRecordAudioPermission()) {
            currentState.value = AssistantState.ERROR
            errorMessage.value = context.getString(R.string.error_speech_permissions)
            displayText.value = context.getString(R.string.error_speech_permissions)
            releaseSessionForegroundForError()
            return
        }

        // Start foreground service to keep process alive during conversation (screen off)
        SessionForegroundService.start(context)

        Log.d(TAG, "Session shown with flags: $showFlags")

        // PAUSE Hotword Service to prevent microphone conflict
        sendPauseBroadcast()

        // onHide() deliberately keeps active voice sessions alive. A repeated
        // onShow() must restore the UI without replacing the recognizer, creating
        // another chat session, or starting a duplicate recognition flow.
        if (resumeExistingVoiceSession) {
            Log.d(TAG, "Re-showing existing voice session; preserving active audio flow")
            return
        }

        // SESSION MANAGEMENT
        if (isOpenClawVoiceTarget()) {
            // Gateway mode: manage session on the gateway side, not in local DB
            val nodeRuntime = (context.applicationContext as OpenClawApplication).nodeRuntime
            if (!settings.resumeLatestSession) {
                // Start a fresh gateway session with a human-readable label
                val newKey = java.util.UUID.randomUUID().toString()
                val timeStr = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
                val label = String.format(context.getString(R.string.default_session_title_format), timeStr)
                nodeRuntime.switchChatSession(newKey)
                scope.launch { nodeRuntime.patchChatSession(newKey, label) }
            }
            // resumeLatestSession ON → keep the current active gateway session as-is
        } else {
            scope.launch {
                try {
                    val latestSession = if (settings.resumeLatestSession) chatRepository.getLatestSession() else null
                    if (latestSession != null) {
                        currentSessionId = latestSession.id
                        Log.d(TAG, "Resuming latest session: $currentSessionId")
                    } else {
                        currentSessionId = chatRepository.createSession(title = String.format(context.getString(R.string.default_session_title_format), java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())))
                        Log.d(TAG, "Created new session: $currentSessionId")
                    }

                    // Store this ID in settings so ChatActivity and API calls use it
                    currentSessionId?.let { settings.sessionId = it }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to handle session", e)
                    if (BuildConfig.FIREBASE_ENABLED) {
                        FirebaseCrashlytics.getInstance().recordException(e)
                    }
                }
            }
        }
        
        // Check settings
        if (!settings.isConfigured()) {
            currentState.value = AssistantState.ERROR
            errorMessage.value = context.getString(R.string.error_config_required)
            displayText.value = context.getString(R.string.config_required)
            releaseSessionForegroundForError()
            return
        }

        // For Gateway mode, fail fast if the gateway is not healthy
        if (isOpenClawVoiceTarget()) {
            val nodeRuntime = (context.applicationContext as OpenClawApplication).nodeRuntime
            if (!nodeRuntime.chatHealthOk.value) {
                currentState.value = AssistantState.ERROR
                errorMessage.value = context.getString(R.string.error_gateway_not_connected)
                displayText.value = context.getString(R.string.config_required)
                releaseSessionForegroundForError()
                return
            }
        }

        // Start speech recognition
        startListening(0L)
    }
    
    /**
     * A failed setup must not leave the foreground notification running or
     * keep Vosk paused while the user is looking at the error/retry screen.
     */
    private fun hasRecordAudioPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun releaseSessionForegroundForError() {
        SessionForegroundService.stop(context)
        releaseWakeLock()
        sendResumeBroadcast()
    }

    private fun retrySession() {
        if (!hasRecordAudioPermission()) {
            currentState.value = AssistantState.ERROR
            errorMessage.value = context.getString(R.string.error_speech_permissions)
            displayText.value = context.getString(R.string.error_speech_permissions)
            releaseSessionForegroundForError()
            return
        }
        if (!settings.isConfigured()) {
            currentState.value = AssistantState.ERROR
            errorMessage.value = context.getString(R.string.error_config_required)
            displayText.value = context.getString(R.string.config_required)
            releaseSessionForegroundForError()
            return
        }
        if (isOpenClawVoiceTarget()) {
            val nodeRuntime = (context.applicationContext as OpenClawApplication).nodeRuntime
            if (!nodeRuntime.chatHealthOk.value) {
                currentState.value = AssistantState.ERROR
                errorMessage.value = context.getString(R.string.error_gateway_not_connected)
                displayText.value = context.getString(R.string.config_required)
                releaseSessionForegroundForError()
                return
            }
        }
        SessionForegroundService.start(context)
        sendPauseBroadcast()
        startListening()
    }

    override fun onHide() {
        super.onHide()

        // ユーザーが明示的に Close ボタンを押した場合は、音声状態に関わらず必ずクリーンアップ
        if (isUserDismissed) {
            isUserDismissed = false
            cleanupSession()
            return
        }

        // If a voice session is active (listening, thinking, or speaking),
        // keep resources alive so conversation continues with screen off.
        val state = currentState.value
        val isVoiceActive = state == AssistantState.LISTENING ||
                state == AssistantState.THINKING ||
                state == AssistantState.SPEAKING ||
                state == AssistantState.PREPARING_SPEECH ||
                state == AssistantState.PROCESSING
        
        if (isVoiceActive) {
            Log.d(TAG, "onHide: voice session active ($state), keeping resources alive")
            // Keep scope, speechManager, ttsManager alive
            // SessionForegroundService is already running
            return
        }

        cleanupSession()
    }

    private fun cleanupSession() {
        // Invalidate queued recognition callbacks before tearing down the flow.
        listeningAttemptId++
        lifecycleRegistry.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_STOP)

        // Clean up audio resources
        cancelInitialFillerPhrase()
        cancelWaitPhraseTimer()
        stopThinkingSound()
        stopAuxiliarySpeech()
        abandonAudioFocus()
        SessionForegroundService.stop(context)
        ownerVoiceDiagnosticJob?.cancel()
        ownerVoiceDiagnosticJob = null
        requestJob?.cancel()
        requestJob = null
        scope.cancel()
        speechManager.destroy()
        ttsManager.stop()
        releaseWakeLock()

        // Resume Hotword
        sendResumeBroadcast()
    }
    
    override fun onDestroy() {
        // Invalidate delayed callbacks before cancelling all session work.
        listeningAttemptId++
        listeningJob?.cancel()
        listeningJob = null
        requestJob?.cancel()
        requestJob = null
        speakingJob?.cancel()
        speakingJob = null
        ownerVoiceDiagnosticJob?.cancel()
        ownerVoiceDiagnosticJob = null
        scope.cancel()

        cancelInitialFillerPhrase()
        cancelWaitPhraseTimer()
        stopThinkingSound()
        stopAuxiliarySpeech()
        abandonAudioFocus()

        if (this::speechManager.isInitialized) {
            try {
                speechManager.destroy()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to destroy SpeechRecognizerManager", e)
            }
        }
        if (this::ttsManager.isInitialized) {
            try {
                ttsManager.shutdown()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to shut down TTSManager", e)
            }
        }

        try {
            context.unregisterReceiver(interruptReceiver)
        } catch (_: Exception) {
        }

        SessionForegroundService.stop(context)
        // Resume Hotword (safety) after all session microphone owners are closed.
        sendResumeBroadcast()
        if (toneGeneratorReleased.compareAndSet(false, true)) {
            toneGenerator.release()
        }
        releaseWakeLock()
        lifecycleRegistry.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    private fun sendPauseBroadcast() {
        val intent = Intent("com.openclaw.assistant.ACTION_PAUSE_HOTWORD")
        intent.setPackage(context.packageName)
        context.sendBroadcast(intent)
    }
    
    private fun sendResumeBroadcast() {
        val intent = Intent("com.openclaw.assistant.ACTION_RESUME_HOTWORD")
        intent.setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    private fun sendBargeInResumeBroadcast() {
        val intent = Intent("com.openclaw.assistant.ACTION_RESUME_HOTWORD_FOR_BARGE_IN")
        intent.setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    // Must implement ViewModelStoreOwner for Compose
    override val viewModelStore: androidx.lifecycle.ViewModelStore = androidx.lifecycle.ViewModelStore()

    private var listeningJob: Job? = null
    private var requestJob: Job? = null
    private var speakingJob: Job? = null
    private var isUserDismissed = false
    private var ownerVoiceDiagnosticPending = true
    private var ownerVoiceDiagnosticJob: Job? = null

    /**
     * Runs one explicit owner-voice sample after wake-word activation.
     * This is diagnostic only: it never blocks a command or grants access.
     */
    private fun startListening(initialDelayMs: Long = 50L) {
        val isWakeWordEntry = ownerVoiceDiagnosticPending
        if (isWakeWordEntry) {
            ownerVoiceDiagnosticPending = false
            // Consume and release the recent Vosk audio even when no profile exists.
            val wakeSamples = OwnerVoiceAudioBuffer.consumePending()
            val encodedProfile = settings.ownerVoiceProfile
            val enrolledProfiles = OwnerVoiceProfileCodec.decodeProfiles(encodedProfile)

            if (enrolledProfiles != null && wakeSamples != null &&
                wakeSamples.size >= OwnerVoiceEmbeddingEngine.MIN_SAMPLES
            ) {
                ownerVoiceDiagnosticJob?.cancel()
                // Start command recognition without waiting for model loading or
                // speaker-embedding inference. The diagnostic is deliberately off
                // the command-recognition critical path.
                startSpeechRecognition(0L, playReadyTone = false)
                ownerVoiceDiagnosticJob = scope.launch {
                    var candidate: FloatArray? = null
                    try {
                        val modelFile = withContext(Dispatchers.IO) {
                            OwnerVoiceModelManager.ensureModel(context.filesDir)
                        }
                        val engine = withContext(Dispatchers.IO) {
                            OwnerVoiceEmbeddingEngine(modelFile)
                        }
                        try {
                            candidate = withContext(Dispatchers.Default) {
                                engine.computeEmbedding(wakeSamples)
                            }
                            when (val decision = OwnerVoiceVerificationPolicy.evaluate(
                                enrolledProfiles,
                                candidate,
                                OwnerVoiceVerificationPolicy.PROVISIONAL_THRESHOLD
                            )) {
                                is OwnerVoiceVerificationPolicy.Decision.Accepted ->
                                    Log.i(TAG, "Provisional owner voice match; similarity=${decision.similarity}")
                                is OwnerVoiceVerificationPolicy.Decision.Rejected ->
                                    Log.i(TAG, "Provisional owner voice non-match; similarity=${decision.similarity}")
                                else ->
                                    Log.w(TAG, "Owner voice diagnostic returned $decision")
                            }
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { engine.close() }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "Silent owner voice diagnostic failed; continuing without access control", error)
                    } finally {
                        // Clear every transient copy after comparison, including failure paths.
                        candidate?.fill(0f)
                        enrolledProfiles.forEach { it.fill(0f) }
                        wakeSamples.fill(0)
                    }
                }
                return
            }

            // These arrays are temporary decoded copies and must be wiped even when
            // there is no usable candidate or the stored profile is malformed.
            wakeSamples?.fill(0)
            enrolledProfiles?.forEach { it.fill(0f) }
            if (encodedProfile.isNotBlank() && enrolledProfiles == null) {
                Log.w(TAG, "Saved owner voice profile is invalid; skipping diagnostic")
            } else if (enrolledProfiles != null) {
                Log.d(TAG, "Insufficient recent Vosk speech for owner diagnostic; skipping without delay")
                startSpeechRecognition(0L, playReadyTone = false)
                return
            }
        }
        // The first command begins immediately after wake-word handoff. Avoid
        // a ready beep here: it can overlap and mask the first spoken syllable.
        startSpeechRecognition(
            if (isWakeWordEntry) 0L else initialDelayMs,
            playReadyTone = !isWakeWordEntry
        )
    }

    private fun startSpeechRecognition(
        initialDelayMs: Long = 50L,
        playReadyTone: Boolean = true
    ) {
        if (!hasRecordAudioPermission()) {
            Log.w(TAG, "Microphone permission was revoked before speech recognition started")
            listeningAttemptId++
            currentState.value = AssistantState.ERROR
            errorMessage.value = context.getString(R.string.error_speech_permissions)
            displayText.value = context.getString(R.string.error_speech_permissions)
            releaseSessionForegroundForError()
            return
        }
        Log.d(TAG, "startListening() called, currentState=${currentState.value}, listeningJob=${listeningJob}, speakingJob=${speakingJob}")
        listeningJob?.cancel()
        acquireWakeLock()
        sendPauseBroadcast()

        currentState.value = AssistantState.PROCESSING
        displayText.value = ""
        userQuery.value = ""
        partialText.value = ""
        errorMessage.value = null
        audioLevel.value = 0f

        // Tie the Ready fallback to this exact recognition attempt. A stale
        // timer must not overwrite the state of a later retry/session.
        val attemptId = ++listeningAttemptId
        scope.launch {
            delay(2000L)
            if (
                listeningAttemptId == attemptId &&
                listeningJob?.isActive == true &&
                currentState.value == AssistantState.PROCESSING
            ) {
                Log.w(TAG, "SpeechResult.Ready timeout — forcing LISTENING state")
                currentState.value = AssistantState.LISTENING
            }
        }

        listeningJob = scope.launch {
            val startTime = System.currentTimeMillis()
            var hasActuallySpoken = false
            var recognizerRecoveryAttempts = 0
            
            // Wait for resources to be released before reopening the mic
            delay(initialDelayMs)

            while (isActive && !hasActuallySpoken) {
                // Request focus for spoken assistant input. Focus controls audio
                // coexistence, not microphone permission, so a denied request is
                // logged but does not silently prevent command recognition.
                requestRecognitionAudioFocus()

                val listenResult = try {
                    withTimeoutOrNull(30_000L) {
                        speechManager.startListening(settings.speechLanguage.ifEmpty { null }, settings.speechSilenceTimeout).collectLatest { result ->
                        // Ignore queued callbacks from a recognizer attempt that has
                        // already been superseded by retry, interruption, or a new session.
                        if (listeningAttemptId != attemptId) return@collectLatest
                        when (result) {
                            is SpeechResult.Ready -> {
                                Log.d(TAG, "SpeechResult.Ready received, transitioning to LISTENING")
                                currentState.value = AssistantState.LISTENING
                                if (playReadyTone) playTone(android.media.ToneGenerator.TONE_PROP_BEEP)
                            }
                            is SpeechResult.Processing -> {
                                // No sound here - thinking ACK sound will play when AI starts processing
                            }
                            is SpeechResult.Listening -> {
                                if (currentState.value != AssistantState.LISTENING) {
                                    currentState.value = AssistantState.LISTENING
                                }
                            }
                            is SpeechResult.RmsChanged -> {
                                audioLevel.value = result.rmsdB
                            }
                            is SpeechResult.PartialResult -> {
                                partialText.value = result.text
                                // Ensure state is listening if we get partial results
                                if (currentState.value != AssistantState.LISTENING) {
                                    currentState.value = AssistantState.LISTENING
                                }
                            }
                            is SpeechResult.Result -> {
                                Log.d(TAG, "SpeechResult.Result received: text='${result.text}'")
                                recognizerRecoveryAttempts = 0
                                hasActuallySpoken = true
                                userQuery.value = result.text
                                sendToOpenClaw(result.text)
                            }
                            is SpeechResult.Error -> {
                                if (result.code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                                    Log.w(TAG, "Android speech recognizer reports missing microphone permission")
                                    currentState.value = AssistantState.ERROR
                                    errorMessage.value = context.getString(R.string.error_speech_permissions)
                                    displayText.value = context.getString(R.string.error_speech_permissions)
                                    hasActuallySpoken = true
                                    releaseSessionForegroundForError()
                                    return@collectLatest
                                }
                                val elapsed = System.currentTimeMillis() - startTime
                                val isTimeout = result.code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                                              result.code == SpeechRecognizer.ERROR_NO_MATCH

                                if (isTimeout && settings.continuousMode && elapsed < 10000) {
                                    Log.d(TAG, "Speech timeout within 10s window ($elapsed ms), retrying...")
                                } else if (
                                    result.code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                                    result.code == SpeechRecognizer.ERROR_CLIENT ||
                                    result.code == SpeechRecognizer.ERROR_AUDIO
                                ) {
                                    recognizerRecoveryAttempts++
                                    if (SpeechRecognizerRecoveryPolicy.shouldRetry(recognizerRecoveryAttempts)) {
                                        Log.w(TAG, "SpeechRecognizer recovery attempt $recognizerRecoveryAttempts after error code ${result.code}")
                                        speechManager.destroy()
                                        delay(500)
                                    } else {
                                        Log.e(TAG, "SpeechRecognizer recovery limit reached")
                                        currentState.value = AssistantState.ERROR
                                        errorMessage.value = result.message
                                        hasActuallySpoken = true
                                        releaseSessionForegroundForError()
                                    }
                                } else if (isTimeout) {
                                    // Timeout - close session without error screen
                                    // But only if AI is not currently thinking or speaking
                                    val state = currentState.value
                                    if (state == AssistantState.THINKING || state == AssistantState.SPEAKING) {
                                        Log.d(TAG, "Speech timeout but AI is $state, not closing session")
                                        hasActuallySpoken = true // break the loop but don't finish
                                    } else {
                                        playTone(android.media.ToneGenerator.TONE_PROP_NACK, 100)
                                        finish() // Close the session
                                    }
                                } else {
                                    playTone(android.media.ToneGenerator.TONE_PROP_NACK, 100)
                                    currentState.value = AssistantState.ERROR
                                    errorMessage.value = result.message
                                    hasActuallySpoken = true
                                    releaseSessionForegroundForError()
                                }
                            }
                            else -> {}
                        }
                    }
                    }
                } finally {
                    // Focus belongs to this recognizer attempt only. Release it
                    // on results, terminal errors, timeouts, and cancellation.
                    abandonAudioFocus()
                }

                if (listenResult == null && !hasActuallySpoken) {
                    Log.w(TAG, "Speech recognition timed out (30s). Device may be locked.")
                    // Manual timeout - only close session if not thinking/speaking
                    val state = currentState.value
                    if (state == AssistantState.THINKING || state == AssistantState.SPEAKING) {
                        Log.d(TAG, "Manual timeout but AI is $state, not closing session")
                        hasActuallySpoken = true // break the loop but don't finish
                    } else {
                        finish() // Close the session
                        hasActuallySpoken = true
                    }
                }
                
                if (!hasActuallySpoken) {
                    delay(300)
                }
            }
        }
    }

    private var thinkingSoundJob: Job? = null

    private fun startThinkingSound() {
        thinkingSoundJob?.cancel()
        if (!settings.thinkingSoundEnabled) return
        thinkingSoundJob = scope.launch {
            delay(2000)
            while (isActive) {
                playTone(android.media.ToneGenerator.TONE_SUP_RINGTONE, 100)
                delay(3000)
            }
        }
    }

    private fun stopThinkingSound() {
        thinkingSoundJob?.cancel()
        thinkingSoundJob = null
    }

    private fun sendToOpenClaw(message: String) {
        Log.d(TAG, "sendToOpenClaw() called, transitioning to THINKING")
        currentState.value = AssistantState.THINKING
        playTone(android.media.ToneGenerator.TONE_PROP_ACK, 150)
        startThinkingSound()
        displayText.value = ""

        // 相槌フレーズの再生（LLMへのリクエストと並行して実行）
        if (settings.fillerPhrasesEnabled) {
            scheduleInitialFillerPhrase()
        }

        requestJob?.cancel()
        requestJob = scope.launch {
            try {
                val agentId = settings.defaultAgentId.takeIf { it.isNotBlank() && it != "main" }
                val voiceBackendId = resolveVoiceSessionBackendId()
                if (!isOpenClawVoiceTarget() && voiceBackendId == null) {
                    cancelInitialFillerPhrase()
                    cancelWaitPhraseTimer()
                    stopThinkingSound()
                    currentState.value = AssistantState.ERROR
                    errorMessage.value = context.getString(R.string.av_settings_no_hermes)
                    stopAuxiliarySpeech()
                    releaseSessionForegroundForError()
                    return@launch
                }
                val primaryReply = try {
                    if (voiceBackendId != null) {
                        com.openclaw.assistant.backend.PrimaryBackendDispatcher.send(
                            context = context,
                            userText = message,
                            backendId = voiceBackendId,
                            sessionId = settings.sessionId,
                            agentId = agentId,
                        )
                    } else {
                        null
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    cancelInitialFillerPhrase()
                    cancelWaitPhraseTimer()
                    stopThinkingSound()
                    currentState.value = AssistantState.ERROR
                    errorMessage.value = e.message ?: context.getString(R.string.error_network)
                    stopAuxiliarySpeech()
                    releaseSessionForegroundForError()
                    return@launch
                }
                if (primaryReply != null) {
                    val text = primaryReply.text
                    if (text.isNotBlank()) {
                        displayText.value = text
                        handleResponseReceived(text)
                    } else {
                        cancelInitialFillerPhrase()
                        stopThinkingSound()
                        currentState.value = AssistantState.ERROR
                        errorMessage.value = context.getString(R.string.error_no_response)
                        stopAuxiliarySpeech()
                        releaseSessionForegroundForError()
                    }
                    return@launch
                }

                if (!isOpenClawVoiceTarget()) {
                    cancelInitialFillerPhrase()
                    cancelWaitPhraseTimer()
                    stopThinkingSound()
                    currentState.value = AssistantState.ERROR
                    errorMessage.value = context.getString(R.string.av_settings_no_hermes)
                    stopAuxiliarySpeech()
                    releaseSessionForegroundForError()
                    return@launch
                }

                // Save user message to local DB only for HTTP mode
                if (!isOpenClawVoiceTarget()) {
                    currentSessionId?.let { sessionId ->
                        chatRepository.addMessage(sessionId, message, isUser = true)
                    }
                }

                if (isOpenClawVoiceTarget()) {
                    sendViaGateway(message)
                } else {
                    sendViaHttp(message)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (requestJob === coroutineContext[Job]) {
                    Log.e(TAG, "Voice backend request failed unexpectedly", error)
                    cancelInitialFillerPhrase()
                    cancelWaitPhraseTimer()
                    stopThinkingSound()
                    currentState.value = AssistantState.ERROR
                    errorMessage.value = error.message ?: context.getString(R.string.error_network)
                    stopAuxiliarySpeech()
                    releaseSessionForegroundForError()
                }
            }
        }
    }

    private suspend fun resolveVoiceSessionBackendId(): String? {
        val backends = com.openclaw.assistant.backend.BackendRepository.getInstance(context).backends.first()
        return VoiceBackendSelector.selectBackendId(
            voiceTarget = effectiveVoiceTarget(),
            backends = backends,
            gatewayHealthy = (context.applicationContext as OpenClawApplication).nodeRuntime.chatHealthOk.value,
        )
    }

    private suspend fun resolveOpenClawGatewayModel(): String? {
        val backends = com.openclaw.assistant.backend.BackendRepository.getInstance(context).backends.first()
            .filter { it.enabled }
        return backends.firstOrNull {
            it.isPrimary && it.type == com.openclaw.assistant.backend.BackendType.OPENCLAW_GATEWAY
        }?.modelName?.takeIf { it.isNotBlank() }
            ?: backends.firstOrNull {
                it.type == com.openclaw.assistant.backend.BackendType.OPENCLAW_GATEWAY
            }?.modelName?.takeIf { it.isNotBlank() }
    }

    private suspend fun resolveLegacyOpenClawModel(): String? {
        val backends = com.openclaw.assistant.backend.BackendRepository.getInstance(context).backends.first()
            .filter { it.enabled }
        return backends.firstOrNull {
            it.isPrimary && it.type == com.openclaw.assistant.backend.BackendType.OPENCLAW_HTTP
        }?.modelName?.takeIf { it.isNotBlank() }
            ?: backends.firstOrNull {
                it.type == com.openclaw.assistant.backend.BackendType.OPENCLAW_HTTP
            }?.modelName?.takeIf { it.isNotBlank() }
    }

    private var waitPhraseJob: Job? = null

    private fun scheduleInitialFillerPhrase() {
        cancelInitialFillerPhrase()
        if (!settings.fillerPhrasesEnabled || !settings.ttsEnabled) return
        initialFillerPhraseJob = scope.launch {
            delay(INITIAL_FILLER_DELAY_MS)
            if (currentState.value == AssistantState.THINKING && isActive) {
                playFillerPhrase()
            }
        }
    }

    private fun cancelInitialFillerPhrase() {
        initialFillerPhraseJob?.cancel()
        initialFillerPhraseJob = null
    }

    private fun startWaitPhraseTimer() {
        waitPhraseJob?.cancel()
        if (!settings.fillerPhrasesEnabled || !settings.ttsEnabled) return
        waitPhraseJob = scope.launch {
            delay(5000) // 5秒待機
            if (currentState.value == AssistantState.THINKING && isActive) {
                Log.d(TAG, "Wait phrase timer triggered (> 5s). Playing wait phrase.")
                playWaitPhrase()
            }
        }
    }

    private fun cancelWaitPhraseTimer() {
        waitPhraseJob?.cancel()
        waitPhraseJob = null
    }

    private fun playFillerPhrase() {
        val phrase = context.getString(R.string.filler_ok)
        
        stopAuxiliarySpeech()
        var playbackJob: Job? = null
        playbackJob = scope.launch {
            try {
                // 相槌は progress 監視せずに即座に発話だけさせる
                ttsManager.speakWithProgress(phrase).collect {} 
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Log.w(TAG, "Failed to play filler phrase", e)
            } finally {
                if (auxiliarySpeechJob === playbackJob) {
                    auxiliarySpeechJob = null
                }
            }
        }
        auxiliarySpeechJob = playbackJob
    }

    private fun playWaitPhrase() {
        val waitPhrases = listOf(
            context.getString(R.string.wait_phrase_let_me_think),
            context.getString(R.string.wait_phrase_one_moment),
            context.getString(R.string.wait_phrase_checking)
        )
        val phrase = waitPhrases.random()
        
        stopAuxiliarySpeech()
        var playbackJob: Job? = null
        playbackJob = scope.launch {
            try {
                ttsManager.speakWithProgress(phrase).collect {}
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Log.w(TAG, "Failed to play wait phrase", e)
            } finally {
                if (auxiliarySpeechJob === playbackJob) {
                    auxiliarySpeechJob = null
                }
            }
        }
        auxiliarySpeechJob = playbackJob
    }

    private suspend fun sendViaGateway(message: String) {
        val nodeRuntime = (context.applicationContext as OpenClawApplication).nodeRuntime
        if (!nodeRuntime.chatHealthOk.value) {
            cancelInitialFillerPhrase()
            stopThinkingSound()
            currentState.value = AssistantState.ERROR
            errorMessage.value = context.getString(R.string.error_gateway_not_connected)
            stopAuxiliarySpeech()
            releaseSessionForegroundForError()
            return
        }

        try {
            startWaitPhraseTimer() // Start the filler phrase timer.

            val requestId = nodeRuntime.sendChat(
                message = message,
                thinking = "low",
                attachments = emptyList(),
                modelName = resolveOpenClawGatewayModel(),
            ) ?: throw IllegalStateException("Gateway did not accept the voice request")

            // Wait for this exact request, not for a global assistant-message count.
            val completion = withTimeoutOrNull(60_000L) {
                nodeRuntime.chatRunCompletions.first { it.requestId == requestId }
            } ?: throw IllegalStateException("Timed out waiting for Gateway response")

            if (completion.error != null) {
                throw IllegalStateException(completion.error)
            }
            val responseText = completion.responseText
            if (responseText.isNullOrBlank()) {
                throw IllegalStateException("Gateway did not return response text for this voice request")
            }

            cancelWaitPhraseTimer()

            if (responseText != null) {
                displayText.value = responseText
                handleResponseReceived(responseText)
            } else {
                cancelInitialFillerPhrase()
                stopThinkingSound()
                currentState.value = AssistantState.ERROR
                errorMessage.value = context.getString(R.string.error_no_response)
                stopAuxiliarySpeech()
                releaseSessionForegroundForError()
            }
        } catch (cancelled: CancellationException) {
            // chat.send is dispatched by ChatController in its own scope, so
            // cancelling this waiter alone would leave the remote run alive.
            // Abort pending Gateway runs before propagating session cancellation.
            nodeRuntime.abortChat()
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Gateway error", e)
            cancelInitialFillerPhrase()
            cancelWaitPhraseTimer()
            stopThinkingSound()
            currentState.value = AssistantState.ERROR
            errorMessage.value = e.message ?: context.getString(R.string.error_network)
            stopAuxiliarySpeech()
            releaseSessionForegroundForError()
        }
    }

    private suspend fun sendViaHttp(message: String) {
        val agentId = settings.defaultAgentId.takeIf { it.isNotBlank() && it != "main" }

        startWaitPhraseTimer()

        // Route through the configured Primary backend first. Older installs
        // without migrated backend records fall through to the legacy HTTP path.
        val primaryReply = try {
            com.openclaw.assistant.backend.PrimaryBackendDispatcher.sendPrimary(
                context = context,
                userText = message,
                sessionId = settings.sessionId,
                agentId = agentId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            cancelWaitPhraseTimer(); cancelInitialFillerPhrase(); stopThinkingSound()
            currentState.value = AssistantState.ERROR
            errorMessage.value = e.message ?: context.getString(R.string.error_network)
            stopAuxiliarySpeech()
            releaseSessionForegroundForError()
            return
        }
        if (primaryReply != null) {
            cancelWaitPhraseTimer()
            val text = primaryReply.text
            if (text.isNotBlank()) {
                displayText.value = text
                handleResponseReceived(text)
            } else {
                cancelInitialFillerPhrase(); stopThinkingSound()
                currentState.value = AssistantState.ERROR
                errorMessage.value = context.getString(R.string.error_no_response)
                stopAuxiliarySpeech()
                releaseSessionForegroundForError()
            }
            return
        }

        val result = apiClient.sendMessage(
            httpUrl = settings.getChatCompletionsUrl(),
            message = message,
            sessionId = settings.sessionId,
            authToken = settings.authToken.takeIf { it.isNotBlank() },
            agentId = agentId,
            modelName = resolveLegacyOpenClawModel(),
        )

        cancelWaitPhraseTimer()

        result.fold(
            onSuccess = { response ->
                val responseText = response.getResponseText()
                if (responseText != null) {
                    displayText.value = responseText
                    handleResponseReceived(responseText)
                } else if (response.error != null) {
                    cancelInitialFillerPhrase()
                    stopThinkingSound()
                    currentState.value = AssistantState.ERROR
                    errorMessage.value = response.error
                    stopAuxiliarySpeech()
                    releaseSessionForegroundForError()
                } else {
                    cancelInitialFillerPhrase()
                    stopThinkingSound()
                    currentState.value = AssistantState.ERROR
                    errorMessage.value = context.getString(R.string.error_no_response)
                    stopAuxiliarySpeech()
                    releaseSessionForegroundForError()
                }
            },
            onFailure = { error ->
                Log.e(TAG, "API error", error)
                cancelInitialFillerPhrase()
                stopThinkingSound()
                currentState.value = AssistantState.ERROR
                errorMessage.value = error.message ?: context.getString(R.string.error_network)
                stopAuxiliarySpeech()
                releaseSessionForegroundForError()
            }
        )
    }

    private suspend fun handleResponseReceived(responseText: String) {
        cancelInitialFillerPhrase()
        cancelWaitPhraseTimer()
        stopAuxiliarySpeech()

        // Save AI response to local DB only for HTTP mode
        if (!isOpenClawVoiceTarget()) {
            currentSessionId?.let { sessionId ->
                chatRepository.addMessage(sessionId, responseText, isUser = false)
            }
        }

        if (settings.ttsEnabled) {
            // Thinking sound continues until actual audio playback starts
            speakResponse(responseText)
        } else if (settings.continuousMode) {
            stopThinkingSound()
            delay(500)
            startListening()
        } else {
            stopThinkingSound()
            // TTS disabled & continuous conversation OFF: release the session
            // exactly as the normal non-continuous TTS completion path does.
            currentState.value = AssistantState.IDLE
            SessionForegroundService.stop(context)
            releaseWakeLock()
            sendResumeBroadcast()
        }
    }

    private fun interruptAndListen() {
        cancelInitialFillerPhrase()
        cancelWaitPhraseTimer()
        stopThinkingSound()
        stopAuxiliarySpeech()
        listeningJob?.cancel()
        requestJob?.cancel()
        requestJob = null
        sendPauseBroadcast()
        ignoreNextTtsStop = true
        ttsManager.stop()
        speakingJob?.cancel()
        speakingJob = null
        speechManager.destroy()
        abandonAudioFocus()
        currentState.value = AssistantState.PROCESSING
        partialText.value = ""
        errorMessage.value = null
        scope.launch {
            delay(INTERRUPT_LISTEN_DELAY_MS)
            startListening()
        }
    }

    private fun speakResponse(text: String) {
        Log.d(TAG, "speakResponse() called, text length=${text.length}")
        // Thinking sound continues until TTSState.Speaking is received
        currentState.value = AssistantState.PREPARING_SPEECH
        val cleanText = TTSUtils.stripMarkdownForSpeech(text)

        speakingJob = scope.launch {
            ignoreNextTtsStop = false
            try {
                val maxLen = minOf(TTSUtils.getMaxInputLength(null), 1000)
                val chunks = TTSUtils.splitTextForTTS(cleanText, maxLen)
                var success = chunks.isNotEmpty()
                // Keep one continuous Vosk barge-in window across all TTS chunks.
                // Reopening it for every chunk repeatedly stops and restarts AudioRecord.
                var bargeInWindowOpened = false
                for (chunk in chunks) {
                    var chunkSuccess = false
                    ttsManager.speakWithProgress(chunk).collect { state ->
                        when (state) {
                            is TTSState.Preparing -> {
                                Log.d(TAG, "TTS Preparing")
                                // Keep PREPARING_SPEECH state
                            }
                            is TTSState.Speaking -> {
                                Log.d(TAG, "TTS Speaking")
                                stopThinkingSound()
                                currentState.value = AssistantState.SPEAKING
                                // Barge-inが有効な場合、読み上げ開始時にHotwordServiceを再開する
                                if (settings.ttsBargeInEnabled && !bargeInWindowOpened) {
                                    bargeInWindowOpened = true
                                    sendBargeInResumeBroadcast()
                                }
                            }
                            is TTSState.Done -> {
                                Log.d(TAG, "TTS Done")
                                chunkSuccess = true
                            }
                            is TTSState.Error -> {
                                if (ignoreNextTtsStop) {
                                    Log.d(TAG, "Ignoring TTS stop during controlled interruption")
                                    return@collect
                                }
                                Log.e(TAG, "TTS Error: ${state.message}")
                                chunkSuccess = false
                            }
                        }
                    }
                    if (!chunkSuccess) {
                        success = false
                        break
                    }
                }

                // abandonAudioFocus() : 連続対話やBarge-in対応のため、ここでは即座にfocusを捨てない運用にするか、
                // 次のアクション(マイクの起動等)まで保持しておく選択もある。
                // 既存の挙動を尊重し一旦残す
                abandonAudioFocus()

                // 読み上げ終了時にBarge-inのために再開していたHotwordServiceを再度一時停止させる
                // (この後すぐにlisteningに入る場合はそちらでpauseされるが念のため)
                if (settings.ttsBargeInEnabled && !settings.continuousMode) {
                    sendPauseBroadcast()
                }

                if (ignoreNextTtsStop) {
                    return@launch
                }

                if (success) {
                    // After speech completion, if continuous conversation mode is enabled, start listening again
                    if (settings.continuousMode) {
                        Log.d(TAG, "TTS complete, continuous mode ON. Starting 2nd rally startListening() in 500ms")
                        delay(500)
                        startListening()
                    } else {
                        // If continuous conversation is OFF, end the session
                        currentState.value = AssistantState.IDLE
                        releaseWakeLock()
                        SessionForegroundService.stop(context)
                        // The session no longer owns the microphone. Resume wake-word
                        // capture now instead of waiting for the five-minute watchdog.
                        // The TTS progress flow has completed and run its awaitClose cleanup.
                        sendResumeBroadcast()
                    }
                } else {
                    currentState.value = AssistantState.ERROR
                    errorMessage.value = context.getString(R.string.error_speech_general)
                    // TTS failed and the session will not continue listening.
                    // Release its foreground lifetime and let hotword recovery resume.
                    releaseSessionForegroundForError()
                }
            } catch (e: CancellationException) {
                if (!ignoreNextTtsStop) {
                    throw e
                }
            } catch (e: Exception) {
                if (ignoreNextTtsStop) {
                    return@launch
                }
                Log.e(TAG, "TTS speak error", e)
                abandonAudioFocus()
                currentState.value = AssistantState.ERROR
                errorMessage.value = context.getString(R.string.error_speech_general)
                // Match the explicit TTS error path: do not leave hotword paused
                // until the five-minute watchdog notices the missing session service.
                releaseSessionForegroundForError()
            }
        }
    }

    private fun stopAuxiliarySpeech() {
        val hadActiveAuxSpeech = auxiliarySpeechJob?.isActive == true
        auxiliarySpeechJob?.cancel()
        auxiliarySpeechJob = null
        if (hadActiveAuxSpeech) {
            ttsManager.stop()
        }
    }



    private fun requestRecognitionAudioFocus() {
        // A retry can reach this point after a previous attempt ended without
        // completing its normal focus cleanup.
        abandonAudioFocus()
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attributes = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val request = android.media.AudioFocusRequest.Builder(
                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            )
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(false)
                .build()
            val requestResult = audioManager.requestAudioFocus(request)
            if (requestResult == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                audioFocusRequest = request
            }
            requestResult
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null,
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            ).also {
                legacyAudioFocusHeld = it == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }

        if (result != android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "Audio focus was not granted (result=$result); continuing microphone recognition")
        } else {
            Log.d(TAG, "Transient exclusive audio focus acquired for speech recognition")
        }
    }

    private fun abandonAudioFocus() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else if (legacyAudioFocusHeld) {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
            legacyAudioFocusHeld = false
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "OpenClawAssistant::SessionWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(10 * 60 * 1000L) // Timed safety limit; renewed while the session is active.
            }
            Log.d(TAG, "WakeLock acquired")
        }
        if (wakeLockRenewalJob?.isActive != true) {
            wakeLockRenewalJob = scope.launch {
                while (isActive) {
                    delay(8 * 60 * 1000L)
                    val lock = wakeLock ?: break
                    try {
                        // Reacquire to reset the timeout; acquire() alone does not extend a held lock.
                        if (lock.isHeld) lock.release()
                        lock.acquire(10 * 60 * 1000L)
                        Log.d(TAG, "Session WakeLock renewed")
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "Session WakeLock renewal failed", e)
                        break
                    }
                }
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = null
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.d(TAG, "WakeLock released")
            }
        }
        wakeLock = null
    }
}

/**
 * Assistant state
 */
enum class AssistantState {
    IDLE,
    LISTENING,
    PROCESSING,
    THINKING,
    PREPARING_SPEECH,
    SPEAKING,
    ERROR
}

/**
 * Assistant UI (Compose)
 */
@Composable
fun AssistantUI(
    state: AssistantState,
    displayText: String,
    userQuery: String,
    partialText: String,
    errorMessage: String?,
    audioLevel: Float,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onInterrupt: () -> Unit = {}
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.7f))
            .padding(16.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Color.White)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Close button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.close),
                        tint = Color.Gray
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Microphone icon
            val infiniteTransition = rememberInfiniteTransition(label = "mic_pulse")
            val baseScale by infiniteTransition.animateFloat(
                initialValue = 1f,
                targetValue = if (state == AssistantState.LISTENING) 1.1f else 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1000, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "base_scale"
            )

            // Audio level animation
            // RMS dB usually ranges from roughly -2 (silence) to 10+ (loud speech).
            // We map this to a scale factor.
            // Shift -2 to 0: (level + 2)
            // Divide by expected max roughly 12: ((level + 2) / 12)
            // Clamp to 0..1 range just in case.
            val normalizedLevel = ((audioLevel + 2f) / 10f).coerceIn(0f, 1f)
            
            // Scale increases up to 1.5x for loud sounds
            val targetLevelScale = 1f + (normalizedLevel * 0.5f) 
            
            val animatedLevelScale by animateFloatAsState(
                targetValue = if (state == AssistantState.LISTENING) targetLevelScale else 1f,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow), // Slightly faster response
                label = "audio_level_scale"
            )

            // Combine breathing (baseScale) with voice reaction. 
            // When speaking loudly, the voice reaction should dominate.
            val finalScale = if (state == AssistantState.LISTENING) maxOf(baseScale, animatedLevelScale) else 1f

            // Morphing sphere — audio-reactive blob that
            // breathes / ripples / pulses by state. The mic icon floats above
            // the sphere so the existing tap-to-interrupt affordance still
            // works while the assistant is speaking.
            Box(
                modifier = Modifier
                    .size(140.dp)
                    .then(
                        if (state == AssistantState.SPEAKING || state == AssistantState.PREPARING_SPEECH) {
                            Modifier.clickable(
                                onClickLabel = stringResource(R.string.interrupt_description),
                                role = Role.Button
                            ) { onInterrupt() }
                        } else Modifier
                    ),
                contentAlignment = Alignment.Center,
            ) {
                com.openclaw.assistant.ui.voice.MorphingSphere(
                    state = state,
                    audioLevel = normalizedLevel,
                )
                Icon(
                    imageVector = if (state == AssistantState.ERROR) Icons.Default.MicOff else Icons.Default.Mic,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(40.dp)
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Status text
            Text(
                text = when (state) {
                    AssistantState.LISTENING -> stringResource(R.string.state_listening)
                    AssistantState.PROCESSING -> stringResource(R.string.state_processing)
                    AssistantState.THINKING -> stringResource(R.string.state_thinking)
                    AssistantState.PREPARING_SPEECH -> stringResource(R.string.preparing_speech)
                    AssistantState.SPEAKING -> stringResource(R.string.state_speaking)
                    AssistantState.ERROR -> stringResource(R.string.state_error)
                    else -> stringResource(R.string.state_ready)
                },
                fontSize = 14.sp,
                color = Color.Gray
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Recognized text (partial results)
            if (partialText.isNotBlank() && state == AssistantState.LISTENING) {
                Text(
                    text = partialText,
                    fontSize = 16.sp,
                    color = Color.Gray,
                    textAlign = TextAlign.Center
                )
            }

            // User Query (Final Result)
            if (userQuery.isNotBlank()) {
                Text(
                    text = "$userQuery",
                    fontSize = 16.sp,
                    color = Color.DarkGray, // Slightly different color
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            // Main text
            if (displayText.isNotBlank() && state != AssistantState.LISTENING) {
                Text(
                    text = displayText,
                    fontSize = 18.sp,
                    color = Color.Black,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }

            // Error message
            if (errorMessage != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = errorMessage,
                    fontSize = 14.sp,
                    color = Color.Red,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(16.dp))
                Button(onClick = onRetry) {
                    Text(stringResource(R.string.action_try_again))
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
