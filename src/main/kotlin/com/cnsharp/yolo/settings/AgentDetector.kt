package com.cnsharp.yolo.settings

import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runtime detection: can the command actually be executed?
 *
 * Detection is cross-platform (macOS / Linux / Windows):
 *  - PATH check first (cheap): Windows uses `where`; Unix uses an interactive login shell's
 *    `command -v` so rc-defined PATH is honoured — npm's global bin, nvm, fnm, … added in
 *    ~/.zshrc / ~/.zprofile / ~/.bashrc / ~/.profile, which a GUI-launched IDE would otherwise
 *    miss.
 *  - If PATH misses, we actually RUN the command (`--version`, falling back to `-v` / `--help`
 *    / `-h`) and treat a 0 exit as "installed". This catches the rare case where `command -v`
 *    / `where` can't resolve a command that nonetheless runs.
 * The IDE is a GUI app and does not inherit the interactive shell's PATH, which is exactly why
 * an installed tool (e.g. codebuddy, added in ~/.zshrc) can look "not found" without this.
 */
object AgentDetector {

    /** Marks a real hit in [canExecuteAll]'s batched shell output; rc-file noise can never match it. */
    private const val PROBE_PREFIX = "yolo-probe:"

    /** Whether the command can actually be executed — PATH check first, execute fallback second. */
    fun canExecute(command: String): Boolean {
        val cmd = command.trim()
        if (cmd.isEmpty()) return false
        // 1) PATH check first (cheap): Windows=where, Unix=interactive login shell's command -v (honours rc-injected PATH).
        if (resolvePath(cmd) != null) return true
        // 2) If PATH misses, actually run the command once as a fallback (covers the rare case where command -v / where can't resolve but it still runs).
        return runVersionProbe(cmd)
    }

    /**
     * Batch equivalent of [canExecute]: resolves the whole list with ONE login-shell invocation and
     * runs the version probes for the misses with ONE more. Returns the lower-cased commands found.
     *
     * A login shell costs ~1s to start (it loads ~/.zshrc / ~/.bash_profile), so probing the ~50
     * registry agents one at a time took ~47s — long enough that the YOLO dropdown looked permanently
     * empty while its background rescan was still running. Windows keeps the one-by-one path: cmd.exe
     * starts cheaply and has no clean batched form.
     */
    fun canExecuteAll(commands: List<String>): Set<String> {
        val cmds = commands.map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
        if (cmds.isEmpty()) return emptySet()
        if (SystemInfo.isWindows) {
            return cmds.filter { canExecute(it) }.mapTo(mutableSetOf()) { it.lowercase() }
        }

        val found = batchPathProbe(cmds).toMutableSet()
        val missing = cmds.filter { it.lowercase() !in found }
        if (missing.isNotEmpty()) found += batchVersionProbe(missing)
        return found
    }

    /** One login shell, one `command -v` per command, tagged output lines. */
    private fun batchPathProbe(cmds: List<String>): Set<String> {
        val list = cmds.joinToString(" ") { shellQuote(it) }
        val script = "for c in $list; do " +
            "if command -v \"\$c\" >/dev/null 2>&1; then printf '%s%s\\n' '$PROBE_PREFIX' \"\$c\"; fi; done"
        return runBatch(script)
    }

    /** One login shell tries every version/help flag for every PATH-missing command. */
    private fun batchVersionProbe(cmds: List<String>): Set<String> {
        val list = cmds.joinToString(" ") { shellQuote(it) }
        val script = "for c in $list; do " +
            "for p in --version -v --help -h; do " +
            "\"\$c\" \$p >/dev/null 2>&1 && { printf '%s%s\\n' '$PROBE_PREFIX' \"\$c\"; break; }; done; done"
        return runBatch(script)
    }

    private fun shellQuote(s: String): String = "'${s.replace("'", "'\\''")}'"

    /** Run [script] in the first usable login shell and collect the tagged, lower-cased hits. */
    private fun runBatch(script: String): Set<String> {
        for ((shell, flag) in interactiveShells()) {
            val out = try {
                val pb = ProcessBuilder(shell, flag, script)
                pb.environment()["PAGER"] = "cat"
                pb.environment()["GIT_PAGER"] = "cat"
                pb.redirectErrorStream(true)
                val p = pb.start()
                val text = p.inputStream.bufferedReader().readText()
                if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroyForcibly()
                text
            } catch (e: Exception) {
                continue
            }
            return out.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith(PROBE_PREFIX) }
                .map { it.removePrefix(PROBE_PREFIX).trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
        }
        return emptySet()
    }

    /**
     * Fallback probe: run `<command> --version` (falling back to `-v` / `--help` / `-h`) and
     * return true on a 0 exit code — i.e. the binary ran. Only reached when the cheap PATH
     * check missed.
     */
    private fun runVersionProbe(command: String): Boolean {
        val probes = listOf("--version", "-v", "--help", "-h")
        return if (SystemInfo.isWindows) {
            // Windows: `cmd /c "<command> <probe>"`; PATHEXT lets cmd resolve .cmd / .exe / .bat.
            for (probe in probes) {
                if (runForExit("cmd", "/c", "$command $probe")) return true
            }
            false
        } else {
            // Unix: a single shell invocation tries every probe; user's default shell first,
            // bash as fallback. The interactive login shell honours rc-defined PATH.
            val quoted = "'${command.replace("'", "'\\''")}'"
            val script = "for p in --version -v --help -h; do $quoted \$p >/dev/null 2>&1 && exit 0; done; exit 1"
            for ((shell, flag) in interactiveShells()) {
                if (runForExit(shell, flag, script)) return true
            }
            false
        }
    }

    /** (shell, login+interactive flag) pairs to try; the user's default shell comes first. */
    private fun interactiveShells(): List<Pair<String, String>> {
        val default = System.getenv("SHELL")?.let { File(it).name }
        return listOfNotNull(default, "zsh", "bash").distinct().map { it to "-lic" }
    }

    /** Run `script` in the given shell; true iff it exits 0. We rely on the exit code, not stdout. */
    private fun runForExit(shell: String, flag: String, script: String): Boolean = try {
        val pb = ProcessBuilder(shell, flag, script)
        // Stop a pager (triggered by e.g. --help) from hanging the probe waiting on a TTY.
        pb.environment()["PAGER"] = "cat"
        pb.environment()["GIT_PAGER"] = "cat"
        pb.redirectErrorStream(true)
        val p = pb.start()
        p.inputStream.bufferedReader().readText() // drain so the process can finish
        p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (e: Exception) {
        false
    }

    /**
     * Resolve the command's absolute path (for display / fallback).
     *  - Windows: `cmd /c where` (uses the inherited PATH / PATHEXT).
     *  - Unix: an interactive login shell's `command -v`, so rc-defined PATH is honoured.
     * Returns null if not found.
     */
    fun resolvePath(command: String): String? {
        val cmd = command.trim()
        if (cmd.isEmpty()) return null
        return try {
            val pb = if (SystemInfo.isWindows)
                ProcessBuilder("cmd", "/c", "where ${cmd.replace("\"", "")}")
            else {
                val shell = System.getenv("SHELL")?.let { File(it).name } ?: "bash"
                ProcessBuilder(shell, "-lic", "command -v '${cmd.replace("'", "'\\''")}'")
            }
            pb.redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor(5, TimeUnit.SECONDS)
            // `command -v` / `where` exit non-zero when the command is missing. Checking stdout alone is
            // not enough: `where` prints "INFO: Could not find files..." on failure, and an interactive
            // login shell can print anything from ~/.zshrc / ~/.bash_profile (banners, nvm notices, plugin
            // warnings). Without the exit-code check that noise makes *every* command look installed.
            if (p.exitValue() != 0) return null
            out.ifBlank { null }
        } catch (e: Exception) {
            null
        }
    }
}
