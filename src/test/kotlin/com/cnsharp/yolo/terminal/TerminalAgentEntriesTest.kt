package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.settings.AgentDef
import com.cnsharp.yolo.settings.CustomTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises [terminalAgentEntries] — the pure merge/filter behind the Terminal dropdown provider —
 * so the menu composition (installed gating, custom-tool override, ordering) is verified offline,
 * without a live project or IDE services.
 */
class TerminalAgentEntriesTest {

    private fun def(id: String, name: String, command: String) =
        AgentDef(id = id, displayName = name, command = command)

    private fun tool(id: String, name: String, command: String, baseArgs: String = "", iconPath: String = "") =
        CustomTool(id = id, displayName = name, command = command, baseArgs = baseArgs, iconPath = iconPath)

    @Test
    fun testOnlyInstalledAgentsListed() {
        val entries = terminalAgentEntries(
            catalog = listOf(def("claude", "Claude Code", "claude"), def("codex", "Codex", "codex")),
            custom = emptyList(),
            baseArgsMap = emptyMap(),
            installed = setOf("codex"),
        )
        assertEquals(listOf("codex"), entries.map { it.id })
    }

    @Test
    fun testEmptyInstalledCacheYieldsNoEntries() {
        // The dropdown is strictly install-gated: before the first detection completes, nothing is
        // offered rather than a menu of commands that may not run.
        val entries = terminalAgentEntries(
            catalog = listOf(def("claude", "Claude Code", "claude")),
            custom = emptyList(),
            baseArgsMap = emptyMap(),
            installed = emptySet(),
        )
        assertTrue(entries.isEmpty())
    }

    @Test
    fun testCustomToolListedAndNameFallsBackToCommand() {
        val entries = terminalAgentEntries(
            catalog = emptyList(),
            custom = listOf(tool("my", "", "myagent")),
            baseArgsMap = emptyMap(),
            installed = setOf("myagent"),
        )
        assertEquals(1, entries.size)
        assertEquals("myagent", entries[0].displayName)
        assertEquals("", entries[0].iconPath)
    }

    @Test
    fun toolOverridingCatalogProducesSingleEntry() {
        // A custom tool mirroring a catalog command must override display name / base args / icon and
        // must NOT show a second dropdown entry for the same command.
        val entries = terminalAgentEntries(
            catalog = listOf(def("claude", "Claude Code", "claude")),
            custom = listOf(tool("claude-custom", "My Claude", "claude", "--verbose", "/icons/x.png")),
            baseArgsMap = emptyMap(),
            installed = setOf("claude"),
        )
        assertEquals(1, entries.size)
        assertEquals("My Claude", entries[0].displayName)
        assertEquals("--verbose", entries[0].baseArgs)
        assertEquals("/icons/x.png", entries[0].iconPath)
    }

    @Test
    fun testCatalogBaseArgsAppliedById() {
        val entries = terminalAgentEntries(
            catalog = listOf(def("claude", "Claude Code", "claude")),
            custom = emptyList(),
            baseArgsMap = mapOf("claude" to "--model opus"),
            installed = setOf("claude"),
        )
        assertEquals("--model opus", entries.single().baseArgs)
    }

    @Test
    fun testSortedByDisplayName() {
        val entries = terminalAgentEntries(
            catalog = listOf(def("zeta", "Zeta", "zeta"), def("alpha", "alpha", "alpha")),
            custom = emptyList(),
            baseArgsMap = emptyMap(),
            installed = setOf("zeta", "alpha"),
        )
        assertEquals(listOf("alpha", "Zeta"), entries.map { it.displayName })
    }

    @Test
    fun testFlagsResolvedViaInjectedResolvers() {
        // The provider injects settings-aware resolvers (user rules first, then registry defaults);
        // whatever they return must land on the entry — that is what drives the Y/R inline buttons.
        val entries = terminalAgentEntries(
            catalog = listOf(def("claude", "Claude Code", "claude")),
            custom = emptyList(),
            baseArgsMap = emptyMap(),
            installed = setOf("claude"),
            skipFlagFor = { cmd, id -> if (cmd == "claude" && id == "claude") "--dangerously-skip-permissions" else "" },
            resumeFlagFor = { _, id -> if (id == "claude") "--continue" else "" },
        )
        val entry = entries.single()
        assertEquals("--dangerously-skip-permissions", entry.skipFlag)
        assertEquals("--continue", entry.resumeFlag)
        assertTrue(entry.supportsSkip)
    }

    @Test
    fun testStandaloneCustomToolFlagsResolvedWithItsIdentity() {
        val seen = mutableListOf<Pair<String, String>>()
        val entries = terminalAgentEntries(
            catalog = emptyList(),
            custom = listOf(tool("my", "My Agent", "myagent")),
            baseArgsMap = emptyMap(),
            installed = setOf("myagent"),
            skipFlagFor = { cmd, id -> seen += cmd to id; "-y" },
            resumeFlagFor = { _, _ -> "" },
        )
        val entry = entries.single()
        assertEquals("-y", entry.skipFlag)
        assertEquals("", entry.resumeFlag)
        assertEquals(listOf("myagent" to "my"), seen)
    }

    @Test
    fun testMergedOverrideKeepsCatalogIdentityForFlags() {
        // A custom tool overriding a catalog command renames/re-flags the entry visually but the
        // permission flags still resolve against the catalog agent's identity (command + id).
        val entries = terminalAgentEntries(
            catalog = listOf(def("claude", "Claude Code", "claude")),
            custom = listOf(tool("claude-custom", "My Claude", "claude")),
            baseArgsMap = emptyMap(),
            installed = setOf("claude"),
            skipFlagFor = { cmd, id -> "$cmd|$id" },
            resumeFlagFor = { _, _ -> "" },
        )
        assertEquals("claude|claude", entries.single().skipFlag)
    }

    @Test
    fun testFlagsDefaultToBlankForUnknownAgents() {
        val entries = terminalAgentEntries(
            catalog = listOf(def("zzz", "Zzz", "zzz-agent")),
            custom = emptyList(),
            baseArgsMap = emptyMap(),
            installed = setOf("zzz-agent"),
        )
        val entry = entries.single()
        assertEquals("", entry.skipFlag)
        assertEquals("", entry.resumeFlag)
        assertTrue(!entry.supportsSkip)
    }
}
