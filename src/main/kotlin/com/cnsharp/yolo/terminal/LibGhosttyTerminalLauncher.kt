package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.Yolo
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import javax.swing.JComponent

/**
 * Runs the agent on IDEA's Reworked Terminal (libghostty-vt from 2026.3 / build 263 onwards) but
 * **renders it inside the YOLO panel**, not in IDEA's Terminal tool window.
 *
 * libghostty replaces JediTerm for parsing/terminal state, giving agent CLIs the Kitty keyboard
 * protocol (Shift+Enter, modifier combos), theme/palette queries and the control sequences JediTerm
 * misreads. PTY4J is still the process backend — libghostty is not a PTY replacement.
 *
 * The tab API lives in the Terminal plugin's `intellij.terminal.frontend` content module and is
 * `@ApiStatus.Internal` / `@Experimental`, so every reference is reflective (we still compile for
 * 2023.3). `TerminalToolWindowTabsManagerImpl.createTab()` always creates the TerminalView and
 * starts the session; `shouldAddToToolWindow(false)` only stops it adding a tab to IDEA's Terminal
 * tool window. We then take `TerminalView.getComponent()` and hand it to [host] to embed. On any
 * failure [fallback] (also in-panel) takes over, so a launch never escapes the panel.
 */
internal class LibGhosttyTerminalLauncher(
    private val fallback: AgentTerminalLauncher,
    private val host: TerminalLauncherHost
) : AgentTerminalLauncher {

    private val LOG = Logger.getInstance(LibGhosttyTerminalLauncher::class.java)

    private companion object {
        const val MANAGER = "com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager"
        const val BUILDER = "com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabBuilder"
        const val TAB = "com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTab"
        const val VIEW = "com.intellij.terminal.frontend.view.TerminalView"
        const val EMULATOR_TYPE = "org.jetbrains.plugins.terminal.TerminalEmulatorType"
        /** IDEA 2026.3 is build 263 — the first version bundling libghostty-vt. */
        const val GHOSTTY_BASELINE = 263
    }

    fun isAvailable(): Boolean =
        ApplicationInfo.getInstance().build.baselineVersion >= GHOSTTY_BASELINE &&
            listOf(MANAGER, BUILDER, TAB, VIEW, EMULATOR_TYPE).all { resolveClass(it) != null }

    /** Must run on the EDT (`TerminalToolWindowTabBuilder.createTab` is `@RequiresEdt`). */
    override fun launch(request: AgentLaunchRequest) {
        val managerClass = resolveClass(MANAGER)
        val builderClass = resolveClass(BUILDER)
        val tabClass = resolveClass(TAB)
        val viewClass = resolveClass(VIEW)
        val emulatorTypeClass = resolveClass(EMULATOR_TYPE)
        if (listOf(managerClass, builderClass, tabClass, viewClass, emulatorTypeClass).any { it == null }) {
            fallback.launch(request)
            return
        }

        val result = runCatching {
            // TerminalEmulatorType.Ghostty forces libghostty-vt regardless of the user's engine setting.
            val ghostty = emulatorTypeClass!!.getField("Ghostty").get(null)
            val getInstance = managerClass!!.methods.first {
                it.name == "getInstance" && it.parameterCount == 1
            }
            val manager = getInstance.invoke(null, request.project)!!

            // Invoke methods obtained from the PUBLIC interfaces, never from the runtime impl classes:
            // `...$TerminalToolWindowTabBuilderImpl` etc. are package-private, so a Method declared by
            // them fails Method.invoke with IllegalAccessException when called from our plugin.
            fun Any.call(api: Class<*>, name: String, vararg args: Any?): Any? {
                val method = api.methods.firstOrNull {
                    it.name == name && it.parameterCount == args.size && !it.isBridge && !it.isSynthetic
                } ?: throw NoSuchMethodException("${api.name}.$name/${args.size}")
                return method.invoke(this, *args)
            }

            val builder = manager.call(managerClass, "createTabBuilder")!!
            builder.call(builderClass!!, "shellCommand", request.command)
            builder.call(builderClass, "workingDirectory", request.workingDirectory)
            builder.call(builderClass, "envVariables", request.env)
            builder.call(builderClass, "emulatorType", ghostty)
            builder.call(builderClass, "tabName", request.row.displayName)
            builder.call(builderClass, "userDefinedName", true)
            // Critical: createTab() still starts the session, but must NOT add a tab to IDEA's own
            // Terminal tool window — we render the view in the YOLO panel instead.
            builder.call(builderClass, "shouldAddToToolWindow", false)
            builder.call(builderClass, "requestFocus", false)
            builder.call(builderClass, "restoreOnProjectReopen", false)
            // Defer the PTY start until the view is shown AND laid out inside our panel. IDEA then
            // starts the session with the view's real grid geometry as its initial size
            // (awaitLaidOutGridGeometry -> initialGridGeometry). Starting eagerly here races with
            // embedding: the PTY opens at the default 80x20, the agent TUI paints its first frame
            // at that width, and its box-drawing stays mangled until a later resize fixes it.
            // Our panel is already showing when Launch is clicked, so the deferred start still fires.
            builder.call(builderClass, "deferSessionStartUntilUiShown", true)
            val tab = builder.call(builderClass, "createTab")!!

            val view = tab.call(tabClass!!, "getView")!!
            val component = view.call(viewClass!!, "getComponent") as JComponent
            val focusable = runCatching {
                view.call(viewClass, "getPreferredFocusableComponent") as? JComponent
            }.getOrNull()

            val close: () -> Unit = {
                ApplicationManager.getApplication().invokeLater {
                    runCatching { manager.call(managerClass, "closeTab", tab) }
                }
            }
            // TerminalView.sendText delivers text as user input — used by file drop. Key shortcuts
            // (Ctrl+C / Esc / ...) are NOT routed here: IDEA's own action promoter + Kitty keyboard
            // encoding handle them, and injecting raw bytes would bypass that chain.
            val sendText: (String) -> Unit = { text -> view.call(viewClass, "sendText", text) }
            host.onReworkedSession(component, focusable, sendText, close, request.row)
        }

        result.onFailure {
            LOG.warn("${Yolo.NAME}: libghostty view failed, falling back to the in-panel terminal", it)
        }
        if (result.isSuccess) {
            LOG.info("${Yolo.NAME}: engine=libghostty, agent=${request.row.displayName} (in-panel Reworked Terminal view)")
        } else {
            fallback.launch(request)
        }
    }

    /**
     * Content modules are loaded by their own classloaders, so the Terminal tab classes may not be
     * visible through ours even with the plugin dependency declared. Try ours first, then every
     * enabled module's classloader. All of this is reflective: `PluginSet.getEnabledModules` is a
     * 263+ API and must not be compiled against (we still build for 2023.3).
     */
    private fun resolveClass(name: String): Class<*>? {
        runCatching { return Class.forName(name, false, javaClass.classLoader) }
        runCatching {
            val pmc = Class.forName("com.intellij.ide.plugins.PluginManagerCore", false, javaClass.classLoader)
            val pluginSet = pmc.getMethod("getPluginSet").invoke(null)
            val modules = pluginSet.javaClass.getMethod("getEnabledModules").invoke(pluginSet) as? Iterable<*>
            for (module in modules ?: emptyList<Any?>()) {
                val target = module ?: continue
                val loader = runCatching {
                    target.javaClass.getMethod("getPluginClassLoader").invoke(target) as? ClassLoader
                }.getOrNull() ?: continue
                runCatching { return Class.forName(name, false, loader) }
            }
        }
        return null
    }
}
