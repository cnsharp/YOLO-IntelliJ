package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.panel.AgentRow
import com.intellij.openapi.project.Project
import javax.swing.JComponent

/**
 * Engine-independent description of one agent launch. Built by the panel (which owns the agent
 * registry, skip/resume flags and provider injection) and handed to whichever terminal engine the
 * factory selects.
 */
internal data class AgentLaunchRequest(
    val project: Project,
    /** Shell argv, e.g. `["zsh", "-lic", "claude --dangerously-skip-permissions"]`. */
    val command: List<String>,
    val env: Map<String, String>,
    val workingDirectory: String,
    val row: AgentRow
)

/** A terminal engine capable of running an agent. */
internal interface AgentTerminalLauncher {
    fun launch(request: AgentLaunchRequest)
}

/**
 * Both engines render inside the YOLO panel, so each hands its finished Swing component back here to
 * be attached as a tab. [onJediTermSession] also carries the JediTerm widget (needed for HiDPI
 * reinitialisation and Ctrl+C targeting) and its PTY process; [onReworkedSession] carries the
 * Reworked Terminal's view component plus a callback that closes the underlying tab.
 */
internal interface TerminalLauncherHost {
    fun onJediTermSession(widget: YoloJediTermWidget, process: Process, row: AgentRow)
    fun onReworkedSession(
        component: JComponent,
        focusable: JComponent?,
        sendText: (String) -> Unit,
        close: () -> Unit,
        row: AgentRow
    )
}

/**
 * Chooses the terminal engine for the current IDE.
 *
 * From 2026.3 (build 263) IDEA's Reworked Terminal runs on libghostty-vt, which speaks the modern
 * protocols CLI agents rely on (Kitty keyboard protocol, theme queries, ~50 control sequences
 * JediTerm misreads). We embed that view inside our own panel via its public `getComponent()`. Keep
 * the in-panel JediTerm widget as the always-available fallback for older IDEs and for any failure
 * of the reflective libghostty call — so a launch never escapes to IDEA's Terminal tool window.
 */
internal object AgentTerminalLauncherFactory {

    fun create(host: TerminalLauncherHost): AgentTerminalLauncher {
        val fallback = JediTermTerminalLauncher(host)
        val ghostty = LibGhosttyTerminalLauncher(fallback, host)
        return if (ghostty.isAvailable()) ghostty else fallback
    }
}
