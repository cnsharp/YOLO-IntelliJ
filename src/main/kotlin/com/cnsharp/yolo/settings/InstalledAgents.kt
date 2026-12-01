package com.cnsharp.yolo.settings

import com.intellij.openapi.application.ApplicationManager

/**
 * Shared "installed agents" cache, used by both the terminal dropdown panel and the Settings page so they
 * render install status through one mechanism.
 *
 * The cache ([AgentExtenderSettings.State.installedCommands]) is a machine-wide, lower-cased set of commands
 * currently resolvable on PATH. It is persisted so the UI can render instantly on open without spawning a
 * probe; [rescan] re-detects the given commands on a background thread, updates the cache, and notifies the
 * caller only when the detected set actually changed.
 *
 * A result can still be stale if a rebuild started after the scan was launched, so callers guard their
 * callback with their own generation token — the panel uses YoloPanel.refreshGeneration for exactly this.
 * The concurrent scans themselves are coalesced into one probe (see [rescan]).
 */
object InstalledAgents {

    /** Guards all reads/writes of the mutable [AgentExtenderSettings.State.installedCommands] list, which can
     *  otherwise be mutated (rescan clear+add, markInstalled add) while a reader (installed(), checkAll, the
     *  providers-button state) iterates it — that would throw ConcurrentModificationException. */
    private val lock = Any()

    /** The one probe currently running. A caller arriving mid-scan joins it (appends its callback)
     *  instead of starting a second process probe, so the YOLO panel and the terminal dropdown share
     *  the same scan and the same completion event. */
    private var inFlight: ScanJob? = null

    private class ScanJob {
        /** Mutated/read only under [lock], then copied out before dispatch on the EDT. */
        val callbacks = mutableListOf<(Set<String>) -> Unit>()
    }

    /** Lower-cased commands currently cached as installed. Returns a snapshot copy, safe on any thread. */
    fun installed(): Set<String> = synchronized(lock) {
        AgentExtenderSettings.getInstance().state.installedCommands.toSet()
    }

    /**
     * Re-detect installed commands on a background thread, persist the result into the shared cache,
     * and invoke every registered [onChanged] on the EDT **only when** the detected set differs.
     *
     * Concurrent calls are coalesced into ONE probe: a caller arriving while a scan is in flight just
     * appends its callback and returns, so the YOLO panel and the terminal dropdown never run duplicate
     * PATH probes. The probe covers the full command universe ([commands] plus registry defaults and
     * custom tools) rather than only this caller's list, so a joining caller's commands are covered too.
     * Callers must still guard their callback against stale results from an earlier, now-superseded
     * scan (the panel uses [YoloPanel.refreshGeneration] for exactly this).
     */
    fun rescan(commands: List<String>, onChanged: (Set<String>) -> Unit) {
        val job: ScanJob = synchronized(lock) {
            inFlight?.let { running ->
                running.callbacks += onChanged
                return
            }
            ScanJob().also { created ->
                created.callbacks += onChanged
                inFlight = created
            }
        }
        val app = ApplicationManager.getApplication()
        // Snapshot the command universe on the caller's thread (usually EDT); reading customTools on
        // the probe thread could race with a Settings Apply that mutates the list.
        val allCommands = (commands.asSequence() +
            AgentRegistry.agents.asSequence().map { it.command } +
            AgentExtenderSettings.getInstance().state.customTools.asSequence().map { it.command })
            .map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().toList()
        app.executeOnPooledThread {
            // Batch probe: one login shell for the whole list instead of one per command (see
            // AgentDetector.canExecuteAll). The per-command version took ~47s for the 50 registry
            // agents, so the dropdown looked permanently empty while this scan was still running.
            val detected = AgentDetector.canExecuteAll(allCommands)
            app.invokeLater {
                val state = AgentExtenderSettings.getInstance().state
                val callbacks: List<(Set<String>) -> Unit>
                val changed: Boolean
                synchronized(lock) {
                    changed = detected != state.installedCommands.toSet()
                    if (changed) {
                        state.installedCommands.clear()
                        state.installedCommands.addAll(detected.sorted())
                    }
                    inFlight = null
                    callbacks = job.callbacks.toList()
                }
                // `detected` is already the new installed set, so pass it directly (no unsynchronized list read).
                if (changed) callbacks.forEach { it(detected) }
            }
        }
    }

    /**
     * Incrementally mark a single command as installed — call this right after an install finished and we
     * already verified the command runs, so we add just this one command to the cache **without** re-scanning
     * PATH for every other agent. Persists the change. Returns true iff the cache actually changed.
     */
    fun markInstalled(command: String): Boolean {
        val key = command.trim().lowercase()
        if (key.isEmpty()) return false
        val state = AgentExtenderSettings.getInstance().state
        synchronized(lock) {
            if (key in state.installedCommands) return false
            state.installedCommands.add(key)
        }
        return true
    }

    /**
     * Full startup reconciliation: re-detect every [commands] and REPLACE the cache with the result.
     * Unlike [markInstalled] (add-only) and [rescan] (async, UI callback), this is synchronous and
     * drops commands that were uninstalled since the previous run — e.g. qoder after ~/.qoder was
     * removed. Call off the EDT. Returns the final installed set.
     */
    fun syncInstalled(commands: Collection<String>): Set<String> {
        val detected = AgentDetector.canExecuteAll(commands.toList())
        val state = AgentExtenderSettings.getInstance().state
        synchronized(lock) {
            state.installedCommands.clear()
            state.installedCommands.addAll(detected.sorted())
        }
        return detected
    }
}
