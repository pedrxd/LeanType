/*
 * Copyright (C) 2026 LeanBitLab
 * SPDX-License-Identifier: GPL-3.0-only
 */
package helium314.keyboard.latin.utils

object MistralModels {
    /** Value the text settings start with: an alias, so it follows the newest version on its own. */
    const val DEFAULT_MODEL = "mistral-small-latest"

    const val CHAT_ENDPOINT = "https://api.mistral.ai/v1/chat/completions"
    const val MODELS_ENDPOINT = "https://api.mistral.ai/v1/models"
    const val AUDIO_ENDPOINT = "https://api.mistral.ai/v1/audio/transcriptions"
    const val REALTIME_ENDPOINT = "wss://api.mistral.ai/v1/audio/transcriptions/realtime"

    /**
     * Value the voice setting starts with: the realtime model writes the text while the user speaks, which is what
     * the dictation does best.
     */
    const val DEFAULT_VOICE_MODEL = "voxtral-mini-transcribe-realtime-3"

    /**
     * Model that transcribes a finished recording. Used when the selected model only streams, so a dictation whose
     * live session failed is still uploaded.
     */
    const val BATCH_VOICE_MODEL = "voxtral-mini-transcribe-3"

    /** Whether the model transcribes over the realtime websocket instead of an upload. */
    fun isRealtimeVoiceModel(model: String): Boolean = model.contains("realtime")

    /**
     * Look-ahead of the realtime model in milliseconds. The server accepts any value from 80 to 1200 and 2400;
     * these are the ones worth offering. Lower reacts sooner, higher recognizes more accurately, and 480 is
     * Mistral's recommended starting point.
     */
    val TRANSCRIPTION_DELAYS_MS = listOf(240, 480, 960, 2400)
}
