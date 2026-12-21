package com.posthog.android.internal.errortracking

import android.annotation.SuppressLint
import android.content.Context
import org.json.JSONObject

/**
 * Maps recent session ids to the distinct id they were captured under, so an
 * exit record that only carries a session id can be attributed to its user.
 *
 * Kept in its own private preferences file, per project token, and bounded to
 * the most recent sessions. Separate from the scanner's watermarks so a write
 * here can never overwrite them.
 */
internal class SessionIdentityStore(context: Context, projectToken: String) {
    private val preferences = context.getSharedPreferences("posthog-exit-identity", Context.MODE_PRIVATE)
    private val key = "$KEY_PREFIX$projectToken"

    // commit() rather than apply(): the process can die right after the summary that points here is published
    @SuppressLint("ApplySharedPref")
    fun record(
        sessionId: String,
        distinctId: String,
    ) {
        synchronized(lock) {
            val entries = read()
            entries.remove(sessionId)
            entries[sessionId] = distinctId
            while (entries.size > MAX_SESSIONS) {
                entries.remove(entries.keys.first())
            }
            val json = JSONObject()
            entries.forEach { (session, distinct) -> json.put(session, distinct) }
            check(preferences.edit().putString(key, json.toString()).commit()) { "the exit identity could not be written" }
        }
    }

    fun distinctIdFor(sessionId: String): String? =
        synchronized(lock) {
            read()[sessionId]
        }

    // insertion order is recency order, oldest first
    private fun read(): LinkedHashMap<String, String> {
        val entries = LinkedHashMap<String, String>()
        val json = preferences.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return entries
        json.keys().forEach { session -> json.optString(session).takeIf { it.isNotEmpty() }?.let { entries[session] = it } }
        return entries
    }

    private companion object {
        private const val KEY_PREFIX = "sessionIdentities:"

        // well above the few exit records the OS keeps per app
        private const val MAX_SESSIONS = 32
        private val lock = Any()
    }
}
