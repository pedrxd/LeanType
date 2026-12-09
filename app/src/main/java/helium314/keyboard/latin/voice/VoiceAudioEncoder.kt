// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import helium314.keyboard.latin.utils.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Compresses a dictation to Opus in an Ogg container, the smallest format every online provider accepts. The voice
 * input encodes while the microphone records, so only the last buffers are left when the recording stops.
 *
 * The audio goes uncompressed as WAV whenever the device has no Opus encoder or the encoder cannot keep up: a
 * dictation is always uploaded, never lost.
 */
object VoiceAudioEncoder {

    class EncodedAudio(val bytes: ByteArray, val mimeType: String, val fileName: String)

    private const val TAG = "VoiceAudioEncoder"
    private const val OPUS_BITRATE = 64_000
    /** the encoder needs a silent tail to flush its last frames, ogg tolerates it inside the last packets */
    private const val OPUS_PADDING_SAMPLES = 640L
    private const val OPUS_CONTAINER_RATE = 48_000
    private const val UPLOAD_MIME = "audio/ogg"
    private const val UPLOAD_EXTENSION = "ogg"
    private const val BUFFER_BYTES = 32 * 1024
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val ENCODING_TIMEOUT_MS = 30_000L
    private const val DURATION_TOLERANCE_US = 250_000L
    /**
     * The capture thread hands over one 30 ms frame at a time, so waiting for the codec must not take longer than
     * that: a device whose encoder falls behind gets the recording as WAV instead.
     */
    private const val FEED_BUDGET_MS = 30L
    /** Two seconds of audio waiting for the encoder means it is not keeping up, the rest will not fit either. */
    private const val MAX_PENDING_BYTES = 64_000L

    /** Sends the recording uncompressed: used when the device could not encode it. */
    fun encodeWav(pcm: ByteArray, sampleRate: Int): EncodedAudio {
        val startMs = System.currentTimeMillis()
        val audio = EncodedAudio(AudioUtils.pcmToWav(pcm, sampleRate, 1, 16), "audio/wav", "audio.wav")
        Log.i(TAG, "Voice audio encoded: file=${audio.fileName}, mime=${audio.mimeType}, bytes=${audio.bytes.size} (PCM input: ${pcm.size} bytes, profile=WAV, took ${System.currentTimeMillis() - startMs} ms)")
        return audio
    }

    /**
     * Completes the file of a streaming session with the audio still pending. The recording goes uncompressed when
     * the device could not encode it.
     */
    fun finishRecording(streaming: Streaming?, pcm: ByteArray, sampleRate: Int): EncodedAudio =
        streaming?.finish(pcm.size / 2) ?: encodeWav(pcm, sampleRate)

    /**
     * Encodes the microphone audio while it is recorded: the capture thread hands over every chunk it has just read,
     * so at the end of the dictation only the last few buffers are left. One thread at a time uses it.
     */
    class Streaming(private val sampleRate: Int, private val workDir: File) {

        private val padding = ByteArray(OPUS_PADDING_SAMPLES.toInt() * 2)
        private val info = MediaCodec.BufferInfo()
        /** audio the encoder did not take yet, the capture thread keeps recording meanwhile */
        private val pending = ArrayDeque<ByteArray>()
        private var pendingBytes = 0L
        private var pendingOffset = 0
        private var encoder: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        private var outputFile: File? = null
        private var track = -1
        private var encoderStarted = false
        private var muxerStarted = false
        private var lastOutputUs = -1L
        private var consumed = 0L
        private var ended = false
        private var failed = false
        @Volatile
        private var closed = false

        /** Hands over the audio just captured. Never throws and never holds the capture thread up for long. */
        fun feed(pcm: ByteArray, offset: Int, length: Int) {
            if (closed || length <= 0) return
            try {
                if (!start()) return
                val chunk = pcm.copyOfRange(offset, offset + length)
                pending.addLast(chunk)
                pendingBytes += chunk.size
                if (pendingBytes > MAX_PENDING_BYTES) {
                    throw IllegalStateException("Voice audio encoder fell behind by $pendingBytes bytes")
                }
                feedPending(System.currentTimeMillis() + FEED_BUDGET_MS)
                drainOutput(0)
            } catch (e: Exception) {
                Log.w(TAG, "Streaming voice encoding failed, sending the recording as WAV", e)
                failed = true
                release()
            }
        }

        /**
         * Completes the file with the audio still pending, the encoder padding and the end of stream. Returns null
         * when the recording could not be encoded, the caller then sends the audio uncompressed.
         */
        fun finish(expectedSamples: Int): EncodedAudio? {
            if (closed) return null
            closed = true
            val file = outputFile
            if (failed || file == null) {
                abort()
                return null
            }
            val startMs = System.currentTimeMillis()
            var result: EncodedAudio? = null
            try {
                flushPending()
                queuePaddingAndEnd()
                drainUntilEnd()
                if (!muxerStarted) throw IllegalStateException("Voice audio encoder produced no output")
                muxer?.stop()
                muxerStarted = false
                Log.i(TAG, "Streaming voice encoding finished in ${System.currentTimeMillis() - startMs} ms (output=${file.length()} bytes)")
                val sourceBytes = expectedSamples * 2L
                if (!isComplete(file, sampleRate, expectedSamples)) {
                    Log.w(TAG, "Streamed audio is incomplete, sending the recording as WAV")
                } else if (file.length() >= sourceBytes) {
                    Log.w(TAG, "Streamed audio is not smaller than the recording, sending it as WAV")
                } else {
                    val bytes = file.readBytes()
                    result = EncodedAudio(bytes, UPLOAD_MIME, "audio.$UPLOAD_EXTENSION")
                    Log.i(TAG, "Voice audio encoded: file=audio.$UPLOAD_EXTENSION, mime=$UPLOAD_MIME, bytes=${bytes.size} (PCM input: $sourceBytes bytes, profile=OPUS, streamed in ${System.currentTimeMillis() - startMs} ms after the recording)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Streaming voice encoding failed, sending the recording as WAV", e)
            } finally {
                release()
                file.delete()
            }
            return result
        }

        /** Drops the recording without completing it: used when the dictation is cancelled. */
        fun abort() {
            closed = true
            val file = outputFile
            outputFile = null
            release()
            pending.clear()
            pendingBytes = 0
            pendingOffset = 0
            failed = true
            if (file != null && file.exists()) file.delete()
        }

        private fun start(): Boolean {
            if (encoder != null) return true
            if (failed || closed) return false
            // the ogg container and its opus encoder arrived with android 10
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Log.i(TAG, "Opus is not available on this device, recording the audio uncompressed")
                failed = true
                return false
            }
            var file: File? = null
            try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, OPUS_BITRATE)
                    setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                }
                val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
                if (name == null) {
                    Log.i(TAG, "No Opus encoder on this device, recording the audio uncompressed")
                    failed = true
                    return false
                }
                if (!workDir.isDirectory && !workDir.mkdirs()) {
                    Log.w(TAG, "Voice upload directory is not writable: $workDir")
                    failed = true
                    return false
                }
                file = File.createTempFile("voice_", ".$UPLOAD_EXTENSION", workDir)
                outputFile = file
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                val codec = MediaCodec.createByCodecName(name)
                encoder = codec
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                encoderStarted = true
                Log.i(TAG, "Streaming voice encoding started (profile=OPUS, codec=$name)")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Voice audio compression unavailable, recording the audio uncompressed", e)
                failed = true
                release()
                outputFile = null
                if (file != null && file.exists()) file.delete()
                return false
            }
        }

        /** Queues the audio waiting for the encoder, draining its output so it keeps accepting input. */
        private fun flushPending() {
            val deadline = System.currentTimeMillis() + ENCODING_TIMEOUT_MS
            while (pendingBytes > 0) {
                if (System.currentTimeMillis() > deadline) throw IllegalStateException("Voice audio encoding timed out")
                feedPending(deadline)
                drainOutput(DEQUEUE_TIMEOUT_US)
            }
        }

        private fun feedPending(deadline: Long) {
            val codec = encoder ?: return
            while (pendingBytes > 0 && System.currentTimeMillis() <= deadline) {
                val head = pending.peekFirst() ?: return
                val queued = queueInput(codec, head, pendingOffset, head.size - pendingOffset)
                if (queued <= 0) return
                pendingOffset += queued
                pendingBytes -= queued
                if (pendingOffset >= head.size) {
                    pending.removeFirst()
                    pendingOffset = 0
                }
            }
        }

        /** @return the number of bytes the encoder took, 0 when it has no free input buffer */
        private fun queueInput(codec: MediaCodec, source: ByteArray, offset: Int, length: Int): Int {
            val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (index < 0) return 0
            val buffer = codec.getInputBuffer(index)
                ?: throw IllegalStateException("Voice audio encoder returned no input buffer")
            buffer.clear()
            val count = minOf(buffer.remaining().toLong(), length.toLong()).let { it - it % 2 }.toInt()
            if (count < 2) throw IllegalStateException("Voice audio encoder rejected a sample")
            buffer.put(source, offset, count)
            val timeUs = consumed / 2 * 1_000_000L / sampleRate
            consumed += count
            codec.queueInputBuffer(index, 0, count, timeUs, 0)
            return count
        }

        /** Queues the silent tail the encoder needs to flush its frames, and marks the end of the stream with it. */
        private fun queuePaddingAndEnd() {
            val codec = encoder ?: throw IllegalStateException("Voice audio encoder is not running")
            val deadline = System.currentTimeMillis() + ENCODING_TIMEOUT_MS
            var queued = 0
            while (queued < padding.size) {
                if (System.currentTimeMillis() > deadline) throw IllegalStateException("Voice audio encoding timed out")
                val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (index < 0) {
                    drainOutput(DEQUEUE_TIMEOUT_US)
                    continue
                }
                val buffer = codec.getInputBuffer(index)
                    ?: throw IllegalStateException("Voice audio encoder returned no input buffer")
                buffer.clear()
                val count = minOf(buffer.remaining().toLong(), (padding.size - queued).toLong()).let { it - it % 2 }.toInt()
                if (count < 2) throw IllegalStateException("Voice audio encoder rejected a sample")
                buffer.put(padding, queued, count)
                queued += count
                val timeUs = consumed / 2 * 1_000_000L / sampleRate
                consumed += count
                val last = queued >= padding.size
                codec.queueInputBuffer(
                    index,
                    0,
                    count,
                    timeUs,
                    if (last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                )
            }
        }

        private fun drainUntilEnd() {
            val deadline = System.currentTimeMillis() + ENCODING_TIMEOUT_MS
            while (!ended) {
                if (System.currentTimeMillis() > deadline) throw IllegalStateException("Voice audio encoding timed out")
                drainOutput(DEQUEUE_TIMEOUT_US)
            }
        }

        private fun drainOutput(timeoutUs: Long) {
            val codec = encoder ?: return
            while (true) {
                val index = codec.dequeueOutputBuffer(info, timeoutUs)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (muxerStarted) throw IllegalStateException("Voice audio encoder changed format twice")
                    val writer = muxer ?: throw IllegalStateException("Voice audio muxer is not running")
                    track = writer.addTrack(codec.outputFormat)
                    writer.start()
                    muxerStarted = true
                } else if (index >= 0) {
                    try {
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (!isConfig && info.size > 0) {
                            if (!muxerStarted) {
                                throw IllegalStateException("Voice audio encoder wrote before its format")
                            }
                            val buffer = codec.getOutputBuffer(index)
                                ?: throw IllegalStateException("Voice audio encoder returned no output buffer")
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            info.presentationTimeUs = maxOf(info.presentationTimeUs, lastOutputUs + 1)
                            muxer?.writeSampleData(track, buffer, info)
                            lastOutputUs = info.presentationTimeUs
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            }
        }

        private fun release() {
            if (muxerStarted) runCatching { muxer?.stop() }
            muxerStarted = false
            runCatching { muxer?.release() }
            muxer = null
            val codec = encoder
            encoder = null
            if (codec != null) {
                if (encoderStarted) runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            encoderStarted = false
        }
    }

    private fun isComplete(file: File, sampleRate: Int, samples: Int): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            if (extractor.trackCount != 1) return false
            val format = extractor.getTrackFormat(0)
            if (format.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_OPUS) return false
            if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 1) return false
            if (format.getInteger(MediaFormat.KEY_SAMPLE_RATE) != OPUS_CONTAINER_RATE) return false
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                val expectedUs = samples * 1_000_000L / sampleRate
                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                if (durationUs < expectedUs - DURATION_TOLERANCE_US) return false
                if (durationUs > expectedUs + DURATION_TOLERANCE_US * 3) return false
            }
            extractor.selectTrack(0)
            if (extractor.sampleTime < 0) return false
            return extractor.readSampleData(ByteBuffer.allocate(BUFFER_BYTES), 0) > 0
        } catch (e: Exception) {
            Log.w(TAG, "Encoded voice audio could not be verified", e)
            return false
        } finally {
            extractor.release()
        }
    }
}
