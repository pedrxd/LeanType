// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceSentenceContextTest {
    @Test
    fun sentenceStartsAfterEndOfSentenceOrAtTheBeginning() {
        assertEquals(true, VoiceInputManager.startsSentence(""))
        assertEquals(true, VoiceInputManager.startsSentence("Hola. "))
        assertEquals(true, VoiceInputManager.startsSentence("¿Qué tal?"))
        assertEquals(true, VoiceInputManager.startsSentence("Hola!\n"))
        assertEquals(true, VoiceInputManager.startsSentence("Hola\n"))
    }

    @Test
    fun sentenceContinuesInsideIt() {
        assertEquals(false, VoiceInputManager.startsSentence("Hola, "))
        assertEquals(false, VoiceInputManager.startsSentence("En primer lugar "))
        assertEquals(false, VoiceInputManager.startsSentence("y entonces dijo: "))
    }

    @Test
    fun textAfterTheCursorKeepsTheSentenceOpen() {
        assertEquals(true, VoiceInputManager.continuesAfterCursor("sigue la frase"))
        assertEquals(true, VoiceInputManager.continuesAfterCursor(" sigue la frase"))
    }

    @Test
    fun textAfterTheCursorEndsTheSentenceOrThereIsNone() {
        assertEquals(false, VoiceInputManager.continuesAfterCursor(""))
        assertEquals(false, VoiceInputManager.continuesAfterCursor("   "))
        assertEquals(false, VoiceInputManager.continuesAfterCursor(". Y otra frase"))
        assertEquals(false, VoiceInputManager.continuesAfterCursor("\nOtro párrafo"))
        assertEquals(false, VoiceInputManager.continuesAfterCursor(" "))
    }

    @Test
    fun properNounsKeepTheirCapitalMidSentence() {
        val dictionary = setOf("Madrid", "casa")
        val isValid: (String) -> Boolean = { it in dictionary }
        assertEquals(true, VoiceInputManager.keepsCapitalMidSentence("Madrid", isValid))
        assertEquals(true, VoiceInputManager.keepsCapitalMidSentence("MADRID", isValid))
    }

    @Test
    fun commonWordsContinueTheSentenceInLowercase() {
        val dictionary = setOf("casa", "Mesa", "mesa")
        val isValid: (String) -> Boolean = { it in dictionary }
        assertEquals(false, VoiceInputManager.keepsCapitalMidSentence("Casa", isValid))
        assertEquals(false, VoiceInputManager.keepsCapitalMidSentence("Mesa", isValid))
        assertEquals(false, VoiceInputManager.keepsCapitalMidSentence("Desconocida", isValid))
        assertEquals(false, VoiceInputManager.keepsCapitalMidSentence("casa", isValid))
    }

    @Test
    fun theFirstWordIsReadWithoutItsPunctuation() {
        assertEquals("Casa", VoiceInputManager.firstWordOf("Casa, que bonita."))
        assertEquals("Hola", VoiceInputManager.firstWordOf("\"Hola\""))
        assertEquals(null, VoiceInputManager.firstWordOf("..."))
        assertEquals("¿Qué", VoiceInputManager.firstWordOf("¿Qué tal?"))
    }

    @Test
    fun aWordStartsAfterWhitespaceOrNothing() {
        assertEquals(true, VoiceInputManager.startsWord(null))
        assertEquals(true, VoiceInputManager.startsWord(' '))
        assertEquals(false, VoiceInputManager.startsWord('a'))
        assertEquals(false, VoiceInputManager.startsWord('.'))
    }
}
