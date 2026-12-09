// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceStreamingTextTest {
    @Test
    fun spacesOfTheDeltaSeparateWords() {
        // the delta carries the space between two words, it stays
        assertEquals(" tal.", VoiceInputManager.deltaWithoutDoubledSpaces(" tal.", 'é'))
        assertEquals(" Hola", VoiceInputManager.deltaWithoutDoubledSpaces(" Hola", null))
        assertEquals("tal.", VoiceInputManager.deltaWithoutDoubledSpaces("tal.", ' '))
    }

    @Test
    fun spacesAlreadyWrittenAreNotDoubled() {
        assertEquals("tal.", VoiceInputManager.deltaWithoutDoubledSpaces(" tal.", ' '))
        assertEquals("tal.", VoiceInputManager.deltaWithoutDoubledSpaces("  tal.", ' '))
        assertEquals("Segunda.", VoiceInputManager.deltaWithoutDoubledSpaces(" Segunda.", '\n'))
        assertEquals("", VoiceInputManager.deltaWithoutDoubledSpaces("  ", ' '))
    }
}
