// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import helium314.keyboard.latin.cjk.CjkInputManager
import androidx.annotation.VisibleForTesting

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.leanbitlab.leantype.voice.IVoiceCallback
import com.leanbitlab.leantype.voice.VoiceConstants
import com.leanbitlab.leantype.voice.VoiceSessionConfig
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.R
import helium314.keyboard.latin.RichInputMethodManager
import helium314.keyboard.latin.utils.InputTypeUtils
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.NetworkUtils
import helium314.keyboard.latin.utils.ScriptUtils
import helium314.keyboard.latin.utils.ProofreadService
import helium314.keyboard.latin.utils.prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

class VoiceInputManager(
    private val ims: LatinIME,
    private val pluginManager: VoicePluginManager
) {

    enum class VoiceState {
        IDLE,
        CONNECTING_PLUGIN,
        STARTING_SESSION,
        RECORDING,
        PROCESSING_FINAL,
        ERROR
    }

    interface VoiceInputListener {
        fun onStateChanged(state: VoiceState)
        fun onError(message: String, canRetry: Boolean = true)
        fun onScreenKeepAliveChanged(keepAlive: Boolean) {}
    }

    data class CachedVoiceAudio(
        val audio: VoiceAudioEncoder.EncodedAudio,
        val languageTag: String,
        val recordedMs: Long = 0L,
        val timestamp: Long = System.currentTimeMillis()
    )

    var lastFailedOnlineAudio: CachedVoiceAudio? = null
        private set

    @Volatile
    var currentAudioLevel: Float = 0f
        private set

    @Volatile
    var isKeepScreenOnLeaseActive: Boolean = false
        private set

    fun clearFailedAudio() {
        lastFailedOnlineAudio = null
    }

    private fun isNetworkAvailable(): Boolean = NetworkUtils.isNetworkAvailable(ims)

    private fun isNetworkException(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is java.net.UnknownHostException ||
                cur is java.net.ConnectException ||
                cur is java.net.SocketTimeoutException ||
                cur is java.net.SocketException ||
                cur is java.net.NoRouteToHostException
            ) {
                return true
            }
            val msg = cur.message.orEmpty()
            if (msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true) ||
                msg.contains("Failed to connect", ignoreCase = true) ||
                msg.contains("No address associated with hostname", ignoreCase = true) ||
                msg.contains("Connection refused", ignoreCase = true) ||
                msg.contains("route to host", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return !isNetworkAvailable()
    }

    private var state = VoiceState.IDLE
    private var activeSessionId: String? = null

    /** the field the dictation was started in: its text goes only there */
    private var sessionEditor: String? = null

    private var audioRecord: AudioRecord? = null
    private var audioPipeWriteSide: ParcelFileDescriptor? = null
    private var audioPipeReadSide: ParcelFileDescriptor? = null

    private val isRecording = AtomicBoolean(false)
    private var audioThread: Thread? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastPartialText: String? = null
    private var connectingTimeoutRunnable: Runnable? = null
    private var handshakeTimeoutRunnable: Runnable? = null
    private var processingTimeoutRunnable: Runnable? = null
    // start of the current recording, the time for processing depends on its length
    private var recordingStartedAt = 0L
    private var needsCapitalStart = true
    /** the dictation started inside a sentence: its first letter continues it in lowercase */
    private var sessionStartsMidSentence = false
    /** the sentence goes on after the cursor: a dictated end-of-sentence period would cut it in two */
    private var sessionContinuesAfterCursor = false
    /** the text after the cursor starts with whitespace: it already separates the dictation from what follows */
    private var sessionCursorFollowedByWhitespace = false
    private var sessionEmittedText = ""
    /** text this dictation already left in the field, so cancelling can take all of it back */
    private val sessionCommittedText = StringBuilder()

    private var isCurrentSessionOnline = false
    private var onlineAudioInFlight: CachedVoiceAudio? = null
    private val onlineAudioBuffer = object : ByteArrayOutputStream() {
        override fun reset() {
            super.reset()
            buf = ByteArray(32)
        }
    }
    private var onlineStreamingEncoder: VoiceAudioEncoder.Streaming? = null
    /** session that transcribes while the user speaks, null when the provider cannot do it */
    @Volatile
    private var streamingTranscriber: StreamingTranscriber? = null
    /** whether the session wrote any text: a session that ends silently falls back to the upload */
    private var streamingTextReceived = false
    private var onlineEncodingJob: Job? = null
    private var onlineTranscriptionJob: Job? = null
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var listener: VoiceInputListener? = null
    var onOfflineSessionIdle: (() -> Unit)? = null

    fun setListener(listener: VoiceInputListener?) {
        this.listener = listener
    }

    fun getState(): VoiceState = state

    fun isRecording(): Boolean = state == VoiceState.RECORDING || state == VoiceState.STARTING_SESSION

    fun canStartVoice(): Boolean {
        val provider = RichInputMethodManager.getInstance().currentVoiceProvider
        val offlineEnabled = provider == VoiceConstants.VOICE_PROVIDER_OFFLINE
        val onlineEnabled = provider == VoiceConstants.VOICE_PROVIDER_ONLINE
        if (!offlineEnabled && !onlineEnabled) {
            Log.w(TAG, "canStartVoice: Voice input not enabled in preferences")
            return false
        }
        if (ContextCompat.checkSelfPermission(ims, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "canStartVoice: Missing RECORD_AUDIO permission")
            return false
        }
        if (isBlockedEditor(ims.currentInputEditorInfo)) {
            Log.w(TAG, "canStartVoice: Blocked editor (password)")
            return false
        }
        return true
    }

    fun startVoice() {
        if (state == VoiceState.RECORDING) {
            stopVoice()
            return
        }
        // a new session must not let a later Retry resend older audio
        clearFailedAudio()

        if (state != VoiceState.IDLE && state != VoiceState.ERROR) {
            Log.w(TAG, "Resetting previous state $state for new voice session")
            cancelVoice(notifyIdle = false)
        }

        if (!canStartVoice()) {
            notifyError("Voice input not available or permission missing", canRetry = false)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                ims.requestShowSelf(0)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to requestShowSelf", e)
            }
        }

        val onlineEnabled = RichInputMethodManager.getInstance().currentVoiceProvider == VoiceConstants.VOICE_PROVIDER_ONLINE
        if (onlineEnabled) {
            val service = ProofreadService(ims)
            val provider = service.getProvider()
            val hasKey = when (provider) {
                ProofreadService.AIProvider.GEMINI -> service.hasApiKey()
                ProofreadService.AIProvider.GROQ -> !service.getGroqToken().isNullOrBlank()
                ProofreadService.AIProvider.OPENAI -> !service.getHuggingFaceToken().isNullOrBlank()
                ProofreadService.AIProvider.MISTRAL -> !service.getMistralToken().isNullOrBlank()
            }
            if (!hasKey) {
                notifyError("API key for ${provider.name} not configured. Set it in Settings → AI Integration", canRetry = false)
                return
            }
            startOnlineVoice()
            return
        }

        pluginManager.cancelScheduledUnbind()
        pluginManager.cancelSession() // first: it notices a dead plugin
        val isConnected = pluginManager.isPluginConnected()
        Log.i(TAG, "startVoice: isConnected=$isConnected")

        val sessionId = UUID.randomUUID().toString()
        activeSessionId = sessionId
        sessionEditor = editorKey(ims.currentInputEditorInfo)
        startSentenceContext()
        sessionEmittedText = ""
        sessionCommittedText.setLength(0)
        isCurrentSessionOnline = false
        isKeepScreenOnLeaseActive = true

        // also when connected already: the plugin can crash during the dictation
        pluginManager.setConnectionListener(object : VoicePluginManager.PluginConnectionListener {
            override fun onPluginConnected(info: com.leanbitlab.leantype.voice.VoiceEngineInfo?) {
                cancelConnectingTimeout()
                mainHandler.post {
                    if (activeSessionId == sessionId && state == VoiceState.CONNECTING_PLUGIN) {
                        initiateSessionHandshake(sessionId)
                    }
                }
            }

            override fun onPluginDisconnected() {
                cancelConnectingTimeout()
                mainHandler.post {
                    if (activeSessionId == sessionId) {
                        notifyError("Plugin disconnected unexpectedly")
                        cleanupSession()
                        updateState(VoiceState.ERROR)
                    }
                }
            }
        })

        if (!isConnected) {
            updateState(VoiceState.CONNECTING_PLUGIN)
            scheduleConnectingTimeout(sessionId)
            val bound = pluginManager.bindIfNeeded()
            if (!bound) {
                cancelConnectingTimeout()
                notifyError(pluginManager.bindError)
                cleanupSession()
                updateState(VoiceState.ERROR)
                return
            }
        } else {
            initiateSessionHandshake(sessionId)
        }
    }

    private fun startOnlineVoice() {
        if (!isNetworkAvailable()) {
            val warningMsg = ims.getString(R.string.voice_no_internet_warning)
            notifyError(warningMsg)
            updateState(VoiceState.ERROR)
            return
        }
        val sessionId = UUID.randomUUID().toString()
        activeSessionId = sessionId
        sessionEditor = editorKey(ims.currentInputEditorInfo)
        startSentenceContext()
        sessionEmittedText = ""
        sessionCommittedText.setLength(0)
        isCurrentSessionOnline = true
        isKeepScreenOnLeaseActive = true
        synchronized(onlineAudioBuffer) {
            onlineAudioBuffer.reset()
        }
        abortOnlineStreamingEncoder()
        startStreamingTranscription(sessionId)
        if (streamingTranscriber == null) {
            if (ims.prefs().getBoolean(VoiceConstants.PREF_VOICE_TRANSCRIBE_WHILE_SPEAKING, false)) {
                startPiecewiseRecording()
                return
            }
            onlineStreamingEncoder = VoiceAudioEncoder.Streaming(SAMPLE_RATE, voiceUploadDir())
        }

        val started = startAudioRecordingThread()
        if (started) {
            updateState(VoiceState.RECORDING)
        } else {
            notifyError("Failed to start audio recording")
            cleanupSession()
            updateState(VoiceState.ERROR)
        }
    }

    private fun userVoicePrompt(): String? =
        VoiceVocabulary.prompt(ims, onlineLanguageTag(), ims.getDictionaryFacilitator())

    private fun buildSessionConfig(sessionId: String, prompt: String?): VoiceSessionConfig {
        val threads = ims.prefs().getString(VoiceConstants.PREF_VOICE_CPU_THREADS, "4")?.toIntOrNull() ?: 4

        return VoiceSessionConfig(
            sessionId = sessionId,
            mode = VoiceConstants.MODE_ACCURATE,
            languageTag = onlineLanguageTag(),
            sampleRate = SAMPLE_RATE,
            enablePartial = true,
            maxSegmentMs = 5000,
            hybridTimeoutMs = 0,
            hybridFallbackToVosk = false,
            cpuThreads = threads,
            customPrompt = prompt
        )
    }

    private fun initiateSessionHandshake(sessionId: String) {
        // transcribe the recording in pieces while still speaking
        if (ims.prefs().getBoolean(VoiceConstants.PREF_VOICE_TRANSCRIBE_WHILE_SPEAKING, false)) {
            startPiecewiseRecording()
            return
        }
        // also when the plugin was already connected (state IDLE): the microphone starts below, and only in
        // STARTING_SESSION the handshake timeout fires and stopVoice() works if the plugin does not answer yet
        updateState(VoiceState.STARTING_SESSION)

        val pipe: Array<ParcelFileDescriptor>
        try {
            pipe = ParcelFileDescriptor.createPipe()
            audioPipeReadSide = pipe[0]
            audioPipeWriteSide = pipe[1]
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create audio pipe", e)
            failHandshake("Failed to create audio pipe")
            return
        }

        val config = buildSessionConfig(sessionId, userVoicePrompt())

        val callback = object : IVoiceCallback.Stub() {
            override fun onSessionStarted() {
                mainHandler.post {
                    if (activeSessionId == sessionId) {
                        cancelHandshakeTimeout()
                        updateState(VoiceState.RECORDING)
                    }
                }
            }

            override fun onPartial(text: String?) {
                Log.i(TAG, "Received onPartial from plugin: ${text?.length ?: 0} chars")
                mainHandler.post {
                    if (activeSessionId == sessionId && isRecording.get()) {
                        syncRecognizedText(text.orEmpty(), isFinal = false)
                    }
                }
            }

            override fun onFinal(text: String?) {
                Log.i(TAG, "Received onFinal: ${text?.length ?: 0} chars (isRecording=${isRecording.get()})")
                mainHandler.post {
                    if (activeSessionId == sessionId) {
                        syncRecognizedText(text.orEmpty(), isFinal = true)
                        lastPartialText = null

                        if (!isRecording.get()) {
                            Log.i(TAG, "Final session commit complete, transitioning to IDLE")
                            cleanupSession()
                            updateState(VoiceState.IDLE)
                            onOfflineSessionIdle?.invoke()
                        } else {
                            Log.i(TAG, "Segment refined & committed. Continuing continuous recording.")
                        }
                    }
                }
            }

            override fun onError(code: Int, message: String?) {
                Log.e(TAG, "Received onError: code=$code, message='$message'")
                mainHandler.post {
                    if (activeSessionId == sessionId) {
                        clearComposingText()
                        notifyError(message ?: "Voice error ($code)")
                        cleanupSession()
                        updateState(VoiceState.ERROR)
                        onOfflineSessionIdle?.invoke()
                    }
                }
            }

            override fun onSessionEnded() {
                Log.i(TAG, "Received onSessionEnded, state=$state")
                mainHandler.post {
                    if (activeSessionId == sessionId) {
                        cleanupSession()
                        if (state != VoiceState.ERROR) {
                            updateState(VoiceState.IDLE)
                        }
                        onOfflineSessionIdle?.invoke()
                    }
                }
            }
        }

        // Set handshake timeout guard (8000 ms)
        handshakeTimeoutRunnable = Runnable {
            if (activeSessionId == sessionId && state == VoiceState.STARTING_SESSION) {
                Log.e(TAG, "Session handshake timed out")
                notifyError("Voice session handshake timed out")
                pluginManager.cancelSession()
                cleanupSession()
                updateState(VoiceState.ERROR)
                onOfflineSessionIdle?.invoke()
            }
        }
        handshakeTimeoutRunnable?.let {
            mainHandler.postDelayed(it, HANDSHAKE_TIMEOUT_MS)
        }

        // Start hardware audio capture IMMEDIATELY so the green mic privacy dot appears without IPC delay
        if (!startAudioRecordingThread()) {
            failHandshake("Failed to start audio recording")
            return
        }

        try {
            val pfdForPlugin = audioPipeReadSide
            if (pfdForPlugin != null) {
                audioPipeReadSide = null
                try {
                    if (!pluginManager.startSession(config, pfdForPlugin, callback))
                        failHandshake("Failed to start voice session with plugin")
                } finally {
                    closeQuietly(pfdForPlugin)
                }
            } else {
                throw IllegalStateException("Read-side pipe descriptor is null")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Remote exception starting voice session", e)
            failHandshake("Failed to start voice session with plugin")
        }
    }

    private fun failHandshake(message: String) {
        cancelHandshakeTimeout()
        notifyError(message)
        endSession(VoiceState.ERROR)
    }

    /** ends the session, and for an offline one starts the timer that unloads the model */
    private fun endSession(newState: VoiceState) {
        val wasOffline = !isCurrentSessionOnline // reset by the cleanup
        cleanupSession()
        updateState(newState)
        if (wasOffline) onOfflineSessionIdle?.invoke()
    }

    private fun startAudioRecordingThread(): Boolean {
        stopAudioLoop() // Prevent zombie thread overlap on rapid re-entry
        if (ContextCompat.checkSelfPermission(ims, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "startAudioRecordingThread: Missing RECORD_AUDIO permission")
            return false
        }

        val audioManager = ims.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        if (audioManager?.isMicrophoneMute == true) {
            Log.w(TAG, "Microphone is muted, not recording")
            return false
        }

        val minBufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufSize <= 0) {
            Log.e(TAG, "startAudioRecordingThread: Invalid min buffer size: $minBufSize")
            return false
        }

        // Multiply by 4 (at least 8192) to prevent hardware buffer overruns during Whisper inference blocks
        val bufferSize = maxOf(minBufSize * 4, FRAME_SIZE_BYTES * 8, 8192)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        )
        var record: AudioRecord? = null
        for (source in sources) {
            try {
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
                val builder = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSize)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    builder.setContext(ims)
                }
                val candidate = builder.build()
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioRecord initialized successfully with source: $source")
                    Log.i(TAG, "Audio format: encoding=PCM_16BIT, sampleRate=$SAMPLE_RATE Hz, channel=mono, bufferSize=$bufferSize bytes")
                    record = candidate
                    break
                } else {
                    candidate.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to create AudioRecord with source $source", e)
            }
        }

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize (state=${record?.state})")
            record?.release()
            return false
        }

        audioRecord = record
        try {
            audioRecord?.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "Exception in AudioRecord.startRecording", e)
            audioRecord?.release()
            audioRecord = null
            return false
        }

        isRecording.set(true)
        val isOnline = isCurrentSessionOnline
        // encoding runs while the microphone records: after stopping only the last buffers are left
        val streamingEncoder = if (isOnline) onlineStreamingEncoder else null
        val piecewise = piecewiseActive
        val generation = piecewiseGeneration
        val writePfd = if (!isOnline && !piecewise) {
            audioPipeWriteSide ?: return false
        } else null

        val silenceTimeoutSec = ims.prefs().getString(VoiceConstants.PREF_VOICE_SILENCE_TIMEOUT_SECONDS, "3")?.toIntOrNull() ?: 3
        val silenceTimeoutMs = if (silenceTimeoutSec > 0) silenceTimeoutSec * 1000L else 0L
        val initialTimeoutMs = if (silenceTimeoutSec > 0) maxOf(silenceTimeoutSec * 2000L, 6000L) else 0L

        val maxDurationSec = resolveMaxDurationSec(ims.prefs().getString(VoiceConstants.PREF_VOICE_MAX_DURATION_SECONDS, null), piecewise)
        val maxDurationMs = maxDurationSec * 1000L

        val sensitivity = ims.prefs().getString(VoiceConstants.PREF_VOICE_MIC_SENSITIVITY, "normal")
        val speechRmsThreshold = when (sensitivity) {
            "high" -> 60.0
            "low" -> 250.0
            else -> 120.0
        }

        // a timeout posted by this thread must not end a later session
        val sessionId = activeSessionId
        audioThread = Thread({
            val buffer = ByteArray(FRAME_SIZE_BYTES)
            var outputStream: FileOutputStream? = null
            var totalBytesWritten = 0L
            val sessionStartTime = System.currentTimeMillis()
            recordingStartedAt = sessionStartTime
            var lastSpeechTime = sessionStartTime
            var hasSpoken = false
            var ambientNoiseRms = speechRmsThreshold * 0.5
            // transcribe while speaking: the audio since the last cut, given to Whisper at a pause
            val piece = if (piecewise) ByteArrayOutputStream() else null
            val pieces = recordedPieces
            var pieceHasSpeech = false
            var pieceLastSpeech = 0L
            var pieceSpeechMs = 0
            var pieceLastSpeechEnd = 0 // bytes of the piece up to the end of the last speech frame

            try {
                if (!isOnline && writePfd != null) {
                    outputStream = FileOutputStream(writePfd.fileDescriptor)
                }
                while (isRecording.get()) {
                    val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                    if (read > 0) {
                        if (piece != null) {
                            piece.write(buffer, 0, read)
                        } else if (isOnline) {
                            synchronized(onlineAudioBuffer) {
                                onlineAudioBuffer.write(buffer, 0, read)
                            }
                            val realtime = streamingTranscriber
                            if (realtime != null) {
                                realtime.push(buffer, read)
                            } else {
                                streamingEncoder?.feed(buffer, 0, read)
                            }
                        } else {
                            outputStream?.write(buffer, 0, read)
                            outputStream?.flush()
                        }
                        totalBytesWritten += read

                        val now = System.currentTimeMillis()
                        if (maxDurationMs > 0L && (now - sessionStartTime >= maxDurationMs)) {
                            Log.i(TAG, "Max recording duration (${maxDurationMs}ms) reached. Stopping voice input.")
                            mainHandler.post { stopVoice() }
                            break
                        }

                        var sum = 0.0
                        var sampleCount = 0
                        var i = 0
                        while (i < read - 1) {
                            val sample = ((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)).toShort()
                            sum += sample.toDouble() * sample.toDouble()
                            sampleCount++
                            i += 2
                        }
                        val rms = if (sampleCount > 0) kotlin.math.sqrt(sum / sampleCount) else 0.0

                        // Normalize RMS for live audio visualizer (typical speech RMS: 100 - 3000)
                        val rawNormalized = if (rms > 40.0) {
                            ((rms - 40.0) / 1400.0).coerceIn(0.0, 1.0)
                        } else {
                            0.0
                        }
                        currentAudioLevel = kotlin.math.sqrt(rawNormalized).toFloat()

                        // Adaptively track noise floor to avoid background noise holding silence or screen-on leases
                        val effectiveSpeechThreshold = maxOf(speechRmsThreshold, ambientNoiseRms * 1.75 + 30.0)
                        val isSpeech = rms > effectiveSpeechThreshold
                        if (isSpeech) {
                            lastSpeechTime = now
                            hasSpoken = true
                        } else {
                            ambientNoiseRms = 0.95 * ambientNoiseRms + 0.05 * rms
                        }

                        if (piece != null) {
                            // same speech detection as the silence timeout, so pauses are found in noisy places too
                            if (isSpeech) {
                                pieceHasSpeech = true
                                pieceLastSpeech = now
                                pieceSpeechMs += read / BYTES_PER_MS
                                pieceLastSpeechEnd = piece.size()
                            }
                            val pieceMs = piece.size() / BYTES_PER_MS
                            val atPause = pieceHasSpeech && now - pieceLastSpeech >= PIECE_PAUSE_MS
                            // a piece needs some seconds of speech: Whisper invents text for very short ones
                            if ((atPause && pieceMs >= PIECE_MIN_MS) || pieceMs >= PIECE_MAX_MS) {
                                val bytes = trimTrailingSilence(piece.toByteArray(), pieceLastSpeechEnd)
                                piece.reset()
                                val enoughSpeech = pieceSpeechMs >= PIECE_MIN_SPEECH_MS
                                pieceHasSpeech = false
                                pieceSpeechMs = 0
                                pieceLastSpeechEnd = 0
                                if (enoughSpeech) {
                                    pieces.add(bytes)
                                    mainHandler.post { onPieceRecorded(generation) }
                                }
                            }
                        }

                        val keepScreenOnActive = shouldKeepRecordingScreenOn(now - lastSpeechTime)
                        if (keepScreenOnActive != isKeepScreenOnLeaseActive) {
                            isKeepScreenOnLeaseActive = keepScreenOnActive
                            mainHandler.post {
                                if (state == VoiceState.RECORDING) {
                                    listener?.onScreenKeepAliveChanged(keepScreenOnActive)
                                }
                            }
                        }

                        if (silenceTimeoutMs > 0L) {
                            if (hasSpoken && (now - lastSpeechTime > silenceTimeoutMs)) {
                                Log.i(TAG, "Silence timeout (${silenceTimeoutMs}ms) detected after speech. Stopping voice input.")
                                mainHandler.post { if (activeSessionId == sessionId) stopVoice() }
                                break
                            } else if (!hasSpoken && (now - sessionStartTime > initialTimeoutMs)) {
                                Log.i(TAG, "Initial silence timeout (${initialTimeoutMs}ms) detected. Cancelling voice input.")
                                // not if stop was tapped meanwhile: that dictation is being transcribed
                                mainHandler.post {
                                    if (activeSessionId == sessionId && state != VoiceState.PROCESSING_FINAL) cancelVoice()
                                }
                                break
                            }
                        }
                    } else if (read < 0) {
                        Log.e(TAG, "AudioRecord read error: $read")
                        break
                    } else {
                        // Prevent 100% CPU busy-spin when AudioRecord.read returns 0
                        try {
                            Thread.sleep(10)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRecording.get()) {
                    Log.e(TAG, "Exception in audio write loop", e)
                }
            } finally {
                currentAudioLevel = 0f
                if (piece != null) {
                    if (pieceSpeechMs >= PIECE_MIN_SPEECH_MS) pieces.add(trimTrailingSilence(piece.toByteArray(), pieceLastSpeechEnd))
                    mainHandler.post { onPiecewiseRecordingEnded(generation) }
                }
                try { outputStream?.close() } catch (_: Exception) {}
                Log.i(TAG, "Audio loop ended. Total wrote: $totalBytesWritten bytes")
                if (isRecording.get()) {
                    Log.i(TAG, "Audio loop finished while isRecording=true. Dispatching stopVoice()")
                    mainHandler.post { stopVoice() }
                }
            }
        }, "VoiceAudioThread").apply {
            isDaemon = true
            start()
        }

        return true
    }

    private fun scheduleConnectingTimeout(sessionId: String) {
        cancelConnectingTimeout()
        val runnable = Runnable {
            if (activeSessionId == sessionId && state == VoiceState.CONNECTING_PLUGIN) {
                Log.w(TAG, "Voice plugin connection timed out (8s)")
                notifyError("Voice plugin connection timed out")
                cleanupSession()
                updateState(VoiceState.ERROR)
                onOfflineSessionIdle?.invoke()
            }
        }
        connectingTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, HANDSHAKE_TIMEOUT_MS)
    }

    private fun cancelConnectingTimeout() {
        connectingTimeoutRunnable?.let {
            mainHandler.removeCallbacks(it)
            connectingTimeoutRunnable = null
        }
    }

    private fun scheduleProcessingTimeout(
        recordedMs: Long = if (recordingStartedAt > 0L) System.currentTimeMillis() - recordingStartedAt else 0L
    ) {
        cancelProcessingTimeout()
        // offline recognition of a longer message can take much longer than a fixed 15 s on a phone
        val timeoutMs = processingTimeoutFor(recordedMs)
        val runnable = Runnable {
            if (state == VoiceState.PROCESSING_FINAL) {
                Log.w(TAG, "Voice processing timed out (${timeoutMs / 1000}s)")
                if (piecewiseActive && isCurrentSessionOnline) {
                    failPiecewise("Voice processing timed out") // keeps the audio for the retry action
                    return@Runnable
                }
                onlineAudioInFlight?.let { lastFailedOnlineAudio = it }
                notifyError("Voice processing timed out")
                val wasOffline = !isCurrentSessionOnline
                // stop the plugin's recognition too: it would hold up the next dictation
                if (wasOffline) pluginManager.cancelSession()
                cleanupSession()
                updateState(VoiceState.ERROR)
                if (wasOffline) {
                    onOfflineSessionIdle?.invoke()
                }
            }
        }
        processingTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelProcessingTimeout() {
        processingTimeoutRunnable?.let {
            mainHandler.removeCallbacks(it)
            processingTimeoutRunnable = null
        }
    }

    private fun cancelHandshakeTimeout() {
        handshakeTimeoutRunnable?.let {
            mainHandler.removeCallbacks(it)
            handshakeTimeoutRunnable = null
        }
    }

    fun stopVoice() {
        Log.i(TAG, "stopVoice() called, state=$state, isOnline=$isCurrentSessionOnline")
        if (state == VoiceState.CONNECTING_PLUGIN) {
            cancelVoice()
            return
        }
        if (state == VoiceState.RECORDING || state == VoiceState.STARTING_SESSION) {
            updateState(VoiceState.PROCESSING_FINAL)
            scheduleProcessingTimeout()
            stopAudioLoop()
            if (isCurrentSessionOnline && !piecewiseActive) {
                val realtime = streamingTranscriber
                if (realtime != null) {
                    realtime.finish()
                } else {
                    processOnlineTranscription()
                }
            } else if (!piecewiseActive) {
                pluginManager.stopSession()
            }
        }
    }

    private fun processOnlineTranscription() {
        if (sessionEmittedText.isNotEmpty() || sessionCommittedText.isNotEmpty()) {
            Log.i(TAG, "Replacing the text of the realtime session with the uploaded transcription")
            clearComposingText()
        }
        val pcmBytes = synchronized(onlineAudioBuffer) {
            onlineAudioBuffer.toByteArray().also { onlineAudioBuffer.reset() }
        }
        if (pcmBytes.size < 3200) {
            Log.i(TAG, "Online voice audio too short (${pcmBytes.size} bytes), skipping")
            cleanupSession()
            updateState(VoiceState.IDLE)
            return
        }

        val languageTag = onlineLanguageTag()
        val sessionId = activeSessionId
        val streamingEncoder = onlineStreamingEncoder
        onlineStreamingEncoder = null
        onlineEncodingJob?.cancel()
        onlineEncodingJob = coroutineScope.launch(Dispatchers.IO) {
            val audio = VoiceAudioEncoder.finishRecording(streamingEncoder, pcmBytes, SAMPLE_RATE)
            mainHandler.post {
                if (activeSessionId != sessionId) {
                    Log.i(TAG, "Dropping encoded voice audio, the session ended meanwhile")
                    return@post
                }
                transcribeOnlineAudio(audio, languageTag, (pcmBytes.size / BYTES_PER_MS).toLong(), retryCount = 0)
            }
        }
    }

    private fun onlineErrorMessage(ex: Throwable): String =
        if (isNetworkException(ex)) ims.getString(R.string.voice_no_internet_warning) else ex.message ?: "Transcription failed"

    private fun onlineLanguageTag(): String {
        val prefLang = ims.prefs().getString(VoiceConstants.PREF_VOICE_LANGUAGE, VoiceConstants.VOICE_LANG_FOLLOW_KEYBOARD)
            ?: VoiceConstants.VOICE_LANG_FOLLOW_KEYBOARD
        return when (prefLang) {
            VoiceConstants.VOICE_LANG_AUTO -> "auto"
            VoiceConstants.VOICE_LANG_FOLLOW_KEYBOARD, "" -> {
                try {
                    RichInputMethodManager.getInstance().currentSubtypeLocale.toLanguageTag()
                } catch (_: Exception) {
                    java.util.Locale.getDefault().toLanguageTag()
                }
            }
            else -> prefLang
        }
    }

    private fun voiceUploadDir(): File = File(ims.cacheDir, "voice-upload")

    private fun startStreamingTranscription(sessionId: String) {
        val transcriber = try {
            ProofreadService(ims).createStreamingTranscriber(onlineLanguageTag())
        } catch (e: Exception) {
            Log.w(TAG, "Realtime transcription is not available", e)
            null
        } ?: return
        streamingTranscriber = transcriber
        streamingTextReceived = false
        transcriber.start(onlineLanguageTag(), object : StreamingTranscriber.Listener {

            override fun onDelta(text: String) {
                mainHandler.post {
                    if (activeSessionId != sessionId) return@post
                    if (!isRecording.get() && state != VoiceState.PROCESSING_FINAL) return@post
                    streamingTextReceived = true
                    appendStreamedText(text)
                }
            }

            override fun onTurnClosed() {
                mainHandler.post {
                    if (activeSessionId != sessionId) return@post
                    streamingTextReceived = true
                    endUtterance(ims.currentInputConnection, addSpace = false)
                }
            }

            override fun onCompleted() {
                mainHandler.post {
                    if (activeSessionId != sessionId) return@post
                    streamingTranscriber = null
                    if (state == VoiceState.PROCESSING_FINAL) {
                        if (!streamingTextReceived) {
                            // the session produced nothing: upload the recording instead of losing the dictation
                            Log.w(TAG, "Realtime session finished without text, uploading the recording")
                            processOnlineTranscription()
                        } else {
                            // the last turn may not have been closed by the server
                            endUtterance(ims.currentInputConnection)
                            cleanupSession()
                            updateState(VoiceState.IDLE)
                        }
                    } else if (isRecording.get()) {
                        Log.w(TAG, "Realtime session ended while recording, the recording is uploaded at the stop")
                    }
                }
            }

            override fun onFailed(message: String) {
                mainHandler.post { onStreamingTranscriptionFailed(sessionId, message) }
            }
        })
    }

    private fun onStreamingTranscriptionFailed(sessionId: String, message: String) {
        if (activeSessionId != sessionId) return
        Log.w(TAG, "Realtime transcription failed (state=$state): $message")
        streamingTranscriber = null
        if (state == VoiceState.PROCESSING_FINAL) {
            // nothing was uploaded yet, the recording goes through the encoder and the usual upload
            processOnlineTranscription()
        } else if (isRecording.get()) {
            Log.w(TAG, "Continuing the dictation, the recording is uploaded when it stops")
        }
    }

    private fun abortOnlineStreamingEncoder() {
        val encoder = onlineStreamingEncoder ?: return
        onlineStreamingEncoder = null
        try {
            encoder.abort()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to abort the streaming voice encoder", e)
        }
    }

    private fun transcribeOnlineAudio(
        audio: VoiceAudioEncoder.EncodedAudio,
        languageTag: String,
        recordedMs: Long = 0L,
        retryCount: Int
    ) {
        val sessionId = activeSessionId ?: UUID.randomUUID().toString().also { activeSessionId = it }
        val service = ProofreadService(ims)
        val cachedAudio = CachedVoiceAudio(audio, languageTag, recordedMs)
        val autoRetryEnabled = ims.prefs().getBoolean(VoiceConstants.PREF_VOICE_AUTO_RETRY, true)

        if (!isNetworkAvailable()) {
            Log.w(TAG, "No internet connection before voice AI API access")
            lastFailedOnlineAudio = cachedAudio
            val warningMsg = ims.getString(R.string.voice_no_internet_warning)
            notifyError(warningMsg)
            cleanupSession()
            updateState(VoiceState.ERROR)
            return
        }

        onlineAudioInFlight = cachedAudio
        onlineTranscriptionJob?.cancel()
        onlineTranscriptionJob = coroutineScope.launch(Dispatchers.IO) {
            val result = try {
                service.transcribeAudio(
                    audio.bytes,
                    languageTag,
                    previousText = null,
                    mimeType = audio.mimeType,
                    fileName = audio.fileName
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
            mainHandler.post {
                if (activeSessionId == sessionId) {
                    result.onSuccess { transcribedText ->
                        Log.i(TAG, "Online transcription success: ${transcribedText.length} chars")
                        lastFailedOnlineAudio = null
                        syncRecognizedText(transcribedText, isFinal = true)
                        lastPartialText = null
                        cleanupSession()
                        updateState(VoiceState.IDLE)
                    }.onFailure { ex ->
                        val isNetworkErr = isNetworkException(ex)
                        val err = onlineErrorMessage(ex)
                        Log.e(TAG, "Online transcription error (retryCount=$retryCount): $err", ex)
                        if (autoRetryEnabled && retryCount < 1 && !isNetworkErr) {
                            Log.i(TAG, "Auto-retrying online transcription in 1500ms...")
                            mainHandler.postDelayed({
                                if (activeSessionId == sessionId && state == VoiceState.PROCESSING_FINAL) {
                                    transcribeOnlineAudio(audio, languageTag, recordedMs, retryCount + 1)
                                }
                            }, 1500L)
                        } else {
                            lastFailedOnlineAudio = cachedAudio
                            notifyError(err)
                            cleanupSession()
                            updateState(VoiceState.ERROR)
                        }
                    }
                }
            }
        }
    }

    fun retryLastFailedOnlineVoice() {
        val cached = lastFailedOnlineAudio ?: return
        if (!isNetworkAvailable()) {
            val warningMsg = ims.getString(R.string.voice_no_internet_warning)
            notifyError(warningMsg)
            return
        }
        Log.i(TAG, "Retrying last failed online voice audio")
        updateState(VoiceState.PROCESSING_FINAL)
        scheduleProcessingTimeout(cached.recordedMs)
        activeSessionId = UUID.randomUUID().toString()
        sessionEditor = editorKey(ims.currentInputEditorInfo)
        transcribeOnlineAudio(cached.audio, cached.languageTag, cached.recordedMs, retryCount = 0)
    }

    @JvmOverloads
    fun cancelVoice(notifyIdle: Boolean = true) {
        Log.i(TAG, "cancelVoice() called, state=$state, isOnline=$isCurrentSessionOnline")
        if (state != VoiceState.IDLE || isRecording.get() || audioThread != null || audioRecord != null) {
            val wasOffline = !isCurrentSessionOnline
            // before the session state is cleared: the text it wrote is only known until then
            clearComposingText()
            cleanupSession()
            pluginManager.cancelSession()
            updateState(VoiceState.IDLE)
            if (notifyIdle && wasOffline) {
                onOfflineSessionIdle?.invoke()
            }
        }
    }

    private fun stopAudioLoop() {
        currentAudioLevel = 0f
        if (!isRecording.getAndSet(false)) return
        Log.i(TAG, "stopAudioLoop() executing")

        // 1. Unblock the blocking native read() call by stopping AudioRecord
        try {
            audioRecord?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord", e)
        }

        // 2. Wait for background VoiceAudioThread to fully exit native read() and terminate
        audioThread?.let { thread ->
            try {
                thread.join(1000)
                // 3. Edge-case guard: if driver hung, skip release to avoid native SIGABRT proxy crash
                if (thread.isAlive) {
                    Log.w(TAG, "VoiceAudioThread hung. Skipping release() to avoid native proxy crash.")
                    audioThread = null
                    audioRecord = null
                    closeQuietly(audioPipeWriteSide)
                    audioPipeWriteSide = null
                    return
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                Log.w(TAG, "Interrupted while joining audioThread", e)
            }
        }
        audioThread = null

        // 4. Safe to destroy native proxy ONLY after thread is confirmed dead
        try {
            audioRecord?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing AudioRecord", e)
        }
        audioRecord = null

        closeQuietly(audioPipeWriteSide)
        audioPipeWriteSide = null
    }

    // ---- transcribe while speaking ----
    // The recording is cut at speech pauses and each piece is given to the plugin as its own session while
    // recording goes on, one piece at a time. After stopping, only the last piece is left to transcribe.

    private var piecewiseActive = false
    private var inFlightPcm: ByteArray? = null
    /**
     * Counts piecewise sessions: the audio thread tags what it posts with the value it started with, so a late
     * post from a finished session cannot touch a newer one.
     */
    private var piecewiseGeneration = 0
    private var pieceTimeoutRunnable: Runnable? = null
    private val pendingPieces = java.util.ArrayDeque<ByteArray>()
    private var recordedPieces = ConcurrentLinkedQueue<ByteArray>()
    private var hadEmptyPiece = false
    /** id of the plugin session transcribing a piece, null if none */
    private var pieceInFlight: String? = null
    private var piecewiseRecordingEnded = false
    /** the text recognized so far, given to Whisper as context for the next piece */
    private var piecewiseContext = ""

    /** the field the dictation was started in: text of later pieces goes only there */
    private var piecewiseEditor: String? = null

    private fun startPiecewiseRecording() {
        piecewiseGeneration++
        piecewiseActive = true
        piecewiseEditor = editorKey(ims.currentInputEditorInfo)
        pendingPieces.clear()
        recordedPieces = ConcurrentLinkedQueue()
        hadEmptyPiece = false
        pieceInFlight = null
        piecewiseRecordingEnded = false
        piecewiseContext = ""
        cancelHandshakeTimeout()
        if (startAudioRecordingThread()) {
            updateState(VoiceState.RECORDING)
        } else {
            notifyError("Failed to start audio recording")
            endSession(VoiceState.ERROR)
        }
    }

    private fun takeRecordedPieces() {
        while (true) pendingPieces.addLast(recordedPieces.poll() ?: break)
    }

    private fun onPieceRecorded(generation: Int) {
        if (!piecewiseActive || generation != piecewiseGeneration) return
        takeRecordedPieces()
        transcribeNextPiece()
    }

    private fun onPiecewiseRecordingEnded(generation: Int) {
        if (!piecewiseActive || generation != piecewiseGeneration) return
        takeRecordedPieces()
        piecewiseRecordingEnded = true
        transcribeNextPiece()
    }

    private fun transcribeNextPiece() {
        if (!piecewiseActive || pieceInFlight != null) return
        val bytes = pendingPieces.pollFirst()
        if (bytes == null) {
            if (piecewiseRecordingEnded) {
                Log.i(TAG, "Transcribing while speaking: all pieces done")
                val nothingRecognized = hadEmptyPiece && piecewiseContext.isEmpty()
                if (nothingRecognized) notifyError(EmptyTranscriptionException().message!!, canRetry = false)
                endSession(if (nothingRecognized) VoiceState.ERROR else VoiceState.IDLE)
            }
            return
        }
        val pieceId = UUID.randomUUID().toString()
        pieceInFlight = pieceId
        if (isCurrentSessionOnline) {
            transcribeOnlinePiece(takeMergedPieces(bytes), pieceId, retry = 0)
            return
        }
        schedulePieceTimeout(pieceId, processingTimeoutFor((bytes.size / BYTES_PER_MS).toLong()))
        val context = piecewiseContext.takeLast(PIECE_CONTEXT_CHARS).trim()
        val prompt = listOfNotNull(userVoicePrompt(), context.takeIf { it.isNotEmpty() }).joinToString(" ").ifBlank { null }
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create audio pipe for a piece", e)
            failPiecewise("Failed to create audio pipe")
            return
        }
        val callback = object : IVoiceCallback.Stub() {
            override fun onSessionStarted() {}
            override fun onPartial(text: String?) {}
            override fun onFinal(text: String?) {
                Log.i(TAG, "Piece recognized: ${text?.length ?: 0} chars")
                mainHandler.post { insertPieceText(pieceId, text) }
            }
            override fun onError(code: Int, message: String?) {
                Log.e(TAG, "Piece error: code=$code, message='$message'")
                mainHandler.post { if (pieceInFlight == pieceId) failPiecewise(message ?: "Voice error ($code)") }
            }
            override fun onSessionEnded() {
                // the next piece only after the plugin is done, a new session would cancel this one
                mainHandler.post {
                    if (pieceInFlight != pieceId) return@post
                    cancelPieceTimeout()
                    pieceInFlight = null
                    transcribeNextPiece()
                }
            }
        }
        val started = try {
            pluginManager.startSession(buildSessionConfig(pieceId, prompt), pipe[0], callback)
        } finally {
            closeQuietly(pipe[0])
        }
        if (!started) {
            closeQuietly(pipe[1])
            failPiecewise("Failed to start voice session with plugin")
            return
        }
        Log.i(TAG, "Transcribing piece of ${bytes.size / BYTES_PER_MS} ms, ${pendingPieces.size} waiting")
        // the pipe holds only a few seconds of audio: write while the plugin reads, not on this thread
        Thread({
            try {
                FileOutputStream(pipe[1].fileDescriptor).use { it.write(bytes) }
            } catch (e: Exception) {
                Log.w(TAG, "Writing a piece to the plugin failed", e)
            } finally {
                closeQuietly(pipe[1])
            }
        }, "VoicePieceWriter").apply { isDaemon = true; start() }
    }

    /** Puts the text of a recognized piece into the field, unless the user moved on to another one. */
    private fun insertPieceText(pieceId: String, text: String?) {
        if (pieceInFlight != pieceId) return
        val editor = ims.currentInputEditorInfo
        if (editorKey(editor) != piecewiseEditor || isBlockedEditor(editor)) {
            // another app or field meanwhile: the rest of the dictation must not end up there
            Log.w(TAG, "Transcribing while speaking: field changed, dropping the rest")
            // say so instead of silently dropping it
            android.widget.Toast.makeText(ims, ims.getString(R.string.voice_piecewise_field_changed), android.widget.Toast.LENGTH_LONG).show()
            pendingPieces.clear()
            pluginManager.cancelSession()
            endSession(VoiceState.IDLE)
            return
        }
        var recognized = text.orEmpty().trim()
        // a piece after one without a sentence end continues the sentence: the server starts every piece with a capital letter
        if (!needsCapitalStart) recognized = lowercaseContinuation(recognized) { ims.isLowercaseFormMainDictWord(it) }
        if (recognized.isNotEmpty()) {
            syncRecognizedText(recognized, isFinal = true)
            piecewiseContext = (piecewiseContext + " " + recognized).takeLast(PIECE_CONTEXT_CHARS * 2)
        }
    }

    /** Pieces that piled up while a request was running go out as one: fewer requests and a shorter wait after stopping. */
    private fun takeMergedPieces(first: ByteArray): ByteArray {
        val out = ByteArrayOutputStream().apply { write(first) }
        while (true) {
            val next = pendingPieces.peekFirst() ?: break
            if (out.size() + next.size > ONLINE_MERGE_MAX_MS * BYTES_PER_MS) break
            out.write(pendingPieces.pollFirst()!!)
        }
        return out.toByteArray()
    }

    private fun transcribeOnlinePiece(pcm: ByteArray, pieceId: String, retry: Int) {
        inFlightPcm = pcm
        schedulePieceTimeout(pieceId, processingTimeoutFor((pcm.size / BYTES_PER_MS).toLong()))
        val wav = AudioUtils.pcmToWav(pcm, SAMPLE_RATE, 1, 16)
        val languageTag = onlineLanguageTag()
        val service = ProofreadService(ims)
        val previousText = piecewiseContext.takeLast(PIECE_CONTEXT_CHARS).trim()
        Log.i(TAG, "Transcribing online piece of ${pcm.size / BYTES_PER_MS} ms, ${pendingPieces.size} waiting")
        onlineTranscriptionJob = coroutineScope.launch(Dispatchers.IO) {
            val result = try {
                service.transcribeAudio(wav, languageTag, previousText)
            } catch (e: Exception) {
                Result.failure(e)
            }
            // a cough or noise is no reason to end the dictation
            val isEmpty = result.exceptionOrNull() is EmptyTranscriptionException
            mainHandler.post {
                if (pieceInFlight != pieceId) return@post
                if (isEmpty) hadEmptyPiece = true
                (if (isEmpty) Result.success("") else result).onSuccess {
                    inFlightPcm = null
                    insertPieceText(pieceId, it)
                    // the field-changed case has reset the session: nothing left to continue
                    if (pieceInFlight == pieceId) {
                        cancelPieceTimeout()
                        pieceInFlight = null
                        transcribeNextPiece()
                    }
                }.onFailure { ex ->
                    // a network error is not worth a second try right away, the retry action offers it later
                    if (retry < 1 && !isNetworkException(ex) && ims.prefs().getBoolean(VoiceConstants.PREF_VOICE_AUTO_RETRY, true)) {
                        mainHandler.postDelayed({
                            if (pieceInFlight == pieceId) transcribeOnlinePiece(pcm, pieceId, retry + 1)
                        }, 1500L)
                    } else {
                        failPiecewise(onlineErrorMessage(ex))
                    }
                }
            }
        }
    }

    /** A plugin that never ends a piece's session would otherwise block all later pieces. */
    private fun schedulePieceTimeout(pieceId: String, timeoutMs: Long) {
        cancelPieceTimeout()
        val runnable = Runnable {
            if (pieceInFlight == pieceId) {
                Log.w(TAG, "Recognition of a piece timed out (${timeoutMs / 1000}s)")
                failPiecewise("Voice processing timed out")
            }
        }
        pieceTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelPieceTimeout() {
        pieceTimeoutRunnable?.let {
            mainHandler.removeCallbacks(it)
            pieceTimeoutRunnable = null
        }
    }

    private fun failPiecewise(message: String) {
        if (isCurrentSessionOnline) {
            stopAudioLoop() // the audio thread hands over what was said since the last cut
            takeRecordedPieces()
            val unsent = ByteArrayOutputStream()
            inFlightPcm?.let { unsent.write(it) }
            pendingPieces.forEach { unsent.write(it) }
            if (unsent.size() > 0) {
                val pcm = unsent.toByteArray()
                lastFailedOnlineAudio = CachedVoiceAudio(
                    VoiceAudioEncoder.encodeWav(pcm, SAMPLE_RATE),
                    onlineLanguageTag(),
                    (pcm.size / BYTES_PER_MS).toLong()
                )
            }
        }
        notifyError(message)
        pluginManager.cancelSession()
        endSession(VoiceState.ERROR)
    }

    @VisibleForTesting
    internal fun syncRecognizedText(rawText: String, isFinal: Boolean) {
        val ic = ims.currentInputConnection
        if (ic == null) {
            Log.e(TAG, "syncRecognizedText: InputConnection lost! (ic is null, isFinal=$isFinal)")
            return
        }
        if (!isRecording.get() && !isFinal) return

        // a restarted input (some web pages) doesn't cancel the dictation: don't write into another field
        val editor = ims.currentInputEditorInfo
        if (!mayDictateInto(sessionEditor, editor)) {
            Log.w(TAG, "syncRecognizedText: field changed, dropping the dictation")
            android.widget.Toast.makeText(ims, ims.getString(R.string.voice_piecewise_field_changed), android.widget.Toast.LENGTH_LONG).show()
            sessionEmittedText = ""
            sessionCommittedText.setLength(0)
            cancelVoice()
            return
        }
        // the corrections below delete before the cursor: that is the user's own text if the cursor was moved or something was typed
        if (!isOwnTextAtCursor(ic)) {
            Log.w(TAG, "syncRecognizedText: dictated text is not at the cursor, dropping the rest")
            android.widget.Toast.makeText(ims, ims.getString(R.string.voice_piecewise_field_changed), android.widget.Toast.LENGTH_LONG).show()
            sessionEmittedText = ""
            sessionCommittedText.setLength(0)
            cancelVoice()
            return
        }

        val isSmartPunctuationEnabled = ims.prefs().getBoolean(VoiceConstants.PREF_VOICE_SMART_PUNCTUATION, true)
        val processedRaw = if (!isSmartPunctuationEnabled) {
            stripSentencePunctuation(rawText)
        } else {
            rawText
        }
        val trimmed = processedRaw.trim()

        // If onFinal has empty text (e.g. silence timeout fired after audio stream closed),
        // lock whatever text was already emitted during partials and commit a trailing space.
        if (isFinal && trimmed.isEmpty()) {
            endUtterance(ic)
            return
        }

        if (trimmed.isEmpty()) return
        finishTypedWord(ic)

        // Sentence capitalization for the current utterance
        val fullTargetText = if (needsCapitalStart && trimmed.isNotEmpty()) {
            trimmed.replaceFirstChar { if (it.isLowerCase()) it.titlecase(java.util.Locale.ROOT) else it.toString() }
        } else if (sessionStartsMidSentence && sessionCommittedText.isEmpty() && continuesInLowercase(trimmed)) {
            trimmed.replaceFirstChar { if (it.isUpperCase()) it.lowercase(java.util.Locale.ROOT) else it.toString() }
        } else {
            trimmed
        }

        val current = sessionEmittedText

        // Find longest common prefix between what's in the editor from this utterance and the new target
        // (commonPrefixWith doesn't split an emoji)
        val commonPrefixLen = current.commonPrefixWith(fullTargetText).length

        val charsToDelete = current.length - commonPrefixLen
        val textToAppend = fullTargetText.substring(commonPrefixLen)

        if (charsToDelete == 0 && textToAppend.isEmpty() && !isFinal) {
            return
        }

        Log.i(TAG, "syncRecognizedText: current=${current.length} chars, target=${fullTargetText.length} chars, commonPrefixLen=$commonPrefixLen, delete=$charsToDelete, append=${textToAppend.length} chars, isFinal=$isFinal")

        ic.beginBatchEdit()
        try {
            if (charsToDelete > 0) {
                ic.deleteSurroundingText(charsToDelete, 0)
            }
            if (textToAppend.isNotEmpty()) {
                // not part of sessionEmittedText, so a correction doesn't delete it
                if (current.isEmpty() && editor?.let { InputTypeUtils.isUriOrEmailType(it.inputType) } != true
                    && needsSpaceBefore(ic.getTextBeforeCursor(2, 0), textToAppend)) {
                    ic.commitText(" ", 1)
                }
                ic.commitText(textToAppend, 1)
            }
            if (isFinal && fullTargetText.isNotEmpty()) {
                sessionEmittedText = fullTargetText
                ic.finishComposingText()
                endUtterance(ic)
            } else {
                sessionEmittedText = fullTargetText
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    /** A word still being typed is the composing text of the field: committing the dictated text would replace it. */
    private fun finishTypedWord(ic: InputConnection) {
        val cjkManager = CjkInputManager.getInstance(ims)
        if (cjkManager.isComposing) cjkManager.clearComposition(ic)
        if (!ims.inputLogic.wordComposer.isComposingWord()) return
        ims.mHandler.cancelUpdateSuggestionStrip()
        ims.inputLogic.finishInput()
        ims.setNeutralSuggestionStrip() // the suggestions were for that word
    }

    fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        // Delta algorithm tracks emitted text directly
    }

    private fun executeVoiceCommand(action: VoiceTextProcessor.Action, ic: InputConnection) {
        ic.finishComposingText()
        when (action) {
            VoiceTextProcessor.Action.NEW_LINE -> {
                ic.commitText("\n", 1)
            }
            VoiceTextProcessor.Action.NEW_PARAGRAPH -> {
                ic.commitText("\n\n", 1)
            }
            VoiceTextProcessor.Action.DELETE_LAST_WORD -> {
                val before = ic.getTextBeforeCursor(100, 0)?.toString() ?: return
                val trimmed = before.trimEnd()
                val lastSpace = trimmed.lastIndexOf(' ')
                val wordLen = if (lastSpace == -1) trimmed.length else trimmed.length - lastSpace - 1
                val totalDelete = wordLen + (before.length - trimmed.length)
                if (totalDelete > 0) {
                    ic.deleteSurroundingText(totalDelete, 0)
                }
            }
            VoiceTextProcessor.Action.CLEAR_ALL -> {
                ic.beginBatchEdit()
                try {
                    ic.performContextMenuAction(android.R.id.selectAll)
                    ic.commitText("", 1)
                } finally {
                    ic.endBatchEdit()
                }
            }
            VoiceTextProcessor.Action.SEND -> {
                val editorInfo = ims.currentInputEditorInfo
                if (editorInfo != null) {
                    val actionId = editorInfo.imeOptions and EditorInfo.IME_MASK_ACTION
                    if (actionId != EditorInfo.IME_ACTION_NONE && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
                        ic.performEditorAction(actionId)
                    } else {
                        ic.performEditorAction(EditorInfo.IME_ACTION_SEND)
                    }
                }
            }
        }
        Toast.makeText(ims, R.string.voice_command_executed, Toast.LENGTH_SHORT).show()
    }

    private fun isOwnTextAtCursor(ic: android.view.inputmethod.InputConnection): Boolean {
        val emitted = sessionEmittedText.takeLast(MAX_CHECKED_TEXT)
        return emitted.isEmpty() || endsWithDictated(ic.getTextBeforeCursor(emitted.length, 0), emitted)
    }

    /**
     * Appends the text of a realtime session. Its deltas only grow, so nothing already written is rewritten: the
     * rewrite of the partials is what made words disappear for a moment while dictating.
     */
    private fun appendStreamedText(delta: String) {
        if (delta.isEmpty()) return
        val ic = ims.currentInputConnection
        if (ic == null) {
            Log.e(TAG, "appendStreamedText: InputConnection lost")
            return
        }
        if (!mayDictateInto(sessionEditor, ims.currentInputEditorInfo)) {
            Log.w(TAG, "appendStreamedText: field changed, dropping the dictation")
            // it is in the previous field, cancelling must not delete from this one
            sessionEmittedText = ""
            sessionCommittedText.setLength(0)
            cancelVoice()
            return
        }
        val lastWritten = sessionEmittedText.lastOrNull() ?: sessionCommittedText.lastOrNull()
        val withoutDoubledSpace = deltaWithoutDoubledSpaces(delta, lastWritten)
        if (withoutDoubledSpace.isEmpty()) return
        val text = when {
            needsCapitalStart -> capitalizeFirstLetter(withoutDoubledSpace)
            sessionStartsMidSentence && sessionEmittedText.isEmpty() && sessionCommittedText.isEmpty() &&
                startsWord(lastWritten) && continuesInLowercase(withoutDoubledSpace) ->
                decapitalizeFirstLetter(withoutDoubledSpace)
            else -> withoutDoubledSpace
        }
        // committing into a composing region replaces it, and that took the word it covered away
        ic.finishComposingText()
        ic.commitText(text, 1)
        sessionEmittedText += text
        if (text.any { it.isLetter() }) needsCapitalStart = false
    }

    /**
     * Reads where the cursor sits when the dictation starts: the dictated text starts a sentence, or it
     * continues one; and the sentence may go on after the cursor, e.g. when a selected word is replaced.
     */
    private fun startSentenceContext() {
        val ic = ims.currentInputConnection
        val before = ic?.getTextBeforeCursor(SENTENCE_CONTEXT_CHARS, 0)?.toString().orEmpty()
        val after = ic?.getTextAfterCursor(SENTENCE_CONTEXT_CHARS, 0)?.toString().orEmpty()
        needsCapitalStart = startsSentence(before)
        sessionStartsMidSentence = !needsCapitalStart
        sessionContinuesAfterCursor = continuesAfterCursor(after)
        sessionCursorFollowedByWhitespace = after.firstOrNull()?.isWhitespace() == true
    }

    private fun capitalizeFirstLetter(text: String): String {
        val index = text.indexOfFirst { it.isLetter() }
        if (index < 0) return text
        return text.substring(0, index) +
            text[index].titlecase(java.util.Locale.ROOT) +
            text.substring(index + 1)
    }

    private fun decapitalizeFirstLetter(text: String): String {
        val index = text.indexOfFirst { it.isLetter() }
        if (index < 0) return text
        return text.substring(0, index) +
            text[index].lowercase(java.util.Locale.ROOT) +
            text.substring(index + 1)
    }

    /**
     * Whether the first word of [text] continues the sentence in lowercase: a word the dictionary knows
     * only in its capitalized form is a proper noun and keeps its capital even mid-sentence. Without a
     * dictionary nothing tells the two apart, so the word goes lowercase as before.
     */
    private fun continuesInLowercase(text: String): Boolean {
        val word = firstWordOf(text) ?: return true
        val facilitator = ims.getDictionaryFacilitator()
        return !keepsCapitalMidSentence(word) { facilitator.isValidSpellingWord(it) }
    }

    /**
     * Ends the utterance being written: its words stay and the next sentence starts after a space. A realtime
     * session closes its turns without one, with [addSpace] false: its deltas carry the spaces between the
     * turns, and the words of a turn keep arriving after its end, so a space of our own would double one of
     * theirs. [ic] is the connection the text of the session went to, null when it was lost.
     */
    private fun endUtterance(ic: InputConnection?, addSpace: Boolean = true) {
        if (sessionEmittedText.isEmpty()) return
        if (sessionContinuesAfterCursor && sessionEmittedText.endsWith(".")) {
            // the sentence goes on after the cursor: the model's end-of-sentence period would cut it in two
            ic?.beginBatchEdit()
            try {
                ic?.finishComposingText()
                ic?.deleteSurroundingText(1, 0)
            } finally {
                ic?.endBatchEdit()
            }
            sessionEmittedText = sessionEmittedText.dropLast(1)
            if (sessionEmittedText.isEmpty()) return
        }
        val addSeparator = addSpace &&
            !sessionEmittedText.last().isWhitespace() &&
            !sessionCursorFollowedByWhitespace
        if (ic != null && addSeparator) {
            ic.beginBatchEdit()
            try {
                ic.finishComposingText()
                ic.commitText(" ", 1)
            } finally {
                ic.endBatchEdit()
            }
        }
        val lastChar = sessionEmittedText.lastOrNull()
        needsCapitalStart = lastChar != null && lastChar in ".!?"
        sessionCommittedText.append(sessionEmittedText)
        if (addSeparator) sessionCommittedText.append(' ')
        sessionEmittedText = ""
    }

    /** Removes everything this dictation has written: the partial turn and the turns already closed. */
    private fun clearComposingText() {
        val written = sessionCommittedText.toString() + sessionEmittedText
        val ic = ims.currentInputConnection
        if (written.isNotEmpty()) {
            // only what the field really holds is deleted: if something else rewrote the text, deleting the
            // whole dictation would take away text the user had before dictating
            val deletable = if (ic == null) written.length else matchingSuffixLength(ic, written)
            Log.i(TAG, "clearComposingText: deleting $deletable of ${written.length} chars")
            if (deletable > 0) ic?.deleteSurroundingText(deletable, 0)
        }
        sessionEmittedText = ""
        sessionCommittedText.setLength(0)
        lastPartialText = null
    }

    /** How many characters at the end of [written] the field still holds, from the last one backwards. */
    private fun matchingSuffixLength(ic: InputConnection, written: String): Int {
        val actual = ic.getTextBeforeCursor(written.length, 0)?.toString() ?: return written.length
        var matching = 0
        while (matching < actual.length && matching < written.length &&
            actual[actual.length - 1 - matching] == written[written.length - 1 - matching]
        ) {
            matching++
        }
        return matching
    }

    private fun cleanupSession() {
        stopAudioLoop()
        cancelConnectingTimeout()
        cancelHandshakeTimeout()
        cancelProcessingTimeout()
        cancelPieceTimeout()
        piecewiseGeneration++
        piecewiseActive = false
        pendingPieces.clear()
        pieceInFlight = null
        inFlightPcm = null
        onlineAudioInFlight = null
        onlineEncodingJob?.cancel()
        onlineEncodingJob = null
        onlineTranscriptionJob?.cancel()
        onlineTranscriptionJob = null
        synchronized(onlineAudioBuffer) {
            onlineAudioBuffer.reset()
        }
        abortOnlineStreamingEncoder()
        streamingTranscriber?.cancel()
        streamingTranscriber = null
        isCurrentSessionOnline = false
        isKeepScreenOnLeaseActive = false
        pluginManager.setConnectionListener(null)
        recordedPieces.clear()
        closeQuietly(audioPipeReadSide)
        audioPipeReadSide = null
        closeQuietly(audioPipeWriteSide)
        audioPipeWriteSide = null
        activeSessionId = null
        sessionEmittedText = ""
        sessionCommittedText.setLength(0)
        sessionStartsMidSentence = false
        sessionContinuesAfterCursor = false
        sessionCursorFollowedByWhitespace = false
    }

    @Synchronized
    private fun updateState(newState: VoiceState) {
        val oldState = this.state
        if (oldState == newState) {
            Log.d(TAG, "State dedup: $oldState -> $newState (ignored)")
            return
        }
        Log.i(TAG, "State transition: $oldState -> $newState")
        this.state = newState
        // full speed for the plugin only while dictating
        val dictating = newState == VoiceState.RECORDING || newState == VoiceState.PROCESSING_FINAL
        mainHandler.post { pluginManager.setDictationPriority(dictating) }
        mainHandler.post {
            listener?.onStateChanged(newState)
        }
    }

    private fun notifyError(message: String, canRetry: Boolean = true) {
        mainHandler.post {
            // the suggestion strip can be hidden, and it cuts long reasons
            Toast.makeText(ims, message, Toast.LENGTH_LONG).show()
            listener?.onError(message, canRetry)
        }
    }

    fun release() {
        cancelVoice()
        coroutineScope.cancel()
        pluginManager.release()
    }

    companion object {
        private const val TAG = "VoiceInputManager"
        // not inside numbers, times and addresses: 1,000 10:30 example.com
        private val PUNCTUATION_REGEX =
            Regex("[?!;]|(?<!\\p{N})[,:]|[,:](?!\\p{N})|(?<![\\p{L}\\p{M}\\p{N}])\\.|\\.(?![\\p{L}\\p{M}\\p{N}])")

        internal fun stripSentencePunctuation(text: String) = text.replace(PUNCTUATION_REGEX, "")

        private const val SAMPLE_RATE = 16000
        private const val FRAME_SIZE_MS = 30
        private const val FRAME_SIZE_SHORTS = SAMPLE_RATE * FRAME_SIZE_MS / 1000 // 480 shorts
        private const val FRAME_SIZE_BYTES = FRAME_SIZE_SHORTS * 2 // 960 bytes
        private const val HANDSHAKE_TIMEOUT_MS = 8000L
        private const val PROCESSING_TIMEOUT_MS = 15000L

        /**
         * Time allowed for the final recognition: offline recognition on a phone can take longer than the
         * recording itself, so at least 2 min (the plugin may still be
         * loading the model) and three times the recording; it only ends a hung session.
         */
        internal fun processingTimeoutFor(recordedMs: Long): Long =
            maxOf(120_000L, PROCESSING_TIMEOUT_MS + 3 * recordedMs.coerceAtLeast(0L))
        private const val DEFAULT_MAX_DURATION_SEC = 30
        private const val LONGEST_DURATION_SEC = 30 * 60
        internal const val KEEP_SCREEN_ON_SILENCE_GRACE_MS = 60_000L

        /**
         * Resolves configured recording duration (< 0 or invalid -> default 30s). Unlimited (0) stays 0 only when
         * transcribing in pieces: otherwise the whole recording is held in memory, so it stops after 30 minutes.
         */
        internal fun resolveMaxDurationSec(rawValue: String?, piecewise: Boolean = false): Int {
            val parsed = rawValue?.toIntOrNull() ?: return DEFAULT_MAX_DURATION_SEC
            return when {
                parsed < 0 -> DEFAULT_MAX_DURATION_SEC
                parsed == 0 && !piecewise -> LONGEST_DURATION_SEC
                else -> parsed
            }
        }

        internal fun shouldKeepRecordingScreenOn(elapsedSinceSpeechMs: Long): Boolean {
            return elapsedSinceSpeechMs < KEEP_SCREEN_ON_SILENCE_GRACE_MS
        }

        /** Keeps screen awake only while voice UI is visible and active (releasing after 60s of silence while recording). */
        internal fun shouldKeepScreenOnForVoice(
            state: VoiceState,
            prefEnabled: Boolean,
            isImeWindowVisible: Boolean,
            isRecordingKeepAliveActive: Boolean
        ): Boolean {
            if (!prefEnabled || !isImeWindowVisible) return false
            return when (state) {
                VoiceState.CONNECTING_PLUGIN,
                VoiceState.STARTING_SESSION,
                VoiceState.PROCESSING_FINAL -> true
                VoiceState.RECORDING -> isRecordingKeepAliveActive
                VoiceState.IDLE,
                VoiceState.ERROR -> false
            }
        }
        private const val BYTES_PER_MS = SAMPLE_RATE * 2 / 1000
        /** silence that ends a piece when transcribing while speaking */
        private const val PIECE_PAUSE_MS = 700L
        /** shorter pieces wait for the next pause: Whisper invents text for very short audio */
        private const val PIECE_MIN_MS = 4000
        /** Whisper works on 30 s windows, cut before even without a pause */
        private const val PIECE_MAX_MS = 25000
        /** online pieces waiting behind a request are sent together up to this length */
        private const val ONLINE_MERGE_MAX_MS = 50_000
        private const val PIECE_CONTEXT_CHARS = 200
        /** a piece with less speech than this is noise, not worth transcribing */
        private const val PIECE_MIN_SPEECH_MS = 300
        /** audio kept after the last speech of a piece */
        private const val PIECE_TRAIL_PAD_MS = 500
        /** never trim a piece below this, Whisper does better with a little context */
        private const val PIECE_MIN_KEEP_MS = 1000

        /** Cuts the silence after the last speech off a piece, [lastSpeechEnd] is a byte offset into [audio]. */
        internal fun trimTrailingSilence(audio: ByteArray, lastSpeechEnd: Int): ByteArray {
            val keep = (lastSpeechEnd + PIECE_TRAIL_PAD_MS * BYTES_PER_MS).coerceAtLeast(PIECE_MIN_KEEP_MS * BYTES_PER_MS)
            val aligned = keep and 1.inv() // 16 bit samples
            return if (aligned >= audio.size) audio else audio.copyOf(aligned)
        }

        enum class VoiceKeyAction { START, STOP, IGNORE }

        /**
         * The text of a realtime delta, without the spaces that would double one the session already wrote: the
         * deltas carry their own spaces, also between the turns, so one that follows whitespace goes without its
         * leading spaces. Spaces are never added instead: a word may be split across two deltas.
         */
        internal fun deltaWithoutDoubledSpaces(delta: String, lastWritten: Char?): String =
            if (lastWritten?.isWhitespace() == true) delta.trimStart(' ') else delta

        /** chars of context read around the cursor when a dictation starts */
        private const val SENTENCE_CONTEXT_CHARS = 64

        /** whether the text before the cursor leaves a sentence open: the dictation continues it in lowercase */
        internal fun startsSentence(textBeforeCursor: String): Boolean {
            val before = textBeforeCursor.trimEnd(' ', '\t')
            return before.isEmpty() || before.last() in ".!?\n"
        }

        /** whether the sentence continues after the cursor: a dictated period would cut it in two */
        internal fun continuesAfterCursor(textAfterCursor: String): Boolean {
            val after = textAfterCursor.trimStart(' ', '\t')
            return after.isNotEmpty() && after.first() !in ".!?\n"
        }

        private val FIRST_WORD_REGEX = Regex("\\p{L}+")

        /** the first word of [text], without the punctuation around it; null when it has no letter */
        internal fun firstWordOf(text: String): String? = FIRST_WORD_REGEX.find(text)?.value

        /** whether a new word starts after [lastWritten], the last char of what is already there */
        internal fun startsWord(lastWritten: Char?): Boolean =
            lastWritten == null || lastWritten.isWhitespace()

        /**
         * Whether [word] is a proper noun: the dictionary knows its capitalized form, and its lowercase
         * form is not a word of its own. A word already in lowercase never tells the two apart.
         */
        internal fun keepsCapitalMidSentence(word: String, isValidSpelling: (String) -> Boolean): Boolean {
            val lowercase = word.lowercase(java.util.Locale.ROOT)
            if (lowercase == word) return false
            // an all-caps word is an acronym or a shouted word: the dictionary stores neither
            if (word == word.uppercase(java.util.Locale.ROOT)) return true
            return isValidSpelling(word) && !isValidSpelling(lowercase)
        }

        /**
         * What a press of the voice key does. While the final text is being recognized it does nothing: starting
         * a new session would cancel this one and drop that text (the cancel button on the strip does it on purpose).
         */
        internal fun voiceKeyActionFor(state: VoiceState, isRecording: Boolean): VoiceKeyAction = when {
            isRecording -> VoiceKeyAction.STOP
            state == VoiceState.PROCESSING_FINAL -> VoiceKeyAction.IGNORE
            else -> VoiceKeyAction.START
        }

        private const val MAX_CHECKED_TEXT = 200

        private const val PUNCTUATION_BEFORE_SPACE = ".!?,;:)…،؛؟।"
        private val scriptsWithoutSpaces =
            listOf(ScriptUtils.SCRIPT_THAI, ScriptUtils.SCRIPT_LAO, ScriptUtils.SCRIPT_KHMER, ScriptUtils.SCRIPT_MYANMAR)

        /** Whether [dictated] would stick to the word or sentence that ends the text [before] the cursor. */
        internal fun needsSpaceBefore(before: CharSequence?, dictated: String): Boolean {
            if (before.isNullOrEmpty() || dictated.isEmpty()) return false
            val previous = Character.codePointBefore(before, before.length)
            val first = dictated.codePointAt(0)
            if (!Character.isLetterOrDigit(first) || isWrittenWithoutSpaces(first) || isWrittenWithoutSpaces(previous)) return false
            // many Indic words end with a vowel sign, which is a mark and not a letter
            val isMark = Character.getType(previous).let {
                it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt()
            }
            return Character.isLetterOrDigit(previous) || isMark || PUNCTUATION_BEFORE_SPACE.any { it.code == previous }
        }

        private fun isWrittenWithoutSpaces(codePoint: Int) = Character.isIdeographic(codePoint)
            || codePoint in 0x3040..0x30FF // Hiragana, Katakana
            || scriptsWithoutSpaces.any { ScriptUtils.isLetterPartOfScript(codePoint, it) }

        /**
         * The language code for Whisper based online services, null to let them detect the language.
         * They know Norwegian as "no" only, and "zz" is our own code for no language.
         */
        internal fun whisperLanguageCode(languageTag: String): String? =
            when (val language = languageTag.substringBefore('-').lowercase(java.util.Locale.ROOT)) {
                "zz" -> null
                "nb" -> "no"
                else -> language
            }

        /**
         * Whether the text [before] the cursor is still the [dictated] text. True if the editor doesn't tell its text.
         * Editors may change the case, or return no-break spaces (web pages).
         */
        internal fun endsWithDictated(before: CharSequence?, dictated: String) =
            before.isNullOrEmpty() || before.toString().replace('\u00a0', ' ').endsWith(dictated.replace('\u00a0', ' '), ignoreCase = true)

        internal fun editorKey(info: EditorInfo?): String? = info?.let { "${it.packageName}|${it.fieldId}|${it.inputType}" }

        /** whether dictated text may go into [info], for a dictation started in the field with key [startedIn] */
        internal fun mayDictateInto(startedIn: String?, info: EditorInfo?) =
            !isBlockedEditor(info) && (startedIn == null || editorKey(info) == startedIn)

        fun isBlockedEditor(info: EditorInfo?): Boolean {
            if (info == null) return false
            return InputTypeUtils.isAnyPasswordInputType(info.inputType)
        }
    }

    private fun closeQuietly(pfd: ParcelFileDescriptor?) {
        try {
            pfd?.close()
        } catch (_: Exception) {}
    }
}
