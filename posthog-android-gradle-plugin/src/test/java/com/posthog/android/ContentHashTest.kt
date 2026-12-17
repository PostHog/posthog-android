package com.posthog.android

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

internal class ContentHashTest {
    @get:Rule
    val directory = TemporaryFolder()

    private fun mapping(
        name: String,
        l8Section: String,
    ) = directory.newFile(name).apply {
        writeText(
            """
            # compiler: R8
            # pg_map_hash: SHA-256 ff985edf5828f258b1d8343fb28d3a311f042441e8a68ce189f3cca92a7b6005
            com.posthog.test.Placeholder -> a.a:

            # L8 Desugaring Mapping
            $l8Section
            """.trimIndent(),
        )
    }

    @Test
    fun `mappings that differ only in the desugared library get different hashes`() {
        val first = mapping("first.txt", "j$.time.LocalDate -> j$.time.a:")
        val second = mapping("second.txt", "j$.time.LocalDate -> j$.time.b:")

        assertNotEquals(first.contentHash(), second.contentHash())
    }

    @Test
    fun `identical mappings get the same hash`() {
        val first = mapping("first.txt", "j$.time.LocalDate -> j$.time.a:")
        val second = mapping("second.txt", "j$.time.LocalDate -> j$.time.a:")

        assertEquals(first.contentHash(), second.contentHash())
    }
}
