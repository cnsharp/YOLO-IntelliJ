package com.cnsharp.yolo.panel

import com.cnsharp.yolo.Yolo
import com.intellij.navigation.ChooseByNameContributor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ProjectManagerListener
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.util.PsiModificationTracker
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lazily-built, index-invalidated snapshot of the project's own type simple names plus its source-file
 * base names. The terminal hyperlink filters use it to decide which identifiers are worth turning into
 * clickable links. Qualified-name references are gated cheaply from [Snapshot.simple] (a qualified ref is
 * linked when its trailing segment is a known project type); actual resolution stays lazy, on click.
 *
 * Without this gate, the filters' regexes match every capitalized word — `Result`, `OK`, `Error`, or the
 * `Ctrl` in a `Ctrl/C` shortcut notation — and paint it blue even though it is not a project type. Restricting
 * links to types that really exist in the project's content roots (libraries/JDK excluded) cuts that noise
 * down to genuine project references.
 *
 * Names come from the platform's language-agnostic `gotoClassContributor` extension point, which every
 * language plugin implements with its own PSI (Java/Kotlin, Python, C#/Rider, Go, Ruby, PHP, Rust, …). So
 * the snapshot covers all languages the project mixes, with no per-language dependency.
 *
 * IMPORTANT — [snapshot] must never block. The terminal's hyperlink callbacks run on the JediTerm emulator
 * thread *while it holds the `TerminalTextBuffer` lock*. Doing a read action there deadlocks the EDT (it
 * cannot paint the terminal while that lock is held by a thread waiting on a write action) — which is the
 * freeze this plugin used to cause. So [snapshot] returns the last computed value immediately and
 * (re)computes it on a pooled thread under a read action when the PSI/index has changed; until the refresh
 * finishes, the previous (or empty) snapshot is returned so terminal painting is never stalled.
 */
object YoloProjectTypes {

    private val LOG = Logger.getInstance(YoloProjectTypes::class.java)

    /** Header of the per-project on-disk cache of the simple-name set; bumped when the format changes. */
    private const val CACHE_HEADER = "YOLO-TYPES-1"

    /** Upper bound on names loaded from the disk cache (defensive; a real project is far below it). */
    private const val MAX_CACHE_NAMES = 200_000

    /** Source-file extensions we treat as project references for the bare file-name fallback. A curated,
     *  code-oriented subset of [PROGRAMMING_EXT] so a non-source file's base name (e.g. `build`, `README`)
     *  is not accidentally linked. */
    private val SOURCE_FILE_EXT = setOf(
        "kt", "kts", "java", "scala", "sc", "groovy",
        "py", "pyi", "rb", "php", "pl", "pm", "lua",
        "js", "jsx", "mjs", "cjs", "ts", "tsx",
        "go", "rs", "c", "h", "cc", "cpp", "cxx", "hpp", "cs", "m", "mm", "swift", "d", "nim",
        "ex", "exs", "clj", "cljs", "erl", "hs", "ml", "fs", "fsx", "jl", "r",
        "proto", "sol", "graphql", "gql", "dart",
    )

    /** Immutable view of the project's type names; cheap to hold and query within a single line scan. */
    data class Snapshot(
        val simple: Set<String>,
        val files: Set<String> = emptySet(),
        /** Base-name → VirtualFile for the bare source-file fallback (project content roots only). */
        val fileMap: Map<String, VirtualFile> = emptyMap(),
    ) {
        fun containsSimple(name: String): Boolean = name in simple
        fun containsFile(name: String): Boolean = name in files
        /** Resolve a bare source-file base name to its VirtualFile, or null if it is not a project file. */
        fun resolveFile(name: String): VirtualFile? = fileMap[name]
    }

    private class Cache {
        @Volatile var snapshot: Snapshot = Snapshot(emptySet())
        @Volatile var modCount: Long = -1L
        /** True once the on-disk cache has been consulted (first [snapshot] call, any thread). */
        val diskChecked = AtomicBoolean(false)
        val refreshScheduled = AtomicBoolean(false)
    }

    private val caches = ConcurrentHashMap<Project, Cache>()

    init {
        // Prime the snapshot as soon as a project opens (once smart mode is reached), long before an
        // agent could stream its first line. Drop a project's cache when it closes so the map does not
        // leak closed projects.
        ApplicationManager.getApplication().messageBus.connect()
            .subscribe(ProjectManager.TOPIC, object : ProjectManagerListener {
                override fun projectOpened(project: Project) {
                    warm(project)
                }

                override fun projectClosed(project: Project) {
                    caches.remove(project)
                }
            })
        // This object initializes lazily on first use, which may be after projects have already opened.
        warmOpenProjects()
    }

    /** Warms every currently-open project. Called at app start ([com.cnsharp.yolo.YoloAppLifecycleListener])
     *  and from the initializer, so the snapshot is built at project open — not at agent launch. */
    fun warmOpenProjects() {
        ProjectManager.getInstance().openProjects.forEach { warm(it) }
    }

    /**
     * Warms the snapshot for [project] — at project open and again at agent launch. The line filters
     * evaluate each output line exactly once (JediTerm at line-write time, the Reworked Terminal
     * through the console filter pipeline), so a line that arrives before the first build finishes can
     * never get type/member links — e.g. a resumed agent (`codebuddy -r`) replaying history containing
     * bare class names right after launch. Deferred off the EDT and past dumb mode: index queries while
     * indexing is incomplete would return partial results.
     */
    fun warm(project: Project) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            DumbService.getInstance(project).runWhenSmart {
                ApplicationManager.getApplication().executeOnPooledThread {
                    if (!project.isDisposed) runCatching { snapshot(project) }
                }
            }
        }
    }

    /**
     * Returns the most recent project-type snapshot, non-blocking. The first call (and any call after the
     * PSI/index changes) schedules a background refresh; until it completes, the previous — or, before the
     * first build, empty — snapshot is returned. Safe to call from the terminal emulator thread.
     *
     * The very first call also consults a per-project on-disk cache (a synchronous small-file read), so
     * links work on the first output line even when the in-memory build has not finished yet — the case
     * that matters for agents that replay a conversation immediately after launch.
     */
    fun snapshot(project: Project): Snapshot {
        val cache = caches.computeIfAbsent(project) { Cache() }
        if (cache.diskChecked.compareAndSet(false, true)) {
            val loaded = runCatching { loadCache(project) }.getOrNull()
            if (!loaded.isNullOrEmpty() && cache.snapshot.simple.isEmpty()) {
                cache.snapshot = Snapshot(loaded)
            }
        }
        val modCount = PsiModificationTracker.getInstance(project).modificationCount
        if (cache.modCount != modCount && cache.refreshScheduled.compareAndSet(false, true)) {
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    // Skip while indexing or shutting down: contributors return partial/empty data then,
                    // and a degenerate build must never blank a good snapshot. modCount stays stale, so
                    // the next call retries.
                    if (project.isDisposed || DumbService.isDumb(project)) return@executeOnPooledThread
                    @Suppress("DEPRECATION")
                    val built = ReadAction.compute<Snapshot, Exception> { build(project) }
                    if (built.simple.isEmpty() && cache.snapshot.simple.isNotEmpty()) {
                        return@executeOnPooledThread
                    }
                    cache.snapshot = built
                    cache.modCount = modCount
                    runCatching { saveCache(project, built) }
                } catch (e: Exception) {
                    LOG.warn("${Yolo.NAME}: type snapshot build failed", e)
                } finally {
                    cache.refreshScheduled.set(false)
                }
            }
        }
        return cache.snapshot
    }

    /** Per-project on-disk cache location; keyed by the project path so projects do not collide. */
    private fun cacheFile(project: Project): File? {
        val basePath = project.basePath ?: return null
        val digest = MessageDigest.getInstance("MD5").digest(basePath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(File(PathManager.getSystemPath(), "yolo-type-cache"), "$digest.txt")
    }

    /** Simple names only: the file map needs live [VirtualFile]s and is rebuilt with the background build. */
    private fun loadCache(project: Project): Set<String>? {
        val file = cacheFile(project) ?: return null
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (lines.firstOrNull() != CACHE_HEADER) return null
        return lines.asSequence().drop(1)
            .filter { it.isNotBlank() }
            .take(MAX_CACHE_NAMES)
            .toSet()
    }

    private fun saveCache(project: Project, snapshot: Snapshot) {
        val file = cacheFile(project) ?: return
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        // Build the text with a plain StringBuilder: sequenceOf(CACHE_HEADER) compiles to
        // SequencesKt.sequenceOf(Object), a single-element overload absent from the Kotlin stdlib
        // shipped with IDEA 233 — plugin verification reports it as an unresolved method.
        val text = StringBuilder().append(CACHE_HEADER)
        for (name in snapshot.simple) text.append('\n').append(name)
        tmp.writeText(text.toString())
        runCatching {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun build(project: Project): Snapshot {
        // Project type *simple* names, via the language-agnostic goto-class EP (see scopeProjectSimpleNames
        // for why each name is additionally scope-checked before it is admitted to the gate).
        val simple = scopeProjectSimpleNames(project, ChooseByNameContributor.CLASS_EP_NAME.extensionList.toList())
        // Source-file base names (without extension) so Kotlin file facades — top-level-function files with
        // no enclosing class (e.g. `YoloNavigation.kt`) — are still recognized as project references and can
        // be linked to the file. Restricted to content roots and a code-extension allowlist, matching the
        // class collection above.
        val inProject = ProjectRootManager.getInstance(project).fileIndex
        val files = mutableSetOf<String>()
        val fileMap = mutableMapOf<String, VirtualFile>()
        inProject.iterateContent { vf ->
            if (!vf.isDirectory) {
                val ext = vf.extension
                if (ext != null && ext in SOURCE_FILE_EXT) {
                    val base = vf.nameWithoutExtension
                    if (base.isNotEmpty()) {
                        files.add(base)
                        fileMap.putIfAbsent(base, vf)
                    }
                }
            }
            true
        }
        return Snapshot(simple, files, fileMap)
    }
}

/**
 * Collects project-content-root type simple names from the given [contributors] for [project].
 *
 * A name is admitted to the set only if it resolves to a *project-scope* (content-root) item via
 * `getItemsByName(name, name, project, false)` — the same project-only check [resolveType][YoloNavigation]
 * uses on click. This second pass is mandatory: `getNames(project, false)` is SCOPE-BLIND for several
 * language contributors (Java's `AllClassesContributor` returns every indexed class short name — project
 * + libraries + JDK — and ignores the `includeNonProjectItems` flag). Feeding `getNames` straight into the
 * gate links ubiquitous types (`String`, `List`, …) and ordinary capitalized words that merely coincide
 * with a class name somewhere (`Now`, `Wait`, `Result`, …) — the "paint every capitalized word blue"
 * behaviour users report. The extra `getItemsByName` pass restores the "content roots only" gate the
 * filters rely on, while the qualified-name gate still works because a qualified project symbol's trailing
 * segment is now in the set.
 *
 * Pure and side-effect free (takes the contributor list explicitly) so it can be unit-tested with a fake
 * [ChooseByNameContributor] — no live project or indices required. [project] is nullable only to permit
 * that offline test seam; production callers always pass a real project.
 */
fun scopeProjectSimpleNames(project: Project?, contributors: List<ChooseByNameContributor>): Set<String> {
    val simple = mutableSetOf<String>()
    for (contributor in contributors) {
        val names = runCatching { contributor.getNames(project, false) }.getOrNull() ?: continue
        for (name in names) {
            val projectItems = runCatching {
                contributor.getItemsByName(name, name, project, false)
            }.getOrNull()
            if (!projectItems.isNullOrEmpty()) simple.add(name)
        }
    }
    return simple
}
