package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.settings.AgentDef
import com.cnsharp.yolo.settings.AgentExtenderSettings
import com.cnsharp.yolo.settings.AgentRegistry
import com.cnsharp.yolo.settings.CustomTool
import com.cnsharp.yolo.settings.InstalledAgents
import com.cnsharp.yolo.util.WelcomeProject
import com.cnsharp.yolo.util.baseName
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.Project
import org.jetbrains.plugins.terminal.ui.OpenPredefinedTerminalActionProvider

/**
 * Feeds the Terminal tool window's new-tab dropdown (⌄) with one entry per installed AI agent CLI,
 * via the public `openPredefinedTerminalProvider` EP — the same extension point JetBrains' own
 * "New SSH Session…" action uses; nothing here touches @ApiStatus.Internal APIs.
 *
 * The list is rebuilt on every menu open and filtered against the shared install cache
 * ([InstalledAgents]), so a newly (un)installed agent shows up (or disappears) without a restart.
 * On a cold start with an empty cache it also kicks the same background rescan the YOLO panel uses;
 * concurrent callers are coalesced into one probe, so the two views share one scan and one event.
 * On IDEs whose popups support inline buttons (2024.1+) every entry carries Y/R toggle icons in a
 * fixed order, with transparent placeholders for flags an agent lacks so the two columns line up.
 * State is per agent (keyed by lower-cased command) and separate from the YOLO panel header's toggles.
 */
class YoloAgentTerminalProvider : OpenPredefinedTerminalActionProvider {
    override fun listOpenPredefinedTerminalActions(project: Project): List<AnAction> {
        // Welcome screen (a real Project in 2026.x) / no real project: nothing to launch into, and the
        // entries are project-scoped. The startup scan still runs from the app-level lifecycle listener
        // (see YoloAppLifecycleListener), so the cache is ready by the time a real project opens.
        if (WelcomeProject.isWelcome(project)) return emptyList()

        val state = AgentExtenderSettings.getInstance().state
        val installed = InstalledAgents.installed()
        if (installed.isEmpty()) {
            // Cold start: nothing to render yet. Join/kick the shared rescan instead of waiting for
            // the startup scan to finish — concurrent callers (e.g. the panel rebuilding) are coalesced
            // into one probe. This menu still renders empty (the snapshot above is taken first); the
            // next open reads the refreshed cache. An already-open menu cannot be redrawn from here
            // because this provider is called on demand and has no live UI to update.
            InstalledAgents.rescan(emptyList()) { }
        }
        // Same precedence as the panel's rows: a user-defined rule (keyed by executable name) wins,
        // then the registry default for the command, then for the agent id.
        val skipRules = state.permissionRules.associateBy({ baseName(it.agentId).lowercase() }, { it.flag })
        val resumeRules = state.resumeRules.associateBy({ baseName(it.agentId).lowercase() }, { it.flag })
        return terminalAgentEntries(
            catalog = AgentRegistry.agents,
            custom = state.customTools,
            baseArgsMap = state.agentBaseArgs,
            installed = installed,
            skipFlagFor = { cmd, id ->
                skipRules[baseName(cmd).lowercase()].orEmpty()
                    .ifBlank { AgentRegistry.skipFlagFor(baseName(cmd)).ifBlank { AgentRegistry.skipFlagFor(id) } }
            },
            resumeFlagFor = { cmd, id ->
                resumeRules[baseName(cmd).lowercase()].orEmpty()
                    .ifBlank { AgentRegistry.resumeFlagFor(baseName(cmd)).ifBlank { AgentRegistry.resumeFlagFor(id) } }
            },
        ).map { OpenAgentAction(it) }
    }
}

/** One dropdown entry: enough to render the menu item and to build the launch command line. */
internal data class TerminalAgentEntry(
    val id: String,
    val displayName: String,
    val command: String,
    val baseArgs: String,
    val iconPath: String,
    val skipFlag: String = "",
    val resumeFlag: String = "",
) {
    /** Whether the Y toggle affects this agent at all: a CLI flag and/or an env-based bypass (e.g. goose). */
    val supportsSkip: Boolean
        get() = skipFlag.isNotBlank() || AgentRegistry.skipEnvFor(baseName(command)) != null
}

/**
 * Pure merge/filter of catalog agents + user custom tools against the installed set (lower-cased
 * commands). Mirrors the panel's row merge: a custom tool duplicating a catalog command overrides
 * display name / base args / icon, and custom tools alone contribute their own entries. Only
 * installed commands are returned — an empty cache yields no entries rather than a full menu of
 * agents that may not run. [skipFlagFor] / [resumeFlagFor] resolve an entry's permission flags.
 */
internal fun terminalAgentEntries(
    catalog: List<AgentDef>,
    custom: List<CustomTool>,
    baseArgsMap: Map<String, String>,
    installed: Set<String>,
    skipFlagFor: (String, String) -> String = { cmd, id ->
        AgentRegistry.skipFlagFor(baseName(cmd)).ifBlank { AgentRegistry.skipFlagFor(id) }
    },
    resumeFlagFor: (String, String) -> String = { cmd, id ->
        AgentRegistry.resumeFlagFor(baseName(cmd)).ifBlank { AgentRegistry.resumeFlagFor(id) }
    },
): List<TerminalAgentEntry> {
    if (installed.isEmpty()) return emptyList()
    val customByCommand = custom.filter { it.command.isNotBlank() }
        .associateBy { it.command.trim().lowercase() }
    val catalogCommands = catalog.map { it.command.trim().lowercase() }.toSet()

    val entries = ArrayList<TerminalAgentEntry>(catalog.size + custom.size)
    for (def in catalog) {
        val command = def.command.trim()
        if (command.isEmpty()) continue
        val match = customByCommand[command.lowercase()]
        entries += TerminalAgentEntry(
            id = def.id,
            displayName = match?.displayName?.takeIf { it.isNotBlank() } ?: def.displayName,
            command = command,
            baseArgs = match?.baseArgs?.takeIf { it.isNotBlank() } ?: baseArgsMap[def.id.lowercase()].orEmpty(),
            iconPath = match?.iconPath.orEmpty(),
            skipFlag = skipFlagFor(command, def.id),
            resumeFlag = resumeFlagFor(command, def.id),
        )
    }
    for (tool in custom) {
        val command = tool.command.trim()
        if (command.isEmpty() || command.lowercase() in catalogCommands) continue
        entries += TerminalAgentEntry(
            id = tool.id.ifBlank { command },
            displayName = tool.displayName.takeIf { it.isNotBlank() } ?: command,
            command = command,
            baseArgs = tool.baseArgs,
            iconPath = tool.iconPath,
            skipFlag = skipFlagFor(command, tool.id),
            resumeFlag = resumeFlagFor(command, tool.id),
        )
    }
    return entries
        .filter { it.command.lowercase() in installed }
        .distinctBy { it.command.lowercase() }
        .sortedBy { it.displayName.lowercase() }
}

private class OpenAgentAction(private val entry: TerminalAgentEntry) : AnAction() {

    /** Both Y/R slots are always present (transparent placeholder when unsupported) so the columns
     *  align across every row. State is per-agent, independent of the panel's toggles. */
    private val inlineActions: List<AnAction> = if (InlineActionKeys.INLINE_ACTIONS == null) emptyList()
    else listOf(
        TerminalSkipPermissionsAction(entry.command.lowercase(), entry.supportsSkip),
        TerminalResumeAction(entry.command.lowercase(), entry.resumeFlag.isNotBlank()),
    )

    init {
        templatePresentation.text = entry.displayName
        templatePresentation.icon = AgentIcons.forAgent(entry.id, entry.iconPath)
    }

    override fun update(e: AnActionEvent) {
        val key = InlineActionKeys.INLINE_ACTIONS ?: return
        if (inlineActions.isNotEmpty()) e.presentation.putClientProperty(key, inlineActions)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        YoloAgentTerminalLauncher.launch(project, entry)
    }
}
