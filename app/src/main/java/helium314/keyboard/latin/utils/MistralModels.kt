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

    /** Value the voice setting starts with: the batch model, which transcribes a finished recording. */
    const val DEFAULT_VOICE_MODEL = "voxtral-mini-transcribe-3"
}
