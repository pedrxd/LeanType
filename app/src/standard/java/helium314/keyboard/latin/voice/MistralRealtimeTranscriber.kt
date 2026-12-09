// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.util.Base64
import helium314.keyboard.latin.utils.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * Realtime transcription of Mistral (Voxtral): every captured frame goes over a websocket, so the text appears
 * while the user is still speaking instead of after the upload of the whole recording.
 *
 * The session follows Mistral's protocol: the server opens with `session.created`, the client answers with
 * `session.update` carrying `audio_format`, `language`, `turn_detection` and `target_streaming_delay_ms`, and the
 * settings are confirmed with `session.updated`, after which the audio goes as `input_audio.append`.
 * `input_audio.end` closes the audio. The text arrives as append-only `transcription.text.delta` events and the
 * session finishes with `transcription.done`, which repeats the whole transcript.
 */
class MistralRealtimeTranscriber(
    private val token: String,
    endpoint: String,
    private val model: String,
    /** how much audio the server looks ahead before writing text, 0 keeps the default of the provider */
    private val textDelayMs: Int = 0,
    /** names and terms the model should spell right */
    private val contextBias: List<String> = emptyList()
) : StreamingTranscriber, WebSocketListener() {

    private val url = "$endpoint?model=${URLEncoder.encode(model, "UTF-8")}"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** frames read before the session accepted the audio, they are sent as soon as it does */
    private val pendingAudio = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var socket: WebSocket? = null
    /** the socket is open, the server is still creating the session */
    private var connected = false
    /** the session confirmed the settings, from now on the audio goes straight out */
    private var ready = false
    private var finishing = false
    private var endSent = false
    @Volatile
    private var language: String? = null
    /** everything already handed to the listener: the events repeat text and only the new part may be added */
    private val displayedText = StringBuilder()
    @Volatile
    private var closed = false
    @Volatile
    private var listener: StreamingTranscriber.Listener? = null
    /** turn detection arrived with the newest models, the 2602 one rejects the field */
    private val turnDetection = !model.contains("2602")

    override fun start(languageTag: String?, listener: StreamingTranscriber.Listener) {
        this.listener = listener
        // the session takes a two letter ISO 639-1 code, anything else is left to the detection of the model
        language = languageTag?.substringBefore('-')?.trim()?.takeIf { it.length == 2 }
        Log.i(TAG, "Starting realtime transcription: model=$model, language=${language ?: "auto"}, textDelay=${textDelayMs}ms")
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        socket = client.newWebSocket(request, this)
    }

    @Synchronized
    override fun push(pcm: ByteArray, length: Int) {
        if (closed || length <= 0) return
        if (ready) {
            sendAudio(pcm, length)
            return
        }
        // the audio waits for the session, the caller keeps the recording as fallback
        if (pendingBytes + length > MAX_PENDING_BYTES) {
            // dropping this frame would leave a hole in the audio, the whole recording goes to the upload instead
            fail("the realtime session took too long to accept audio")
            return
        }
        pendingAudio.addLast(pcm.copyOf(length))
        pendingBytes += length
    }

    @Synchronized
    override fun finish() {
        if (closed || finishing) return
        finishing = true
        if (!connected) {
            // nothing can be sent: the caller uploads the finished recording instead of losing the dictation
            fail("the realtime session never connected")
            return
        }
        Log.i(TAG, "Stopping realtime transcription, ${displayedText.length} chars shown")
        sendEnd()
        awaitDone()
    }

    override fun cancel() {
        synchronized(this) {
            if (closed) return
            closed = true
            pendingAudio.clear()
            pendingBytes = 0
        }
        closeQuietly()
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        Log.i(TAG, "Realtime websocket open (${response.code}), waiting for the session")
        synchronized(this) { connected = true }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "Unreadable realtime event: $text", e)
            return
        }
        val type = json.optString("type")
        when {
            type == "session.created" -> onSessionCreated(webSocket)
            type == "session.updated" -> onSessionUpdated()
            type == "transcription.text.delta" -> onDelta(json)
            type == "transcription.done" -> onDone(json)
            type == "turn.end" -> onTurnEnd(json)
            type.contains("error", ignoreCase = true) -> fail(errorMessage(json, text))
            else -> Log.d(TAG, "Unhandled realtime event: ${text.take(200)}")
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        fail("realtime socket failed${response?.let { " (${it.code})" }.orEmpty()}: ${t.message}")
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        if (!closed) fail("realtime socket closed by the server ($code $reason)")
    }

    /**
     * The settings may only be sent once the session exists, and the audio only once they are applied: the two
     * messages are answered with `session.created` and `session.updated`.
     */
    @Synchronized
    private fun onSessionCreated(webSocket: WebSocket) {
        Log.d(TAG, "Realtime session created, sending the settings")
        webSocket.send(sessionUpdate().toString())
    }

    @Synchronized
    private fun onSessionUpdated() {
        if (ready) return
        ready = true
        Log.i(TAG, "Realtime session ready, streaming the audio (${pendingBytes} bytes waiting)")
        while (pendingAudio.isNotEmpty()) {
            val chunk = pendingAudio.removeFirst()
            sendAudio(chunk, chunk.size)
        }
        pendingBytes = 0
        // the recording may have stopped while the session was being set up
        sendEnd()
    }

    private fun sessionUpdate(): JSONObject = JSONObject()
        .put("type", "session.update")
        .put(
            "session",
            JSONObject()
                .put("audio_format", JSONObject().put("encoding", "pcm_s16le").put("sample_rate", StreamingTranscriber.SAMPLE_RATE))
                .apply {
                    language?.let { put("language", it) }
                    // the text is committed per turn instead of at the end, the older model rejects the field
                    if (turnDetection) put("turn_detection", JSONObject())
                    // the model writes text once it has heard this much audio: lower is faster, higher more accurate
                    if (textDelayMs > 0) put("target_streaming_delay_ms", textDelayMs)
                    if (contextBias.isNotEmpty()) put("context_bias", JSONArray(contextBias))
                }
        )

    /** The error payload is `{ message, code }`, sometimes nested under `error`, sometimes at the top level. */
    private fun errorMessage(json: JSONObject, raw: String): String {
        val payload = json.optJSONObject("error") ?: json
        val message = payload.optString("message")
        val code = payload.optInt("code", 0)
        return if (message.isBlank()) raw else "$message (code $code)"
    }

    private fun sendAudio(pcm: ByteArray, length: Int) {
        val encoded = Base64.encodeToString(pcm, 0, length, Base64.NO_WRAP)
        val message = JSONObject()
            .put("type", "input_audio.append")
            .put("audio", encoded)
            .toString()
        if (socket?.send(message) != true) fail("the realtime session is not open")
    }

    /** Ends the audio once the session took the settings; the last turns still come back afterwards. */
    @Synchronized
    private fun sendEnd() {
        if (endSent || closed || !finishing || !ready) return
        endSent = socket?.send(JSONObject().put("type", "input_audio.end").toString()) == true
        if (!endSent) finishRemaining()
    }

    @Synchronized
    private fun onDelta(json: JSONObject) {
        emit(json.optString("text"))
    }

    @Synchronized
    private fun onDone(json: JSONObject) {
        // the event carries the whole session, only the part that extends what is written may be added
        val full = json.optString("text")
        val shown = displayedText.toString()
        val remainder = if (full.startsWith(shown)) full.substring(shown.length) else ""
        Log.i(TAG, "Realtime transcription done: ${full.length} chars total, ${remainder.length} new")
        emit(remainder)
        complete()
    }

    /** The turn is over: the text stays and the next sentence follows it. */
    @Synchronized
    private fun onTurnEnd(json: JSONObject) {
        Log.d(TAG, "Realtime turn ended (${json.optString("end_reason")})")
        listener?.onTurnClosed()
    }

    /** Hands over only the new text: the listener appends, it never rewrites what it already has. */
    private fun emit(text: String) {
        if (text.isEmpty()) return
        displayedText.append(text)
        listener?.onDelta(text)
    }

    /** Waits for `transcription.done`, the protocol's close takes one streaming delay. */
    private fun awaitDone() {
        scope.launch {
            repeat(COMPLETION_CHECKS) {
                delay(COMPLETION_STEP_MS)
                if (closed) return@launch
            }
            finishRemaining()
        }
    }

    @Synchronized
    private fun finishRemaining() {
        if (closed) return
        Log.w(TAG, "Realtime session did not finish on its own, keeping the ${displayedText.length} chars received")
        complete()
    }

    private fun complete() {
        if (closed) return
        closed = true
        Log.i(TAG, "Realtime transcription completed, ${displayedText.length} chars")
        listener?.onCompleted()
        closeQuietly()
    }

    @Synchronized
    private fun fail(message: String) {
        if (closed) return
        closed = true
        pendingAudio.clear()
        pendingBytes = 0
        Log.w(TAG, "Realtime transcription failed: $message")
        listener?.onFailed(message)
        closeQuietly()
    }

    @Synchronized
    private fun closeQuietly() {
        connected = false
        ready = false
        val current = socket
        socket = null
        if (current != null) {
            runCatching { current.close(1000, "dictation finished") }
        }
        scope.cancel()
    }

    private companion object {
        const val TAG = "MistralRealtime"
        /** about two seconds of audio can wait for the session, the caller keeps the raw PCM as fallback */
        const val MAX_PENDING_BYTES = 64_000
        const val COMPLETION_STEP_MS = 200L
        /** the protocol's close takes one streaming delay, 4 s is the safety timeout the SDK uses */
        const val COMPLETION_CHECKS = 20

        val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(10, TimeUnit.SECONDS)
                .build()
        }
    }
}
