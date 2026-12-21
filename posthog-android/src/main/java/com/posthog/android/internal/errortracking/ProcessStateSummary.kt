package com.posthog.android.internal.errortracking

import java.security.MessageDigest

/**
 * What a process stores in its own exit record through
 * `ActivityManager.setProcessStateSummary`, so a later launch can attribute a
 * crash or kill of that process to the session it happened in.
 *
 * Only opaque values go here: the distinct id can hold personal data and the
 * OS keeps exit records outside the SDK's storage, so it is resolved from
 * [SessionIdentityStore] instead. Exit records belong to the app, not to a
 * PostHog project, so the summary carries a hash of the project token.
 */
internal data class ProcessStateSummary(
    val projectHash: String,
    val sessionId: String,
) {
    fun encode(): ByteArray = "$VERSION$SEPARATOR$projectHash$SEPARATOR$sessionId".toByteArray(Charsets.UTF_8)

    companion object {
        private const val VERSION = "3"
        private const val SEPARATOR = '\n'
        private const val PROJECT_HASH_BYTES = 4

        fun projectHash(projectToken: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(projectToken.toByteArray(Charsets.UTF_8))
            return digest.take(PROJECT_HASH_BYTES).joinToString("") { "%02x".format(it) }
        }

        fun decode(bytes: ByteArray?): ProcessStateSummary? {
            if (bytes == null || bytes.isEmpty()) {
                return null
            }
            val parts = String(bytes, Charsets.UTF_8).split(SEPARATOR)
            if (parts.size != 3 || parts[0] != VERSION || parts[2].isEmpty()) {
                return null
            }
            return ProcessStateSummary(projectHash = parts[1], sessionId = parts[2])
        }
    }
}
