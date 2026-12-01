package com.cnsharp.yolo.panel

import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.GotoClassContributor
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import java.io.File

/**
 * Shared, public-API-only navigation helpers reused by the terminal [com.jediterm.terminal.model.hyperlinks.HyperlinkFilter]s.
 * Keeping them in one place avoids duplicating file-open / type-resolution logic across filters.
 *
 * Type resolution is **language-agnostic**: it goes through the platform's `gotoClassContributor`
 * extension point, which every language plugin implements with its own PSI (Java/Kotlin, Python, C# via
 * Rider's ReSharper protocol, Go, Ruby, PHP, Rust, JS/TS, …). So a single code path links types in any
 * supported IDE — no per-language dependency or reflection.
 */

/** Separators a qualified type name may use across languages (Java/C#/Python/Go `.`, Rust/Ruby `::`, PHP `\`). */
internal val QUALIFIED_SEPARATORS = charArrayOf('.', ':', '\\')

/** True when [name] contains any qualified-name separator (i.e. it is a qualified, not simple, name). */
internal fun isQualifiedName(name: String): Boolean = QUALIFIED_SEPARATORS.any { it in name }

/** Normalize a qualified name to a canonical dotted form so names from different languages compare equal. */
internal fun normalizeTypeName(name: String): String = name.replace('\\', '.').replace("::", ".")

/** Last segment of a (possibly qualified) type name, in any language's separator convention. */
internal fun lastTypeNameSegment(name: String): String {
    val idx = name.indexOfLast { it in QUALIFIED_SEPARATORS }
    return if (idx < 0) name else name.substring(idx + 1)
}

/**
 * Open a file in the IDE editor at the given 1-based line/column (converted to 0-based internally).
 *
 * Callable from any thread: the VFS lookup runs on a pooled thread under a read action and only the
 * editor opening is posted to the EDT. (Link clicks run on a pooled thread — see [yoloHyperlink].)
 */
internal fun openFileAt(project: Project, file: File, line: Int?, column: Int?) {
    ApplicationManager.getApplication().executeOnPooledThread {
        @Suppress("DEPRECATION")
        val vFile = ReadAction.compute<VirtualFile?, Exception> {
            LocalFileSystem.getInstance().findFileByIoFile(file)
        } ?: return@executeOnPooledThread
        openVFileAt(project, vFile, line, column)
    }
}

/** Open a resolved [VirtualFile] at the given 1-based line/column; only the editor opening runs on the EDT. */
private fun openVFileAt(project: Project, vFile: VirtualFile, line: Int?, column: Int?) {
    @Suppress("DEPRECATION")
    val descriptor = ReadAction.compute<OpenFileDescriptor, Exception> {
        // OpenFileDescriptor uses 0-based line/column; agent output is 1-based.
        OpenFileDescriptor(project, vFile, (line ?: 1) - 1, (column ?: 1) - 1)
    }
    ApplicationManager.getApplication().invokeLater {
        // Avoid FileEditorManager.Companion: compiled against the 263 SDK, Kotlin links that
        // companion (263-only), which is absent on <=262 and fails binary compatibility.
        project.getService(FileEditorManager::class.java).openTextEditor(descriptor, true)
    }
}

/**
 * Resolve a (possibly qualified) type name to a navigatable element, searching every language's class
 * contributor. Returns null if no project class matches.
 *
 * Runs its own read action, so callable from any thread (link clicks resolve on a pooled thread).
 * Tolerant of contributors that throw or return empty while their index/backend is still warming up
 * (e.g. Rider's ReSharper-backed C# contributor) — those are simply skipped so the terminal never blocks.
 */
internal fun resolveType(project: Project, name: String): NavigationItem? {
    @Suppress("DEPRECATION")
    return ReadAction.compute<NavigationItem?, Exception> { doResolveType(project, name) }
}

private fun doResolveType(project: Project, name: String): NavigationItem? {
    val target = normalizeTypeName(name)
    val lastSeg = lastTypeNameSegment(name)
    val qualifiedQuery = isQualifiedName(name)
    for (contributor in ChooseByNameContributor.CLASS_EP_NAME.extensionList) {
        // Fast pre-filter: skip contributors that don't even know the trailing simple name.
        val knownNames = runCatching { contributor.getNames(project, false) }.getOrNull() ?: continue
        if (lastSeg !in knownNames) continue
        val items = runCatching {
            contributor.getItemsByName(lastSeg, lastSeg, project, false)
        }.getOrNull() ?: continue
        for (item in items) {
            val qn = (contributor as? GotoClassContributor)?.getQualifiedName(item)
            if (qn != null) {
                // Exact or separator-normalized qualified match.
                if (qn == name || normalizeTypeName(qn) == target) return item
                // Simple-name query: match by the item's simple (last) segment.
                if (!qualifiedQuery && lastTypeNameSegment(qn) == name) return item
            } else if (!qualifiedQuery) {
                // Contributor without a qualified name still satisfies a simple-name query.
                return item
            }
        }
    }
    return null
}

/**
 * Navigate to a resolved [NavigationItem] (opens its editor / declaration).
 *
 * Callable from any thread; the navigation itself is posted to the EDT (required for opening editors).
 */
internal fun openNavigationItem(item: NavigationItem) {
    ApplicationManager.getApplication().invokeLater {
        if (item.canNavigate()) item.navigate(true)
    }
}

/**
 * Resolve a type name and open its source file at a specific 1-based [line] (and optional 1-based [col]).
 * Used by the `TypeName:line` branch of [TypeLinkFilter] so an agent citation like
 * `DeductPaymentServiceImpl:182` lands on that line rather than the class declaration.
 *
 * Callable from any thread: resolution runs under a read action, the editor opening is posted to the
 * EDT by [openVFileAt]. No-op when the type doesn't resolve or has no backing file (e.g. a synthetic
 * symbol).
 */
internal fun openTypeAtLine(project: Project, name: String, line: Int, col: Int?) {
    val item = resolveType(project, name) ?: return
    val psi = item as? PsiElement ?: return
    @Suppress("DEPRECATION")
    val vf = ReadAction.compute<VirtualFile?, Exception> { psi.containingFile?.virtualFile } ?: return
    openVFileAt(project, vf, line, col)
}

/**
 * Best-effort member resolution: given a resolved class element and a member name, find the member symbol
 * (method / field / inner class) via the language-agnostic `gotoSymbolContributor` EP and return it as a
 * navigatable item.
 *
 * A candidate is accepted when it is declared in the class's own file — the common case, where the member is
 * part of the class itself — or when the class *inherits* it, i.e. the candidate's owning class is the
 * resolved class or one of its superclasses / interfaces. The inheritance case matters for `…ServiceImpl`
 * classes, whose methods are frequently declared only on an interface: requiring a same-file match made
 * those references fall back to opening the class instead of the method.
 *
 * Returns null if no candidate matches — the caller then navigates to the class declaration instead.
 *
 * Runs its own read action, so callable from any thread (link clicks resolve on a pooled thread).
 */
internal fun resolveMember(project: Project, classItem: NavigationItem, member: String): NavigationItem? {
    @Suppress("DEPRECATION")
    return ReadAction.compute<NavigationItem?, Exception> { doResolveMember(project, classItem, member) }
}

private fun doResolveMember(project: Project, classItem: NavigationItem, member: String): NavigationItem? {
    val psi = classItem as? PsiElement ?: return null
    val classFile = psi.containingFile?.virtualFile
    val classSimple = lastTypeNameSegment(classItem.name ?: "")
    var inherited: NavigationItem? = null
    for (contributor in ChooseByNameContributor.SYMBOL_EP_NAME.extensionList) {
        val items = runCatching {
            contributor.getItemsByName(member, member, project, false)
        }.getOrNull() ?: continue
        for (item in items) {
            val itemFile = (item as? PsiElement)?.containingFile?.virtualFile
            // Best match: a symbol declared in the class's own file, i.e. part of the class itself.
            if (itemFile != null && itemFile == classFile) return item
            // Otherwise keep a candidate whose declaring type is related to the class — the usual
            // `XxxImpl` / `Xxx` (interface or base class) pair. Those members are inherited by the class,
            // and without this the reference would fall back to opening the class instead of the method.
            if (inherited == null && itemFile != null &&
                isRelatedTypeName(classSimple, itemFile.nameWithoutExtension)
            ) {
                inherited = item
            }
        }
    }
    return inherited
}

/**
 * True when the two type (file) names look like a class and the interface / base class it implements — one
 * name starts with the other (`LoanOrderServiceImpl` vs `LoanOrderService`). Used only as a fallback when no
 * same-file member matched, so it can never override an exact hit.
 */
private fun isRelatedTypeName(a: String, b: String): Boolean =
    a.isNotEmpty() && b.isNotEmpty() && (a.startsWith(b) || b.startsWith(a))
