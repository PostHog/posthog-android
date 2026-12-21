package com.posthog.android.internal.errortracking

import java.security.MessageDigest

/**
 * The identity a process stores in its own exit record through
 * `ActivityManager.setProcessStateSummary`, so a later launch can attribute a
 * crash or kill of that process to the session and user it happened in.
 *
 * Exit records belong to the app, not to a PostHog project, so the summary
 * carries a hash of the project token and is only used by the same project.
 *
 * The OS caps the summary at 128 bytes. The header and session id take about
 * 50 and the rest holds as much of the distinct id as fits; a truncated
 * distinct id is dropped rather than sent as a different user.
 */
internal data class ProcessStateSummary(
    val projectHash: String,
    val sessionId: String?,
    val distinctId: String?,
) {
    fun encode(): ByteArray {
        val prefix = "$VERSION$SEPARATOR$projectHash$SEPARATOR${sessionId.orEmpty()}$SEPARATOR".toByteArray(Charsets.UTF_8)
        val distinct = distinctId.orEmpty().toByteArray(Charsets.UTF_8)
        return if (prefix.size + distinct.size <= MAX_BYTES) prefix + distinct else prefix
    }

    companion object {
        // ActivityManager.setProcessStateSummary rejects anything larger
        const val MAX_BYTES = 128
        private const val VERSION = "2"
        private const val SEPARATOR = '\n'
        private const val PROJECT_HASH_LENGTH = 8

        fun projectHash(projectToken: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(projectToken.toByteArray(Charsets.UTF_8))
            return digest.take(PROJECT_HASH_LENGTH / 2).joinToString("") { "%02x".format(it) }
        }

        fun decode(bytes: ByteArray?): ProcessStateSummary? {
            if (bytes == null || bytes.isEmpty()) {
                return null
            }
            val parts = String(bytes, Charsets.UTF_8).split(SEPARATOR, limit = 4)
            if (parts.size != 4 || parts[0] != VERSION) {
                return null
            }
            return ProcessStateSummary(
                projectHash = parts[1],
                sessionId = parts[2].takeIf { it.isNotEmpty() },
                distinctId = parts[3].takeIf { it.isNotEmpty() },
            )
        }
    }
}
