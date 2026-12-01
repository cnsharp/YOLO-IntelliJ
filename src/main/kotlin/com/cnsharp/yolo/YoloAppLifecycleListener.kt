package com.cnsharp.yolo

import com.cnsharp.yolo.panel.YoloProjectTypes
import com.intellij.ide.AppLifecycleListener

/**
 * Loads [YoloProjectTypes] at application start so its `ProjectManager.TOPIC` subscription is in place
 * *before* the first project opens — that is what primes the terminal type-link snapshot at project open,
 * tens of seconds before an agent shows up in the YOLO panel.
 *
 * Without this the object initializes lazily at the first agent launch, and an agent that replays a
 * conversation immediately (`codebuddy -r`) prints its first lines while the snapshot is still building —
 * the line filters evaluate each line exactly once, so those lines never get type/member links.
 */
class YoloAppLifecycleListener : AppLifecycleListener {
    override fun appFrameCreated(commandLineArgs: MutableList<String>) {
        YoloProjectTypes.warmOpenProjects()
    }
}
