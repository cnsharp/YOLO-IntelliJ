package com.cnsharp.yolo

import com.cnsharp.yolo.panel.YoloProjectTypes
import com.cnsharp.yolo.settings.AgentExtenderSettings
import com.intellij.ide.AppLifecycleListener

/**
 * Application-start work that must happen before any project is open:
 *  - kick the installed-agent scan (app-scoped, no UI/project) so the shared cache is warm by the time
 *    a project opens — both the YOLO panel and the Terminal dropdown read it;
 *  - load [YoloProjectTypes] so its `ProjectManager.TOPIC` subscription is in place *before* the first
 *    project opens, priming the terminal type-link snapshot tens of seconds before an agent shows up.
 *
 * Without the snapshot warm-up, an agent that replays a conversation immediately (`codebuddy -r`)
 * prints its first lines while the snapshot is still building — the line filters evaluate each line
 * exactly once, so those lines never get type/member links.
 */
class YoloAppLifecycleListener : AppLifecycleListener {
    override fun appFrameCreated(commandLineArgs: MutableList<String>) {
        // Kick the installed-agent scan at app startup, before any project is open. This is app-scoped
        // work only (no UI, no project): it warms the shared installed cache so both the YOLO panel
        // and the Terminal dropdown have data immediately when a real project opens.
        AgentExtenderSettings.getInstance().ensureSyncScheduled()
        YoloProjectTypes.warmOpenProjects()
    }
}
