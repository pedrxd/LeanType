// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

/**
 * Recognizes the dictation while it is still being recorded: the audio is handed over frame by frame and the text
 * arrives before the recording ends. Only the standard flavor provides one, the offline one recognizes locally.
 *
 * The recognized text is append-only: the server never corrects what it already sent, so the caller only has to add
 * the new pieces to the editor and never rewrite them, which would show up as words disappearing while dictating.
 */
interface StreamingTranscriber {

    interface Listener {
        /** Text recognized since the last call, to append as it comes. */
        fun onDelta(text: String)

        /** The running turn is over: the text appended so far is one sentence and the next one follows it. */
        fun onTurnClosed()

        /** No more text will arrive, the session is complete. */
        fun onCompleted()

        /** The session cannot transcribe: the caller uploads the recording instead. */
        fun onFailed(message: String)
    }

    fun start(languageTag: String?, listener: Listener)

    /** Audio just captured as 16 bit PCM mono at [SAMPLE_RATE], the same frames [android.media.AudioRecord] reads. */
    fun push(pcm: ByteArray, length: Int)

    /** No more audio: the pending turns are flushed and [Listener.onCompleted] follows. */
    fun finish()

    fun cancel()

    companion object {
        const val SAMPLE_RATE = 16_000
    }
}
