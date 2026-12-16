package dev.ide.core.backend

import dev.ide.store.PreviewMatchService
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The AI league's helper: what the model is sent, and what is made of the many shapes its answer comes in. The
 * model itself is a lambda here, so nothing leaves the machine.
 */
class MatchAssistTest {
    private val file = """
        import androidx.compose.runtime.Composable

        @Composable
        fun Attempt() {
            Text("Hi")
        }
    """.trimIndent()

    private fun backend(answer: (system: String, prompt: String) -> Result<String>) =
        MatchBackend(PreviewMatchService.Unsupported, warm = { true }, model = { s, p -> answer(s, p) })

    @Test
    fun theModelIsSentTheFileAndTheRequestAndNeverTheTarget() = runBlocking {
        var system = ""
        var prompt = ""
        val out = backend { s, p -> system = s; prompt = p; Result.success("```kotlin\n$file\n```") }
            .assist("fun Attempt() {}", "  put a blue button under the title  ")
        assertEquals(file, out.code)
        assertNull(out.error)
        assertTrue("fun Attempt() {}" in prompt && "put a blue button under the title" in prompt)
        assertTrue("WHOLE updated file" in system && "Attempt()" in system)
        assertFalse("Target" in prompt, "the reference never reaches the model")
    }

    @Test
    fun theFileIsTakenOutOfWhateverTheModelWrapsItIn() {
        assertEquals(file, MatchBackend.extractFile("Here you go:\n\n```kotlin\n$file\n```\nHope that helps."))
        assertEquals(file, MatchBackend.extractFile("```\n$file\n```"))
        assertEquals(file, MatchBackend.extractFile(file), "bare code is the file")
        // Two blocks: the file is the long one, not the one-line aside.
        assertEquals(file, MatchBackend.extractFile("```kotlin\nval x = 1\n```\nand\n```kotlin\n$file\n```"))
        // Cut off by the token limit before the closing fence: what arrived is still used.
        assertEquals(file, MatchBackend.extractFile("```kotlin\n$file"))
        assertNull(MatchBackend.extractFile("I cannot help with that."))
        assertNull(MatchBackend.extractFile("```kotlin\nval onlyAValue = 1\n```"))
    }

    @Test
    fun aFailureComesBackAsAMessageNotAnException() = runBlocking {
        val refused = backend { _, _ -> Result.failure(IllegalStateException("Add an API key in the AI tab first.")) }.assist(file, "anything")
        assertNull(refused.code)
        assertEquals("Add an API key in the AI tab first.", refused.error)

        val threw = backend { _, _ -> error("socket closed") }.assist(file, "anything")
        assertEquals("socket closed", threw.error)

        val prose = backend { _, _ -> Result.success("Sure! What colour would you like?") }.assist(file, "anything")
        assertNotNull(prose.error)
        assertNull(prose.code)

        var called = false
        val blank = backend { _, _ -> called = true; Result.success(file) }.assist(file, "   ")
        assertNotNull(blank.error)
        assertFalse(called, "an empty request spends nothing")
    }
}
