# Voice Output and Owner Verification

## Scope

This document records the implementation boundary for two separate features:
1. Selecting the assistant's spoken voice (TTS output).
2. Verifying that an incoming voice command belongs to the enrolled device owner.

These features must not be conflated. Vosk wake-word recognition detects words; it does not authenticate a speaker.

## Existing TTS capability

The current Settings screen already stores provider-specific voice selections:
- ElevenLabs voice ID and speech speed;
- OpenAI voice;
- VOICEVOX style ID;
- Rig/Qwen speaker selection and custom voice definitions;
- TTS provider and Android TTS engine selection.

The next TTS pass should audit whether Android's native engine exposes its individual installed voices in the UI, and whether each provider's selected voice is applied consistently to both normal and continuous voice sessions. Do not add a duplicate provider selector.

## Owner verification architecture

### Candidate engine

Use sherpa-onnx speaker embedding extraction on-device. The app now references the Android runtime at version 2.0.3 and includes an installer for the 3D-Speaker ERes2Net VoxCeleb 16 kHz model. The installer pins the official release asset by its expected byte size (26,485,263) and SHA-256, and rejects incomplete or altered downloads. The embedding engine accepts mono Float PCM at 16 kHz, computes normalized embeddings, and supports cosine similarity. Enrollment references remain separate rather than being averaged into one vector. The derived profile is stored in the existing EncryptedSharedPreferences store; raw audio is not persisted. The selected ERes2Net model is trained on VoxCeleb English speech, so Russian-language speaker matching must be evaluated on the target phone and may require a different model or threshold calibration.

References:
- https://github.com/k2-fsa/sherpa-onnx
- https://k2-fsa.github.io/sherpa/onnx/speaker-identification/
- https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models
- https://github.com/modelscope/3D-Speaker

### Current implementation boundary

The runtime, checksum-pinned model downloader, embedding extraction wrapper, profile codec, encrypted preference slot, and foreground enrollment screen are present in the feature branch. Enrollment captures three separate four-second samples while the hotword service is stopped, computes one normalized embedding per recording, discards and clears raw PCM after each embedding is computed, and stores all three independent reference embeddings in encrypted preferences. The versioned profile codec also reads legacy single-vector profiles. Enrollment uses the dedicated `OwnerVoiceAudioRecorder` while the hotword service is stopped. Runtime candidate audio comes from the same app-owned `AudioRecord` PCM frames consumed by Vosk, through the short-lived in-memory window described below. The rolling buffer is populated only while an enrolled profile exists, and live frames are discarded when the microphone is paused. Neither path writes raw recordings to disk.

A pure `OwnerVoiceVerificationPolicy` decision component and unit tests now cover missing profiles, missing/invalid calibration thresholds, malformed embeddings, acceptance, and rejection. The runtime supplies `0.70` as an explicitly provisional diagnostic threshold; it is not device-calibrated and is not connected to command routing. This prevents a guessed similarity score from silently becoming an authentication rule.

The hotword service uses `VoskAudioRecordService`, an app-owned `AudioRecord` loop, and its frame observer now feeds a rolling four-second in-memory PCM window from the exact audio Vosk consumes. At wake-word detection the window is frozen before the microphone is released, so the diagnostic check does not open a second recorder, ask the user to repeat a phrase, or consume the beginning of the command. Command speech recognition starts immediately and does not wait for speaker-model loading or embedding inference. The wake-word entry uses a zero-millisecond application delay and suppresses the ready beep so it cannot mask the first syllable. The separate 350 ms grace period is retained only when an already-active session must claim a TTS barge-in. Android `SpeechRecognizer` cancellation and destruction are performed on the main thread before the flow releases its recognizer reference, avoiding an asynchronous microphone handoff race. Creation and listener registration happen in one main-thread operation; replacement, cancellation, and destruction are serialized there as well, and flow cleanup waits for destruction to finish before a new recognizer can be created. In parallel, `OpenClawSession` computes a local candidate embedding and compares it with each encrypted enrollment reference, using mean cosine similarity and a provisional threshold of `0.70`. The check is silent: no prompt, score, or result is shown. If the buffer is too short or model/embedding work fails, the diagnostic is skipped and command recognition continues. Temporary PCM frame buffers, partial enrollment captures, and candidate/reference embeddings are cleared on normal and error paths. The custom Vosk capture service closes its native recognizer exactly once after the audio worker exits, drops queued callbacks after shutdown, and force-releases `AudioRecord` if the worker does not respond to the normal stop request within the bounded timeout. The threshold is only a medium starter value, not calibrated on the Samsung Galaxy S23 FE. Accepted and rejected diagnostic outcomes are logged but neither grants access nor blocks commands. Device calibration, command-routing gating, and anti-replay/liveness checks remain unimplemented. Do not enable owner-only mode until those parts are complete and tested.


### Audio recovery and TTS handoff

The microphone capture loop reports negative `AudioRecord.read()` results and worker exceptions through one error callback. The hotword service clears and closes the failed capture owner before retrying, rather than retaining a non-null dead service reference. Consecutive failures use a bounded five-attempt backoff (2, 4, 6, 8, then 10 seconds); the counter resets only after 30 seconds of stable capture or an explicit session restart. A failed worker start is treated as a capture failure. Repeated service start commands share one Vosk model initialization job, and a model constructed after service cancellation is closed instead of leaked. The process-wide uncaught-exception handler is restored when the hotword service is destroyed.

TTS barge-in uses a separate internal resume signal from normal session completion. This records that Vosk is listening specifically to allow interruption of an active TTS session. The signal is sent once per complete TTS response, not once per text chunk, preventing repeated `AudioRecord` stop/restart cycles between chunks. A wake word in that window retains the 350 ms handoff grace period for the existing session; a normal fresh wake word still starts command recognition without that delay. Android `SpeechRecognizer` busy/client failures are retried at most three consecutive times to avoid an unbounded recognizer recreation loop. The retry counter resets only after a final recognition result; after exhaustion the session enters an explicit error state with a manual retry action rather than silently looping. The 30-second recognition watchdog closes a stalled flow through coroutine cancellation and its `awaitClose` cleanup; it only finishes the session when the assistant is not thinking or speaking. The two-second `Ready` UI fallback is tagged with a monotonically increasing recognition-attempt ID and checks that the matching listening job is still active, so an old timer cannot overwrite a later attempt's state. If setup fails because configuration is missing or the gateway is offline, the session stops its foreground service and resumes Vosk instead of leaving a stale microphone pause/notification active; the retry action revalidates configuration and gateway health before reopening the microphone. `onDestroy()` defensively invalidates pending callbacks, cancels listening/speaking/diagnostic jobs and the session scope, destroys the speech recognizer, shuts down TTS, abandons audio focus, stops the foreground service, and resumes hotword only after session audio owners are closed. Session and foreground-service wake locks retain bounded timeouts as leak protection but are renewed before expiry (8 minutes for the session lock, 4 minutes for the five-minute service lock) while the voice session remains active; cleanup cancels renewal and releases both locks. The hotword watchdog checks whether the app's `SessionForegroundService` is still running before recovering the microphone; a long-running active conversation therefore does not cause Vosk to reopen the microphone over the session recognizer. If the foreground session is no longer present, the watchdog restores hotword listening. These lifecycle paths have static source coverage and pure policy unit tests, but have not yet been run on CI or the target phone.

### Enrollment

- Require an explicit owner-initiated enrollment flow.
- Capture several short samples in different natural speaking conditions.
- Reject samples that are too short, clipped, silent, or noisy.
- Compute and store a separate normalized speaker embedding for each enrollment recording; compare the live candidate against all retained references.
- Store only the derived speaker template and enrollment metadata; do not retain raw recordings.
- Protect the template at rest using Android Keystore-backed encryption.
- Provide explicit re-enrollment and deletion controls.

### Verification

- Run verification locally on the phone before forwarding the recognized command to Hermes or OpenClaw.
- Use the same captured PCM audio path for wake-word detection and speaker verification where technically possible; do not open a second competing microphone recorder.
- Calibrate a conservative threshold using owner and non-owner samples on the target device.
- On low confidence, insufficient speech, model failure, or missing profile, do not silently bypass verification. Report that the owner could not be verified.
- Keep a clearly labelled optional unprotected mode for initial setup and recovery; never present it as owner-verified mode.
- Add a second factor (PIN/device authentication) for sensitive actions.

### Spoofing limitation

Speaker embeddings alone are not proof of liveness. A recording or synthesized imitation may pass a voice similarity check. Therefore:
- do not market this as perfect voice biometrics or anti-spoof protection;
- do not use voice match alone to authorize payments, account changes, or destructive device actions;
- evaluate replay and synthetic-speech attacks before enabling strict mode by default.

## Required implementation sequence

1. Finish and validate the existing Russian Vosk model path.
2. Audit TTS voice selection and native Android voice enumeration.
3. Add a standalone speaker-verification module and model downloader with checksum verification.
4. Replace Vosk's internally-owned `SpeechService` capture with the app-owned `AudioRecord` loop. This is implemented; its PCM observer feeds the rolling candidate window used by the post-wake diagnostic.
5. Complete the owner-voice flow. Enrollment, encrypted multi-reference profile storage, transient-audio clearing, and post-wake-word diagnostic comparison are implemented; calibrated decisions and fail-closed command routing remain outstanding.
6. Add/extend tests for diagnostic orchestration, enrollment state, missing/corrupt model, deletion, and failure handling.
7. Run CI build, unit tests, and lint.
8. Calibrate on the Samsung Galaxy S23 FE using owner and non-owner samples; test latency, battery, false acceptance, false rejection, replay, and synthetic speech before enabling strict mode.

## Acceptance criteria

- No owner voice recordings or embeddings are sent to Hermes, OpenClaw, or third-party TTS providers.
- The owner profile is stored locally and encrypted.
- A failed or uncertain verification blocks command forwarding when strict mode is enabled.
- The microphone is not opened by two independent capture loops.
- The app remains usable through an explicit recovery path if the owner profile is unavailable.
- CI passes before any device test; the main branch remains untouched until the feature is reviewed and accepted.


## Microphone permission and session startup

- `OpenClawSession` checks `RECORD_AUDIO` before starting its microphone foreground service or opening Android speech recognition.
- The permission is checked again when the user retries and immediately before each recognition attempt, covering revocation while the session object remains alive.
- If permission is missing, the session enters its localized microphone-permission error state, stops its session foreground service, releases its wake lock, and resumes the hotword service path. No recognizer is started.
- This is a defensive runtime guard, not a permission-request UI. The app must obtain the Android runtime permission through its normal foreground activity before voice interaction can work.
- Audio-focus grant/denial handling, Bluetooth/wired route changes, and Android 14–16 foreground-service eligibility still require device-level validation; they are not claimed as solved by this permission guard.


## Audio focus behavior

- Speech recognition requests transient exclusive audio focus with assistant/speech audio attributes on Android 8.0 and newer.
- The result of every focus request is checked. Focus is abandoned only when the corresponding request was granted, including the legacy pre-Android 8.0 path.
- A denied focus request is logged, but microphone recognition continues: Android audio focus governs audio coexistence and playback behavior; it is not a microphone permission grant. Device testing must still confirm acceptable behavior when another app owns audio focus.
- Bluetooth and wired route changes are not yet handled explicitly. Their behavior, including TTS output routing and microphone handoff during barge-in, remains a device-test item.

- Android `ERROR_AUDIO` now joins `ERROR_CLIENT` and `ERROR_RECOGNIZER_BUSY` in the bounded recognizer recovery path. This can recover from a transient audio input/route failure, such as a headset disconnect, but does not replace explicit route monitoring or device testing.
