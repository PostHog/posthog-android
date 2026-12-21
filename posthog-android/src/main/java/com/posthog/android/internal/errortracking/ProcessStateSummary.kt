package com.posthog.android.internal.errortracking

/**
 * The identity a process stores in its own exit record through
 * `ActivityManager.setProcessStateSummary`, so a later launch can attribute a
 * crash or kill of that process to the session and user it happened in.
 *
 * The OS caps the summary at 128 bytes. A session id takes 36 and the rest
 * holds as much of the distinct id as fits; a truncated distinct id is dropped
 * rather than sent as a different user.
 */
internal data class ProcessStateSummary(
    val sessionId: String?,
    val distinctId: String?,
) {
    fun encode(): ByteArray {
        val session = sessionId.orEmpty()
        val prefix = "$VERSION$SEPARATOR$session$SEPARATOR".toByteArray(Charsets.UTF_8)
        val distinct = distinctId.orEmpty().toByteArray(Charsets.UTF_8)
        val fitsDistinct = prefix.size + distinct.size <= MAX_BYTES
        return if (fitsDistinct) prefix + distinct else prefix
    }

    companion object {
        // ActivityManager.setProcessStateSummary rejects anything larger
        const val MAX_BYTES = 128
        private const val VERSION = "1"
        private const val SEPARATOR = '\n'

        fun decode(bytes: ByteArray?): ProcessStateSummary? {
            if (bytes == null || bytes.isEmpty()) {
                return null
            }
            val parts = String(bytes, Charsets.UTF_8).split(SEPARATOR, limit = 3)
            if (parts.size != 3 || parts[0] != VERSION) {
                return null
            }
            return ProcessStateSummary(
                sessionId = parts[1].takeIf { it.isNotEmpty() },
                distinctId = parts[2].takeIf { it.isNotEmpty() },
            )
        }
    }
}
