package dev.ide.jvm

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A reflective call the platform refuses because a value has the wrong type is the bridge's own marshalling
 * mismatch, not something the called method threw. It keeps its type (an interpreted `catch` still sees an
 * `IllegalArgumentException`) but names the call and the values, which the platform's message alone does not:
 * 3.58.1's most frequent crash reached Play as a bare `IllegalArgumentException` from `Method.invoke`.
 */
class ReflectiveBridgeMismatchTest {

    @Test
    fun aRefusedCallNamesTheMethodAndTheArgumentTypes() {
        val e = assertFailsWith<IllegalArgumentException> {
            ReflectiveBridge().invokeVirtual(
                StringBuilder(), "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", listOf(42),
            )
        }
        val message = e.message.orEmpty()
        assertTrue("java.lang.StringBuilder.append" in message, "the call is named: $message")
        assertTrue("java.lang.Integer" in message, "with the value that did not fit: $message")
    }
}
