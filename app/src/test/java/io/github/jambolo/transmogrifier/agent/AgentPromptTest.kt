package io.github.jambolo.transmogrifier.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentPromptTest {
    /** Section 2 of `docs/sharing-specification.md` gives the prompt's size and 64-bit FNV-1a hash. */
    @Test
    fun systemPromptMatchesTheSpecification() {
        val bytes = AgentPrompt.SYSTEM.encodeToByteArray()
        assertEquals(1241, bytes.size)
        assertEquals("fca7ca7cb6f40d7d", fnv1a64(bytes).toULong().toString(16))
    }

    private fun fnv1a64(bytes: ByteArray): Long {
        var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        for (byte in bytes) {
            hash = hash xor (byte.toLong() and 0xff)
            hash *= 0x100000001b3L
        }
        return hash
    }
}
