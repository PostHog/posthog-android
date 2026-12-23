package com.posthog.server.internal

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class ReportedExceptionsTest {
    private class EqualException : RuntimeException() {
        override fun equals(other: Any?): Boolean = other is EqualException

        override fun hashCode(): Int = 1
    }

    @Test
    fun `tells exceptions apart by identity`() {
        val exceptions = ReportedExceptions()
        val first = EqualException()
        exceptions.add(first)

        assertFalse(exceptions.remove(EqualException()))
        assertTrue(exceptions.remove(first))
    }

    @Test
    fun `forgets the oldest exception when it is full`() {
        val exceptions = ReportedExceptions(capacity = 2)
        val thrown = List(3) { RuntimeException("number $it") }
        thrown.forEach(exceptions::add)

        assertFalse(exceptions.remove(thrown[0]))
        assertTrue(exceptions.remove(thrown[1]))
        assertTrue(exceptions.remove(thrown[2]))
    }
}
