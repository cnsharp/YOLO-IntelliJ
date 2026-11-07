package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.Yolo
import com.cnsharp.yolo.YoloConstants
import com.cnsharp.yolo.panel.FileLinkFilter
import com.cnsharp.yolo.panel.InputAwareLinkFilter
import com.cnsharp.yolo.panel.MemberLinkFilter
import com.cnsharp.yolo.panel.StackTraceLinkFilter
import com.cnsharp.yolo.panel.TypeLinkFilter
import com.cnsharp.yolo.panel.TypedInputGuard
import com.cnsharp.yolo.panel.UrlLinkFilter
import com.cnsharp.yolo.panel.WrapState
import com.cnsharp.yolo.panel.YoloProjectTypes
import com.cnsharp.yolo.settings.AgentExtenderSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.DumbService
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.ProcessTtyConnector
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.emulator.ColorPalette
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import com.pty4j.PtyProcess
import com.pty4j.PtyProcessBuilder
import com.pty4j.WinSize
import java.awt.Font
import java.nio.charset.StandardCharsets
import javax.swing.SwingUtilities

/**
 * The in-panel terminal engine: a PTY4J process feeding a [YoloJediTermWidget] (JediTerm, IDEA's
 * "Classic" emulator). This is the original implementation and the fallback on every IDE — 2023.3+
 * compatible, built only on public JediTerm/PTY4J + IntelliJ APIs. On the libghostty path the same
 * file-drop, key interception and (via the platform console filter pipeline) hyperlink features are
 * provided by the panel and `YoloConsoleFilterProvider` instead.
 *
 * The widget is handed back to [host] so the panel can attach it to its card/tab container; the
 * engine itself owns nothing in the panel's UI.
 */
internal class JediTermTerminalLauncher(
    private val host: TerminalLauncherHost
) : AgentTerminalLauncher {

    private val LOG = Logger.getInstance(JediTermTerminalLauncher::class.java)

    override fun launch(request: AgentLaunchRequest) {
        LOG.info("${Yolo.NAME}: engine=JediTerm, agent=${request.row.displayName} (in-panel PTY)")
        val project = request.project
        val dir = request.workingDirectory
        val row = request.row

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val process = PtyProcessBuilder(request.command.toTypedArray())
                    .setDirectory(dir)
                    .setEnvironment(request.env)
                    .setRedirectErrorStream(true)
                    .start()
                // Tracks what the user types so links are never painted inside the agent's input box.
                // Declared here because the tty connector below feeds it and the filters (added later,
                // once the widget exists) read it.
                val typedInput = TypedInputGuard()
                val connector = object : ProcessTtyConnector(process, StandardCharsets.UTF_8) {
                    override fun getName(): String = YoloConstants.ID

                    /**
                     * Everything the user types reaches the agent through here — the one place where our
                     * input can be told apart from the agent's output. A PTY returns one undifferentiated
                     * stream, so the echo of a keystroke is indistinguishable from agent output by the
                     * time it is painted; recording it here lets [TypedInputGuard] keep the text being
                     * typed free of hyperlinks (see [InputAwareLinkFilter]).
                     *
                     * [ProcessTtyConnector.write] (the String overload) delegates to this method, so
                     * overriding only this one records each keystroke exactly once.
                     */
                    override fun write(bytes: ByteArray) {
                        typedInput.onUserInput(String(bytes, StandardCharsets.UTF_8))
                        super.write(bytes)
                    }

                    /**
                     * Push the terminal size to the PTY so the child process (and any interactive TUI it
                     * spawns) learns the real grid dimensions. JediTerm's [ProcessTtyConnector] does NOT
                     * override `resize` — its default is a no-op — so without this the PTY winsize stays at
                     * the OS default (80x24) and is never updated when the panel is resized. pty4j's
                     * [PtyProcess.setWinSize] updates the PTY and raises SIGWINCH, so the TUI re-renders.
                     */
                    override fun resize(termSize: TermSize) {
                        val p = getProcess()
                        if (p is PtyProcess) runCatching { p.setWinSize(WinSize(termSize.columns, termSize.rows)) }
                    }
                }
                ApplicationManager.getApplication().invokeLater {
                    try {
                        val widget = YoloJediTermWidget(YoloTerminalSettings())
                        // Hard-wrap state shared by all reference filters so they can reconstruct references
                        // the terminal split across physical lines, and suppress duplicate / false links.
                        val wrapState = WrapState()
                        // File references (path[:line[:col]], ranges, ~/, file://, quoted paths with spaces).
                        widget.addHyperlinkFilter(InputAwareLinkFilter(FileLinkFilter(project, dir, wrapState), typedInput))
                        // Class.member / Class#member → the specific method/field/inner class. Runs before the
                        // stack-trace filter so a reconstructed continuation tail (via continuationSpan) suppresses
                        // any stray bare-name match (e.g. a `.pl` extension) that would otherwise overlap it.
                        widget.addHyperlinkFilter(InputAwareLinkFilter(MemberLinkFilter(project, wrapState), typedInput))
                        // Type references (qualified names and project simple names) → class declaration.
                        widget.addHyperlinkFilter(InputAwareLinkFilter(TypeLinkFilter(project, wrapState = wrapState), typedInput))
                        // Stack-trace frames / tracebacks where only the file name is printed (Bar.java:123, File "x", line N).
                        widget.addHyperlinkFilter(
                            InputAwareLinkFilter(StackTraceLinkFilter(project, dir, wrapState), typedInput)
                        )
                        // http(s):// URLs → system browser (does not hide the pane).
                        widget.addHyperlinkFilter(InputAwareLinkFilter(UrlLinkFilter(), typedInput))
                        widget.setTtyConnector(connector)
                        // File drop is installed centrally by the panel for both engines.
                        // Warm the project-type cache off the terminal thread so the first streamed line
                        // doesn't stall while the snapshot is built.
                        if (!DumbService.isDumb(project)) {
                            ApplicationManager.getApplication().executeOnPooledThread {
                                runCatching { YoloProjectTypes.snapshot(project) }
                            }
                        }
                        // Add to a laid-out container and force a grid recompute first, then start — so the
                        // terminal's character grid is sized to the real component and a scale change later
                        // triggers a clean recompute (no ghost artifacts).
                        host.onJediTermSession(widget, process, row)
                        widget.start()
                        // Hand keyboard focus to the terminal so the caret lands in the agent's
                        // panel (user can type immediately) and Ctrl+C is delivered to the terminal
                        // as SIGINT instead of being intercepted by IDEA's global Copy shortcut.
                        SwingUtilities.invokeLater { widget.getTerminalPanel().requestFocusInWindow() }
                    } catch (e: Exception) {
                        LOG.warn("${Yolo.NAME}: failed to embed terminal for ${row.displayName}", e)
                    }
                }
            } catch (e: Exception) {
                LOG.warn("${Yolo.NAME}: failed to start agent ${row.displayName}", e)
            }
        }
    }

}

/**
 * Terminal settings for the embedded widget. Extends JediTerm's [DefaultSettingsProvider] and only
 * overrides the font: it reuses the IDE's own console font (the same one IDEA's Terminal uses, which
 * already renders Chinese correctly on this machine), so character cells line up AND CJK glyphs are not
 * clipped. Falls back to a logical monospace if the IDE font can't be resolved.
 */
private class YoloTerminalSettings : DefaultSettingsProvider() {
    private val consoleFont: Font = runCatching {
        val scheme = EditorColorsManager.getInstance().globalScheme
        Font(scheme.consoleFontName, Font.PLAIN, scheme.consoleFontSize)
    }.getOrElse { Font(Font.MONOSPACED, Font.PLAIN, 14) }

    override fun getTerminalFont(): Font = consoleFont
    override fun getTerminalFontSize(): Float = consoleFont.size.toFloat()

    /**
     * Use a 256-color-aware palette. JediTerm's default palette only resolves the first 16 ANSI
     * indices and asserts `index < 16` for any 256-color (SGR `38;5;n`) text; with assertions enabled
     * in the host JVM that throws from inside `paintComponent` and blanks the whole terminal. Our
     * palette resolves indices 16..255 via the standard xterm-256 formula instead.
     */
    override fun getTerminalColorPalette(): ColorPalette = YoloColorPalette()

    /**
     * The default hyperlink color is pure `java.awt.Color.BLUE` (0,0,255) — far too bright for the panel.
     * Use the user-configured color (Settings | Tools | YOLO), falling back to the muted steel-blue default.
     */
    override fun getHyperlinkColor(): TextStyle {
        val rgb = runCatching { AgentExtenderSettings.getInstance().state.linkColorRgb }
            .getOrDefault(AgentExtenderSettings.DEFAULT_LINK_COLOR_RGB)
        return TextStyle(TerminalColor(rgb), null)
    }
}
