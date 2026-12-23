package com.posthog.android.internal.errortracking

import android.annotation.SuppressLint
import android.content.Context
import org.json.JSONObject

/**
 * The user, and session if one was active, of a run of the app, and whether its events had person
 * processing on.
 */
internal data class RunIdentity(
    val distinctId: String,
    val sessionId: String?,
    val personProcessing: Boolean? = null,
)

/**
 * Maps recent run ids to the identity they last had, so an exit record that only
 * carries a run id can be attributed to its user and, if one was active, session.
 * Also keeps the run's last memory warning, sent with a low memory kill.
 *
 * Keyed by run rather than session, so a run whose session ended (after 30
 * minutes in the background, say) still resolves to its user.
 *
 * Kept in its own private preferences file, per project token, and bounded to
 * the most recent runs. Separate from the scanner's watermarks so a write here
 * can never overwrite them.
 */
internal class RunIdentityStore(context: Context, projectToken: String) {
    private val preferences = context.getSharedPreferences("posthog-exit-identity", Context.MODE_PRIVATE)
    private val identityKey = "$IDENTITY_KEY_PREFIX$projectToken"
    private val memoryKey = "$MEMORY_KEY_PREFIX$projectToken"

    // commit() rather than apply(): the process can die right after the identity changes
    @SuppressLint("ApplySharedPref")
    fun record(
        runId: String,
        identity: RunIdentity,
    ) {
        synchronized(lock) {
            val all = readObjects(identityKey)
            all.remove(runId)
            all[runId] =
                JSONObject().apply {
                    put(DISTINCT_ID, identity.distinctId)
                    identity.sessionId?.let { put(SESSION_ID, it) }
                    identity.personProcessing?.let { put(PERSON_PROCESSING, it) }
                }
            check(write(identityKey, all, commit = true)) { "the run identity could not be written" }
        }
    }

    // An exit record of [runId] then resolves to no user, so it is dropped, not misattributed. Throws if the
    // removal can't be written, so the caller can fall back to clearing the summary itself.
    @SuppressLint("ApplySharedPref")
    fun forget(runId: String) {
        synchronized(lock) {
            val identities = readObjects(identityKey)
            if (identities.remove(runId) != null) {
                check(write(identityKey, identities, commit = true)) { "the run identity could not be removed" }
            }
            val memory = readObjects(memoryKey)
            if (memory.remove(runId) != null) {
                write(memoryKey, memory, commit = false)
            }
        }
    }

    // Every run's identity and memory for this project, when nothing will report their exits.
    @SuppressLint("ApplySharedPref")
    fun clear() {
        synchronized(lock) {
            preferences.edit().remove(identityKey).remove(memoryKey).commit()
        }
    }

    fun identityFor(runId: String): RunIdentity? =
        synchronized(lock) {
            val json = readObjects(identityKey)[runId] ?: return null
            val distinctId = json.optString(DISTINCT_ID).takeIf { it.isNotEmpty() } ?: return null
            RunIdentity(
                distinctId,
                json.optString(SESSION_ID).takeIf { it.isNotEmpty() },
                if (json.has(PERSON_PROCESSING)) json.optBoolean(PERSON_PROCESSING) else null,
            )
        }

    // apply(): losing the last warning to a sudden kill only loses context, not attribution
    fun recordMemory(
        runId: String,
        memory: Map<String, Any>,
    ) {
        synchronized(lock) {
            val all = readObjects(memoryKey)
            all.remove(runId)
            all[runId] = JSONObject().apply { memory.forEach { (name, value) -> put(name, value) } }
            write(memoryKey, all, commit = false)
        }
    }

    fun memoryFor(runId: String): Map<String, Any>? =
        synchronized(lock) {
            val json = readObjects(memoryKey)[runId] ?: return null
            json.keys().asSequence().associateWith { json.get(it) }
        }

    // insertion order is recency order, oldest first
    private fun readObjects(key: String): LinkedHashMap<String, JSONObject> {
        val entries = LinkedHashMap<String, JSONObject>()
        val json = preferences.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return entries
        json.keys().forEach { run -> json.optJSONObject(run)?.let { entries[run] = it } }
        return entries
    }

    @SuppressLint("ApplySharedPref")
    private fun write(
        key: String,
        entries: LinkedHashMap<String, JSONObject>,
        commit: Boolean,
    ): Boolean {
        while (entries.size > MAX_RUNS) {
            entries.remove(entries.keys.first())
        }
        val out = JSONObject()
        entries.forEach { (run, value) -> out.put(run, value) }
        val editor = preferences.edit().putString(key, out.toString())
        return if (commit) editor.commit() else editor.apply().let { true }
    }

    private companion object {
        private const val IDENTITY_KEY_PREFIX = "runIdentities:"
        private const val MEMORY_KEY_PREFIX = "runMemory:"
        private const val DISTINCT_ID = "distinct_id"
        private const val SESSION_ID = "session_id"
        private const val PERSON_PROCESSING = "person_processing"

        // well above the few exit records the OS keeps per app
        private const val MAX_RUNS = 32
        private val lock = Any()
    }
}
