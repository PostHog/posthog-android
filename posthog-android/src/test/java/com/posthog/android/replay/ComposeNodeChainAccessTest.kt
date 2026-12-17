package com.posthog.android.replay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

// The Compose version on the test classpath has only one of these names, so fakes stand in for the others.
@Suppress("ktlint:standard:function-naming", "unused")
internal class ComposeNodeChainAccessTest {
    private class ReleaseNode {
        fun `getChild$ui_release`(): ReleaseNode = this
    }

    private class ReleaseChain {
        fun `getHead$ui_release`() = ReleaseNode()
    }

    private class ReleaseLayout {
        fun `getNodes$ui_release`() = ReleaseChain()
    }

    private class MavenNode {
        fun `getChild$androidx_compose_ui_ui`(): MavenNode = this
    }

    private class MavenChain {
        fun `getHead$androidx_compose_ui_ui`() = MavenNode()
    }

    private class MavenLayout {
        fun `getNodes$androidx_compose_ui_ui`() = MavenChain()
    }

    private class LayoutWithoutNodes {
        fun getNodesInfo() = Unit
    }

    private class LayoutWithoutHead {
        fun `getNodes$ui`() = Unit
    }

    // An annotated property also compiles to a static getChild$annotations().
    private class NodeWithAnnotatedChild {
        @Deprecated("")
        val child: Any? = null
    }

    private class ChainWithAnnotatedChild {
        fun `getHead$ui`() = NodeWithAnnotatedChild()
    }

    private class LayoutWithAnnotatedChild {
        fun `getNodes$ui`() = ChainWithAnnotatedChild()
    }

    private fun Class<*>.accessorNames() = assertNotNull(findNodeChainAccess()).run { listOf(nodes.name, head.name, child.name) }

    @Test
    fun `finds the accessors of Compose before 1_10`() {
        assertEquals(
            listOf("getNodes\$ui_release", "getHead\$ui_release", "getChild\$ui_release"),
            ReleaseLayout::class.java.accessorNames(),
        )
    }

    @Test
    fun `finds the accessors of Compose 1_13`() {
        val suffix = "\$androidx_compose_ui_ui"
        assertEquals(
            listOf("getNodes$suffix", "getHead$suffix", "getChild$suffix"),
            MavenLayout::class.java.accessorNames(),
        )
    }

    @Test
    fun `throws when an accessor is missing`() {
        assertFailsWith<NoSuchMethodException> { LayoutWithoutNodes::class.java.findNodeChainAccess() }
        assertFailsWith<NoSuchMethodException> { LayoutWithoutHead::class.java.findNodeChainAccess() }
    }

    @Test
    fun `ignores the static method of an annotated property`() {
        assertFailsWith<NoSuchMethodException> { LayoutWithAnnotatedChild::class.java.findNodeChainAccess() }
    }
}
