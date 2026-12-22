package com.posthog.android.internal.errortracking

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
internal class RunIdentityStoreTest {
    private var failCommits = false

    // A commit that reports failure and writes nothing, like a full disk.
    private val context =
        object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getSharedPreferences(
                name: String?,
                mode: Int,
            ): SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by real {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = real.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putString(
                                key: String?,
                                value: String?,
                            ): SharedPreferences.Editor = apply { editor.putString(key, value) }

                            override fun commit(): Boolean = if (failCommits) false else editor.commit()
                        }
                    }
                }
            }
        }

    @Test
    fun `a failed forget reports the failure instead of keeping the identity silently`() {
        val store = RunIdentityStore(context, "token")
        store.record("run", RunIdentity("user", "session"))

        failCommits = true
        assertFailsWith<IllegalStateException> { store.forget("run") }

        failCommits = false
        assertEquals(RunIdentity("user", "session"), store.identityFor("run"))
    }
}
