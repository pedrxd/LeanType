// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.content.Context
import android.provider.UserDictionary
import com.leanbitlab.leantype.voice.VoiceConstants
import helium314.keyboard.latin.DictionaryFacilitator
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.utils.prefs
import java.util.Locale

/**
 * The vocabulary the voice providers receive so they spell the words of the user right: the terms of
 * the "vocabulary and context prompt" setting, and when enabled the words of the personal dictionary.
 *
 * The providers take only a handful of terms, so the manual ones come first and the dictionary is
 * capped and ordered: the words the user types most first, their frequency read from the learning
 * history of the keyboard. Nothing here is expensive: one query of the small personal dictionary and
 * one dictionary lookup per word.
 */
object VoiceVocabulary {
    /** the manual prompt is not the only vocabulary any more, but the providers still take few terms */
    const val MAX_DICTIONARY_TERMS = 20

    /** shorter words are too common to help, they only make the model hear things that were not said */
    private const val MIN_WORD_LENGTH = 3

    /** whether the personal dictionary takes part in the dictation vocabulary */
    fun isEnabled(context: Context): Boolean =
        context.prefs().getBoolean(VoiceConstants.PREF_VOICE_USE_PERSONAL_DICTIONARY, false)

    /** the manual prompt setting, split into the terms the providers taking a list receive */
    fun manualTerms(context: Context): List<String> =
        splitTerms(context.prefs().getString(VoiceConstants.PREF_VOICE_CUSTOM_PROMPT, "").orEmpty())

    fun splitTerms(text: String): List<String> = text.split(',', ';', '\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    /**
     * The words of the personal dictionary for the dictation language, most used first. A null
     * [language] (the model detects it on its own) takes only the words valid for every language.
     */
    fun personalDictionaryTerms(
        context: Context,
        language: String?,
        facilitator: DictionaryFacilitator?,
        maxTerms: Int = MAX_DICTIONARY_TERMS
    ): List<String> {
        if (!isEnabled(context)) return emptyList()
        val words = queryPersonalDictionary(context, language)
        // the loaded learning history knows how much the user types each word, ties keep the query order
        return rankByHistory(words) { facilitator?.getUserHistoryFrequency(it) ?: Dictionary.NOT_A_PROBABILITY }
            .take(maxTerms)
    }

    /** orders [candidates] by the frequency the user types them, the highest first */
    fun rankByHistory(candidates: List<String>, frequency: (String) -> Int): List<String> =
        candidates.sortedByDescending { frequency(it) }

    /**
     * The words of the personal dictionary: the same word may be stored for several locales, and
     * only what is long enough to help is kept.
     */
    private fun queryPersonalDictionary(context: Context, language: String?): List<String> {
        // the personal dictionary keeps Android locale strings ("es" or "es_ES"), null means every language
        val languageCode = language?.substringBefore('-')?.trim()?.lowercase(Locale.US)?.takeIf { it.length == 2 }
        val selection: String
        val selectionArgs: Array<String>?
        if (languageCode == null) {
            selection = "${UserDictionary.Words.LOCALE} IS NULL"
            selectionArgs = null
        } else {
            // "es" and "es_ES" are the same dictation language; in LIKE the _ is a single character wildcard
            selection = "${UserDictionary.Words.LOCALE} IS NULL OR ${UserDictionary.Words.LOCALE} = ? OR ${UserDictionary.Words.LOCALE} LIKE ?"
            selectionArgs = arrayOf(languageCode, "${languageCode}_%")
        }
        val cursor = context.contentResolver.query(
            UserDictionary.Words.CONTENT_URI,
            arrayOf(UserDictionary.Words.WORD),
            selection,
            selectionArgs,
            "${UserDictionary.Words.FREQUENCY} DESC"
        ) ?: return emptyList()
        val words = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        cursor.use {
            val wordIndex = it.getColumnIndexOrThrow(UserDictionary.Words.WORD)
            while (it.moveToNext()) {
                val word = it.getString(wordIndex)?.trim() ?: continue
                if (word.length < MIN_WORD_LENGTH || !seen.add(word.lowercase(Locale.US))) continue
                words.add(word)
            }
        }
        return words
    }

    /** the terms the manual prompt comes first, the dictionary follows, deduplicated, at most [maxTerms] */
    fun mergeTerms(manual: List<String>, dictionary: List<String>, maxTerms: Int): List<String> {
        val terms = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (term in manual + dictionary) {
            if (seen.add(term.lowercase(Locale.US))) terms.add(term)
            if (terms.size >= maxTerms) break
        }
        return terms
    }

    /** the same vocabulary as one list of terms, for the providers taking a list (context_bias) */
    fun combinedTerms(
        context: Context,
        language: String?,
        facilitator: DictionaryFacilitator?,
        maxTerms: Int
    ): List<String> =
        mergeTerms(manualTerms(context), personalDictionaryTerms(context, language, facilitator), maxTerms)

    /** the same vocabulary as free text, for the providers taking a prompt */
    fun prompt(context: Context, language: String?, facilitator: DictionaryFacilitator?): String? {
        val manual = context.prefs()
            .getString(VoiceConstants.PREF_VOICE_CUSTOM_PROMPT, "")?.trim()?.takeIf { it.isNotEmpty() }
        val dictionary = personalDictionaryTerms(context, language, facilitator)
            .joinToString(", ")
            .takeIf { it.isNotEmpty() }
        return listOfNotNull(manual, dictionary).joinToString("\n").takeIf { it.isNotEmpty() }
    }
}
