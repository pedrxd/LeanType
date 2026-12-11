// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceVocabularyTest {

    @Test
    fun splitTermsTakesCommasSemicolonsAndLineBreaks() {
        assertEquals(
            listOf("LeanType", "Voxtral", "Pedro", "rmruiz"),
            VoiceVocabulary.splitTerms(" LeanType, Voxtral ; Pedro\nrmruiz ")
        )
        assertEquals(emptyList<String>(), VoiceVocabulary.splitTerms(" , ; \n"))
    }

    @Test
    fun rankByHistoryPutsTheMostTypedWordsFirstAndKeepsTheOrderOfTies() {
        val ranked = VoiceVocabulary.rankByHistory(listOf("alpha", "beta", "gamma", "delta")) {
            when (it) {
                "gamma" -> 200
                "alpha" -> 10
                else -> -1
            }
        }
        // beta and delta tie on -1, they keep the order they came in
        assertEquals(listOf("gamma", "alpha", "beta", "delta"), ranked)
    }

    @Test
    fun mergeTermsKeepsTheManualPromptFirstAndDeduplicates() {
        val terms = VoiceVocabulary.mergeTerms(
            listOf("LeanType", "voxtral"),
            listOf("Voxtral", "Pedro", "leantype"),
            maxTerms = 10
        )
        assertEquals(listOf("LeanType", "voxtral", "Pedro"), terms)
    }

    @Test
    fun mergeTermsDropsDictionaryWordsWhenTheManualPromptFillsTheList() {
        val terms = VoiceVocabulary.mergeTerms(
            listOf("a", "b", "c"),
            listOf("d", "e"),
            maxTerms = 4
        )
        assertEquals(listOf("a", "b", "c", "d"), terms)
    }
}
