package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.Yolo
import com.cnsharp.yolo.settings.AgentExtenderSettings
import com.cnsharp.yolo.settings.AgentRegistry
import com.cnsharp.yolo.util.baseName
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import java.io.File

/**
 * Opens an agent CLI in a new Terminal tool window tab using only public APIs:
 *
 *  - New terminal frontend (IDEA 2026.1+, including our 2026.3 compile target): the public
 *    `TerminalToolWindowTabsManager.createTabBuilder()` route — only methods that carry no
 *    `@ApiStatus.Internal` (shellCommand / workingDirectory / tabName / requestFocus / createTab,
 *    plus envVariables for env-based bypasses). Resolved reflectively because
 *    `intellij.terminal.frontend` does not exist on older IDEs (sinceBuild 233).
 *  - Older IDEs: the classic `TerminalToolWindowManager.createLocalShellWidget` +
 *    `ShellTerminalWidget.executeCommand`, public API back then (263 marks them @Internal, but
 *    there the frontend path above is taken instead). Reflective for the same compile-compat
 *    reason — the same pattern as [LibGhosttyTerminalLauncher] for version-only classes.
 *
 * The Y(跳过权限)/R(恢复会话) toggles of the dropdown's entries apply to this launcher. Their state is
 * per agent (terminalSkipEnabledByAgent / terminalResumeEnabledByAgent, keyed by lower-cased command),
 * so one agent's Y/R never affects another's — and neither leaks into the YOLO panel header's toggles.
 * Flag/env assembly follows the panel launcher's rules, so a dropdown launch with Y/R on behaves like
 * a panel launch with Y/R on.
 *
 * The command runs through an interactive login shell so the agent sees the rc-defined PATH
 * (nvm / fnm / …) that a GUI-launched IDE environment lacks — the same wrapping the YOLO panel
 * launcher uses.
 */
internal object YoloAgentTerminalLauncher {

    private val LOG = Logger.getInstance(YoloAgentTerminalLauncher::class.java)

    /** Must be called on the EDT (action context): both terminal APIs require it. */
    fun launch(project: Project, entry: TerminalAgentEntry) {
        val settings = AgentExtenderSettings.getInstance().state
        val cmd = mutableListOf(entry.command)
        cmd += splitArgs(entry.baseArgs)

        // Mirror the panel launcher's flag rules, driven by THIS agent's dropdown toggles
        // (terminalSkipEnabledByAgent / terminalResumeEnabledByAgent keyed by command — not the
        // panel's skipEnabled/resumeEnabled and not any other agent's entry):
        // Y appends the agent's skip flag (unless already present) and injects an env-based bypass;
        // R appends the resume flag.
        val agentKey = entry.command.lowercase()
        val extraEnv = LinkedHashMap<String, String>()
        val envPair = AgentRegistry.skipEnvFor(baseName(entry.command))
        if (settings.terminalSkipEnabledByAgent[agentKey] == true && (entry.skipFlag.isNotBlank() || envPair != null)) {
            if (entry.skipFlag.isNotBlank()) {
                val tokens = splitArgs(entry.skipFlag)
                if (tokens.isNotEmpty() && tokens[0] !in cmd) cmd += tokens
            }
            envPair?.let { (name, value) -> extraEnv[name] = value }
        }
        if (settings.terminalResumeEnabledByAgent[agentKey] == true && entry.resumeFlag.isNotBlank()) {
            val tokens = splitArgs(entry.resumeFlag)
            if (tokens.isNotEmpty() && tokens[0] !in cmd) cmd += tokens
        }

        val commandLine = cmd.joinToString(" ")
        val dir = project.basePath ?: System.getProperty("user.home")
        LOG.info("${Yolo.NAME}: terminal menu launch agent=${entry.displayName}, command=$commandLine, env=$extraEnv")
        try {
            if (openFrontendTab(project, dir, entry.displayName, commandLine, extraEnv)) return
            if (openClassicTab(project, dir, entry.displayName, withEnvPrefix(extraEnv, commandLine))) return
            LOG.warn("${Yolo.NAME}: no usable terminal API — cannot open ${entry.displayName}")
        } catch (e: Exception) {
            LOG.warn("${Yolo.NAME}: failed to open terminal tab for ${entry.displayName}", e)
        }
    }

    private fun splitArgs(args: String): List<String> = args.split(' ').filter { it.isNotBlank() }

    /**
     * Reworked-terminal path (new frontend jar present). Returns false when the classes are absent,
     * i.e. on older IDEs — the classic path below then takes over.
     */
    private fun openFrontendTab(
        project: Project,
        dir: String,
        tabName: String,
        commandLine: String,
        extraEnv: Map<String, String>
    ): Boolean {
        val managerClass: Class<*>
        val builderClass: Class<*>
        try {
            managerClass = Class.forName("com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager")
            builderClass = Class.forName("com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabBuilder")
        } catch (e: ClassNotFoundException) {
            return false
        }
        val manager = managerClass.getMethod("getInstance", Project::class.java).invoke(null, project)
        var builder = managerClass.getMethod("createTabBuilder").invoke(manager)
        builder = builderClass.getMethod("workingDirectory", String::class.java).invoke(builder, dir)
        builder = builderClass.getMethod("shellCommand", List::class.java).invoke(builder, ptyCommand(commandLine))
        if (extraEnv.isNotEmpty()) {
            // Absent only if the frontend predates envVariables; the launch then proceeds without the
            // bypass env rather than failing.
            runCatching {
                builder = builderClass.getMethod("envVariables", Map::class.java).invoke(builder, extraEnv)
            }.onFailure { LOG.warn("${Yolo.NAME}: frontend envVariables unavailable, env dropped", it) }
        }
        builder = builderClass.getMethod("tabName", String::class.java).invoke(builder, tabName)
        builder = builderClass.getMethod("requestFocus", java.lang.Boolean.TYPE).invoke(builder, true)
        builderClass.getMethod("createTab").invoke(builder)
        return true
    }

    /** Classic terminal path (2023.3–2025.x): open a shell tab, then type the command into it. */
    private fun openClassicTab(project: Project, dir: String, tabName: String, commandLine: String): Boolean {
        val managerClass = try {
            Class.forName("org.jetbrains.plugins.terminal.TerminalToolWindowManager")
        } catch (e: ClassNotFoundException) {
            return false
        }
        val manager = managerClass.getMethod("getInstance", Project::class.java).invoke(null, project)
        val widget = managerClass.getMethod(
            "createLocalShellWidget", String::class.java, String::class.java
        ).invoke(manager, dir, tabName) ?: return false
        widget.javaClass.getMethod("executeCommand", String::class.java).invoke(widget, commandLine)
        return true
    }

    /** Classic tabs take no env map — prepend shell-appropriate `NAME=VALUE` assignments instead. */
    private fun withEnvPrefix(env: Map<String, String>, commandLine: String): String {
        if (env.isEmpty()) return commandLine
        return if (SystemInfo.isWindows) {
            env.entries.joinToString(" ") { (name, value) -> "set \"$name=$value\"&&" } + " " + commandLine
        } else {
            env.entries.joinToString(" ") { (name, value) -> "$name='${value.replace("'", "'\\''")}'" } + " " + commandLine
        }
    }

    /**
     * The argv handed to the new tab. Keep the shell alive after the agent exits: `-c`/`/c` would
     * terminate the PTY the instant the CLI returns (e.g. `codebuddy -r` with no session history,
     * invalid flags, or any fast failure), which closes the just-opened tab before the user can
     * read the output. On Unix we exec an interactive login shell after the command; on Windows
     * `cmd /k` does the same thing.
     */
    private fun ptyCommand(commandLine: String): List<String> =
        if (SystemInfo.isWindows) listOf("cmd", "/k", commandLine)
        else {
            val shell = defaultShell()
            val keepAlive = "exec '${shell.replace("'", "'\\''")}' -i"
            listOf(shell, "-lic", "$commandLine; $keepAlive")
        }

    private fun defaultShell(): String {
        val env = System.getenv("SHELL")
        if (!env.isNullOrBlank() && File(env).canExecute()) return env
        return if (File("/bin/zsh").canExecute()) "/bin/zsh" else "/bin/bash"
    }
}
