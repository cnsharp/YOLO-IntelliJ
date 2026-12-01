package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.YoloBundle
import com.cnsharp.yolo.settings.AgentExtenderSettings
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import java.awt.Component
import java.awt.Graphics
import javax.swing.Icon

/**
 * Y/R inline toggles rendered next to each Terminal-dropdown agent entry.
 *
 * Scope is per agent: the maps in [AgentExtenderSettings.State] are keyed by lower-cased command, so
 * turning Y on for `claude` never changes `codex`, and never touches the YOLO panel header's
 * [skipEnabled]/[resumeEnabled]. Only [YoloAgentTerminalLauncher] reads those maps.
 *
 * Every entry renders BOTH slots in the fixed order Y then R, even when the agent has no skip flag or
 * no resume flag: the unsupported slot is a no-op action with a transparent 16x16 icon, which keeps
 * the Y column and the R column aligned across all rows. (The popup creates inline items for every
 * visible action, disabled ones included, so the placeholder reliably occupies its column.)
 *
 * Clicking keeps the popup open (ToggleAction's default) and on 243+ the platform re-renders inline
 * icons via updateStepItems, so state updates live in the open menu. Older popups (241–242) fall back
 * to showing them only on hover/selection, and 233 ignores the key entirely.
 */
class TerminalSkipPermissionsAction(
    private val agentKey: String,
    private val supported: Boolean = true,
) : ToggleAction() {

    init {
        // Every popup inline item must have a non-empty template text, even when it renders as an
        // icon-only transparent placeholder (Utils.reportEmptyTextMenuItem logs a PluginException
        // otherwise). Use a blank text for the placeholder so no misleading tooltip shows up.
        templatePresentation.text = if (supported)
            YoloBundle.message("action.com.cnsharp.yolo.TerminalSkipPermissionsAction.text") else " "
        templatePresentation.description = if (supported)
            YoloBundle.message("action.com.cnsharp.yolo.TerminalSkipPermissionsAction.description") else ""
    }

    override fun isSelected(e: AnActionEvent): Boolean =
        supported && AgentExtenderSettings.getInstance().state.terminalSkipEnabledByAgent[agentKey] == true

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        if (supported) AgentExtenderSettings.getInstance().state.terminalSkipEnabledByAgent[agentKey] = state
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.icon = when {
            !supported -> EMPTY_ICON
            isSelected(e) -> AgentIcons.SKIP_Y_ON
            else -> AgentIcons.SKIP_Y_OFF
        }
        InlineActionKeys.stampAlwaysVisible(e.presentation)
    }
}

/** R partner of [TerminalSkipPermissionsAction]; state lives in terminalResumeEnabledByAgent. */
class TerminalResumeAction(
    private val agentKey: String,
    private val supported: Boolean = true,
) : ToggleAction() {

    init {
        // Non-empty template text is mandatory for every inline item (see the skip action above).
        templatePresentation.text = if (supported)
            YoloBundle.message("action.com.cnsharp.yolo.TerminalResumeAction.text") else " "
        templatePresentation.description = if (supported)
            YoloBundle.message("action.com.cnsharp.yolo.TerminalResumeAction.description") else ""
    }

    override fun isSelected(e: AnActionEvent): Boolean =
        supported && AgentExtenderSettings.getInstance().state.terminalResumeEnabledByAgent[agentKey] == true

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        if (supported) AgentExtenderSettings.getInstance().state.terminalResumeEnabledByAgent[agentKey] = state
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.icon = when {
            !supported -> EMPTY_ICON
            isSelected(e) -> AgentIcons.RESUME_ON
            else -> AgentIcons.RESUME_OFF
        }
        InlineActionKeys.stampAlwaysVisible(e.presentation)
    }
}

/** 16x16 transparent icon: reserves the same column width as a real Y/R glyph for unsupported agents. */
private val EMPTY_ICON: Icon = object : Icon {
    override fun getIconWidth(): Int = 16
    override fun getIconHeight(): Int = 16
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) = Unit
}
