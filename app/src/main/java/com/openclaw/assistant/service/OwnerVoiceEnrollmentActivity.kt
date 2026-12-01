package com.openclaw.assistant.service

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.openclaw.assistant.R
import com.openclaw.assistant.data.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Explicit, foreground-only enrollment flow. The hotword service is stopped
 * while this screen records so there is exactly one microphone owner.
 */
class OwnerVoiceEnrollmentActivity : ComponentActivity() {
    private val embeddings = mutableListOf<FloatArray>()
    private var sampleCount by mutableIntStateOf(0)
    private var busy by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var permissionGranted by mutableStateOf(false)
    private var profileExists by mutableStateOf(false)
    private var engine: OwnerVoiceEmbeddingEngine? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permissionGranted = granted
            status = getString(
                if (granted) R.string.owner_voice_permission_granted
                else R.string.owner_voice_permission_denied
            )
        }

    private val settings by lazy { SettingsRepository.getInstance(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HotwordService.stop(this)
        permissionGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        profileExists = settings.ownerVoiceProfile.isNotBlank()

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.owner_voice_enroll_title),
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Text(
                            text = stringResource(R.string.owner_voice_enroll_desc),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(R.string.owner_voice_sample_progress, sampleCount, REQUIRED_SAMPLES),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.owner_voice_sample_instruction),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(
                            onClick = {
                                if (!permissionGranted) {
                                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    recordNextSample()
                                }
                            },
                            enabled = !busy && sampleCount < REQUIRED_SAMPLES,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                stringResource(
                                    if (busy) R.string.owner_voice_recording
                                    else R.string.owner_voice_record_sample
                                )
                            )
                        }
                        if (sampleCount == REQUIRED_SAMPLES) {
                            Button(
                                onClick = { saveProfile() },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.owner_voice_save_profile))
                            }
                        }
                        if (profileExists) {
                            Button(
                                onClick = { verifySample() },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.owner_voice_test_profile))
                            }
                            OutlinedButton(
                                onClick = { deleteProfile() },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.owner_voice_delete_profile))
                            }
                        }
                        if (status.isNotBlank()) {
                            Text(status, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.owner_voice_security_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    private fun recordNextSample() {
        if (busy || sampleCount >= REQUIRED_SAMPLES) return
        lifecycleScope.launch {
            busy = true
            status = getString(R.string.owner_voice_prepare_model)
            try {
                val modelEngine = ensureEngine()
                status = getString(R.string.owner_voice_recording_prompt, sampleCount + 1)
                val samples = withContext(Dispatchers.IO) { OwnerVoiceAudioRecorder.capture() }
                val embedding = try {
                    withContext(Dispatchers.Default) { modelEngine.computeEmbedding(samples) }
                } finally {
                    samples.fill(0f)
                }
                embeddings.add(embedding)
                sampleCount = embeddings.size
                status = getString(R.string.owner_voice_sample_recorded)
            } catch (error: Exception) {
                status = getString(
                    R.string.owner_voice_enroll_error,
                    error.message ?: error.javaClass.simpleName
                )
            } finally {
                busy = false
            }
        }
    }

    private suspend fun ensureEngine(): OwnerVoiceEmbeddingEngine = withContext(Dispatchers.IO) {
        engine ?: OwnerVoiceEmbeddingEngine(
            OwnerVoiceModelManager.ensureModel(filesDir)
        ).also { engine = it }
    }


    private fun saveProfile() {
        if (busy || embeddings.size != REQUIRED_SAMPLES) return
        try {
            // Keep each enrollment recording as its own reference template.
            settings.ownerVoiceProfile = OwnerVoiceProfileCodec.encodeProfiles(embeddings)
            embeddings.forEach { it.fill(0f) }
            embeddings.clear()
            sampleCount = 0
            profileExists = true
            status = getString(R.string.owner_voice_profile_saved)
        } catch (error: Exception) {
            status = getString(
                R.string.owner_voice_enroll_error,
                error.message ?: error.javaClass.simpleName
            )
        }
    }

    private fun verifySample() {
        if (busy || !profileExists) return
        lifecycleScope.launch {
            busy = true
            status = getString(R.string.owner_voice_test_prompt)
            try {
                val modelEngine = ensureEngine()
                val samples = withContext(Dispatchers.IO) { OwnerVoiceAudioRecorder.capture() }
                val probe = try {
                    withContext(Dispatchers.Default) { modelEngine.computeEmbedding(samples) }
                } finally {
                    samples.fill(0f)
                }
                val enrolled = OwnerVoiceProfileCodec.decodeProfiles(settings.ownerVoiceProfile)
                    ?: throw IOException("Saved voice profile is missing or damaged")
                val similarity = try {
                    enrolled.map {
                        OwnerVoiceEmbeddingEngine.cosineSimilarity(it, probe)
                    }.average().toFloat()
                } finally {
                    probe.fill(0f)
                    enrolled.forEach { it.fill(0f) }
                }
                status = getString(R.string.owner_voice_similarity, similarity)
            } catch (error: Exception) {
                status = getString(
                    R.string.owner_voice_enroll_error,
                    error.message ?: error.javaClass.simpleName
                )
            } finally {
                busy = false
            }
        }
    }

    private fun deleteProfile() {
        if (busy) return
        settings.clearOwnerVoiceProfile()
        embeddings.forEach { it.fill(0f) }
        embeddings.clear()
        sampleCount = 0
        profileExists = false
        status = getString(R.string.owner_voice_profile_deleted)
    }

    override fun onDestroy() {
        embeddings.forEach { it.fill(0f) }
        embeddings.clear()
        engine?.close()
        engine = null
        super.onDestroy()
        if (!isChangingConfigurations && settings.hotwordEnabled) {
            HotwordService.start(this)
        }
    }

    companion object {
        private const val REQUIRED_SAMPLES = 3
    }
}
