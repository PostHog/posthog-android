package com.posthog.server.internal

import java.lang.ref.WeakReference

/**
 * The exceptions that were captured lately, on any thread, and can still reach an integration. They are
 * compared by identity, held weakly, and capped, because most of them never do.
 */
internal class ReportedExceptions(private val capacity: Int = 256) {
    private val exceptions = ArrayDeque<WeakReference<Throwable>>()

    @Synchronized
    fun add(exception: Throwable) {
        exceptions.removeAll { it.get() == null || it.get() === exception }
        if (exceptions.size >= capacity) {
            exceptions.removeFirst()
        }
        exceptions.addLast(WeakReference(exception))
    }

    /** Whether [exception] was there. */
    @Synchronized
    fun remove(exception: Throwable): Boolean = exceptions.removeAll { it.get() === exception }

    @Synchronized
    fun clear() {
        exceptions.clear()
    }
}
