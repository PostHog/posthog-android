package com.posthog.android.internal.errortracking

import android.annotation.SuppressLint
import android.content.Context
import org.json.JSONObject

/**
 * Maps recent session ids to the distinct id they were captured under, so an
 * exit record that only carries a session id can be attributed to its user.
 * Also keeps the session's last memory warning, sent with a low memory kill.
 *
 * Kept in its own private preferences file, per project token, and bounded to
 * the most recent sessions. Separate from the scanner's watermarks so a write
 * here can never overwrite them.
 */
internal class SessionIdentityStore(context: Context, projectToken: String) {
    private val preferences = context.getSharedPreferences("posthog-exit-identity", Context.MODE_PRIVATE)
    private val key = "$KEY_PREFIX$projectToken"
    private val memoryKey = "$MEMORY_KEY_PREFIX$projectToken"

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

    // An exit record still naming [sessionId] then resolves to no user, so it is dropped, not misattributed.
    @SuppressLint("ApplySharedPref")
    fun forget(sessionId: String) {
        synchronized(lock) {
            val entries = read()
            if (entries.remove(sessionId) == null) {
                return
            }
            val json = JSONObject()
            entries.forEach { (session, distinct) -> json.put(session, distinct) }
            preferences.edit().putString(key, json.toString()).commit()
        }
    }

    fun distinctIdFor(sessionId: String): String? =
        synchronized(lock) {
            read()[sessionId]
        }

    // apply(): losing the last warning to a sudden kill only loses context, not attribution
    fun recordMemory(
        sessionId: String,
        memory: Map<String, Any>,
    ) {
        synchronized(lock) {
            val json = JSONObject()
            memory.forEach { (name, value) -> json.put(name, value) }
            val all = readMemory()
            all.remove(sessionId)
            all[sessionId] = json
            while (all.size > MAX_SESSIONS) {
                all.remove(all.keys.first())
            }
            val out = JSONObject()
            all.forEach { (session, value) -> out.put(session, value) }
            preferences.edit().putString(memoryKey, out.toString()).apply()
        }
    }

    fun memoryFor(sessionId: String): Map<String, Any>? =
        synchronized(lock) {
            val json = readMemory()[sessionId] ?: return null
            json.keys().asSequence().associateWith { json.get(it) }
        }

    private fun readMemory(): LinkedHashMap<String, JSONObject> {
        val entries = LinkedHashMap<String, JSONObject>()
        val json = preferences.getString(memoryKey, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return entries
        json.keys().forEach { session -> json.optJSONObject(session)?.let { entries[session] = it } }
        return entries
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
        private const val MEMORY_KEY_PREFIX = "sessionMemory:"

        // well above the few exit records the OS keeps per app
        private const val MAX_SESSIONS = 32
        private val lock = Any()
    }
}
