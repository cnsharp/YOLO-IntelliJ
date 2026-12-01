package com.cnsharp.yolo.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises [YoloConsoleFilter.applyFilter] — the adapter that feeds the JediTerm link filters into
 * the platform console pipeline (used by the Reworked Terminal on 263+).
 *
 * The focus is the offset mapping contract consoles rely on: `applyFilter(text, entireLength)` may
 * receive a multi-line output chunk whose absolute start is `entireLength - text.length`, and every
 * returned [com.intellij.execution.filters.Filter.ResultItem] must carry absolute document offsets.
 * A fixed [YoloProjectTypes.Snapshot] is injected so type/member gating is deterministic and the
 * test needs no live project (keeping `:test` offline, like [TypeLinkFilterTest]).
 */
class YoloConsoleFilterTest {

    private val types = YoloProjectTypes.Snapshot(simple = setOf("DrlBuilder"), files = emptySet())

    private fun filter(): YoloConsoleFilter = YoloConsoleFilter(null) { _ -> types }

    private fun spans(text: String, entireLength: Int): List<Pair<Int, Int>> =
        filter().applyFilter(text, entireLength)
            ?.resultItems
            ?.map { it.highlightStartOffset to it.highlightEndOffset }
            .orEmpty()

    @Test
    fun testSingleLineMappedToAbsoluteOffsets() {
        // entireLength is the whole console document length; offsets must be absolute.
        val text = "see DrlBuilder here"
        assertEquals(listOf((100 - text.length + 4) to (100 - text.length + 14)), spans(text, 100))
    }

    @Test
    fun testMultiLineChunkUsesChunkStartOffset() {
        // Content updates can deliver several lines at once; the chunk start is entireLength - text.length
        // and matches inside any line of the chunk must map through that base. The reference sits mid-line:
        // a capitalized word at end-of-chunk is additionally claimed by FileLinkFilter's hard-wrap bare-head
        // prediction (same overlap the JediTerm path has), which is out of scope here.
        val text = "first line\nsee DrlBuilder here"
        val start = 200 - text.length + 15
        assertEquals(listOf(start to (start + "DrlBuilder".length)), spans(text, 200))
    }

    @Test
    fun testTypeLineLinkedAcrossChunk() {
        // `TypeName:line` is one span (TypeLinkFilter's TYPE_LINE_PATTERN), mapped the same way.
        val text = "at DrlBuilder:182"
        val start = 50 - text.length + 3
        assertEquals(listOf(start to (start + "DrlBuilder:182".length)), spans(text, 50))
    }

    @Test
    fun testMemberRefLinked() {
        // `Class#member` comes from MemberLinkFilter and covers the whole reference.
        assertEquals(listOf(0 to "DrlBuilder#build".length), spans("DrlBuilder#build", "DrlBuilder#build".length))
    }

    @Test
    fun testUnknownTypeNotLinked() {
        // Noise gating still applies through the adapter: unknown capitalized words stay plain.
        assertTrue(spans("see FooBar here", 100).isEmpty())
    }

    @Test
    fun testNegativeStartReturnsNull() {
        // Defensive contract: entireLength smaller than the chunk is inconsistent — no result at all.
        assertNull(filter().applyFilter("see DrlBuilder here", 5))
    }

    @Test
    fun testEmptySnapshotLinksNoTypes() {
        // Mirrors the warm-up failure mode: with an empty type snapshot, type/member links are absent.
        val cold = YoloConsoleFilter(null) { _ ->
            YoloProjectTypes.Snapshot(emptySet(), emptySet())
        }
        assertNull(cold.applyFilter("see DrlBuilder and DrlBuilder#build here", 100))
    }

    @Test
    fun testFileHeadThenQualifiedTypeLinksOnceInConsolePipeline() {
        // Sandbox reproduction (java2drools, Reworked Terminal): a `Condition.java` line followed by a
        // qualified type must yield exactly one span for that name — no mangled reconstruction span and
        // no competing bare-head prediction (a duplicate first item wins in the console pipeline, which
        // made the visible link dead).
        val droolsTypes = YoloProjectTypes.Snapshot(simple = setOf("DroolsRuleGenerator"), files = emptySet())
        val filter = YoloConsoleFilter(null) { _ -> droolsTypes }
        filter.applyFilter("  Condition.java", 100)
        val line = "  com.cnsharp.drools.generators.DroolsRuleGenerator"
        val start = 1000 - line.length + 2
        assertEquals(
            listOf(start to (start + "com.cnsharp.drools.generators.DroolsRuleGenerator".length)),
            filter.applyFilter(line, 1000)?.resultItems?.map {
                it.highlightStartOffset to it.highlightEndOffset
            }.orEmpty()
        )
    }
}
