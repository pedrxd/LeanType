// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VoiceAudioEncoderTest {

    private fun pcm(milliseconds: Int, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val samples = sampleRate * milliseconds / 1000
        return ByteArray(samples * BYTES_PER_SAMPLE) { ((it * 37) % 251).toByte() }
    }

    /** Feeds the encoder the way the capture thread does, then completes the recording. */
    private fun encodeWhileRecording(pcm: ByteArray, workDir: File): VoiceAudioEncoder.EncodedAudio {
        val streaming = VoiceAudioEncoder.Streaming(SAMPLE_RATE, workDir)
        streaming.feed(pcm, 0, pcm.size)
        return VoiceAudioEncoder.finishRecording(streaming, pcm, SAMPLE_RATE)
    }

    @Test
    fun aDictationWithoutEncoderIsStillComplete() {
        val encoded = VoiceAudioEncoder.finishRecording(null, pcm(1000), SAMPLE_RATE)

        assertEquals("audio/wav", encoded.mimeType)
        assertEquals(44 + pcm(1000).size, encoded.bytes.size)
    }

    @Test
    fun uncompressedFallbackCarriesEverySample() {
        val source = pcm(1000)
        val encoded = encodeWhileRecording(source, freshWorkDir())

        assumeTrue("the encoder of this runtime compressed", encoded.mimeType == "audio/wav")
        val payload = encoded.bytes.copyOfRange(44, encoded.bytes.size)
        assertTrue(payload.contentEquals(source))
    }

    @Test
    fun payloadMimeTypeMatchesItsFileName() {
        val encoded = encodeWhileRecording(pcm(1000), freshWorkDir())

        when (encoded.mimeType) {
            "audio/ogg" -> assertEquals("audio.ogg", encoded.fileName)
            "audio/wav" -> assertEquals("audio.wav", encoded.fileName)
            else -> fail("Unexpected audio type ${encoded.mimeType}")
        }
        assertTrue(encoded.bytes.isNotEmpty())
    }

    @Test
    fun compressedAudioIsSmallerThanItsSource() {
        val source = pcm(1000)
        val encoded = encodeWhileRecording(source, freshWorkDir())

        assumeTrue("the encoder of this runtime did not compress", encoded.mimeType != "audio/wav")
        assertTrue(encoded.bytes.size < source.size)
    }

    @Test
    fun encodingLeavesNoTemporaryFilesBehind() {
        val workDir = freshWorkDir()
        encodeWhileRecording(pcm(1000), workDir)

        val leftovers = workDir.listFiles()?.toList().orEmpty()
        assertTrue("temporary files left: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun cancelledDictationLeavesNoTemporaryFilesBehind() {
        val workDir = freshWorkDir()
        val source = pcm(1000)
        val streaming = VoiceAudioEncoder.Streaming(SAMPLE_RATE, workDir)
        streaming.feed(source, 0, source.size)

        streaming.abort()

        val leftovers = workDir.listFiles()?.toList().orEmpty()
        assertTrue("temporary files left: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun workDirIsCreatedWhenMissing() {
        val workDir = File(freshWorkDir(), "nested/voice-upload")
        val encoded = encodeWhileRecording(pcm(1000), workDir)

        assertTrue(encoded.bytes.isNotEmpty())
    }

    private fun freshWorkDir(): File = Files.createTempDirectory("voice-encoder").toFile()

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val BYTES_PER_SAMPLE = 2
    }
}
