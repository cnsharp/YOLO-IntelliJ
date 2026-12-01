package com.cnsharp.yolo.panel

import com.intellij.execution.filters.ConsoleFilterProvider
import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.openapi.project.Project
import com.jediterm.terminal.model.hyperlinks.HyperlinkFilter
import com.jediterm.terminal.model.hyperlinks.LinkInfo

/**
 * Brings YOLO's clickable output to IntelliJ console views — which includes the Editor-based
 * Reworked Terminal (libghostty) rendered inside our panel. JediTerm's `HyperlinkFilter` only works
 * on our in-panel JediTerm widget, so the two engines cover each other: JediTerm uses its own
 * filters, the Reworked Terminal uses the platform's console filter pipeline.
 *
 * The platform handles highlighting, hover and clicks; we only supply the ranges and the navigation
 * action, reusing the exact same filters (and therefore patterns) as the JediTerm path.
 *
 * NOTE: `com.intellij.consoleFilterProvider` is a global extension point, so these links also appear
 * in Run/Debug consoles. The patterns are deliberately narrow (file:line, qualified type names,
 * stack frames, URLs), so this is an enhancement rather than a rewrite of other consoles' behaviour.
 */
class YoloConsoleFilterProvider : ConsoleFilterProvider {
    override fun getDefaultFilters(project: Project): Array<Filter> =
        arrayOf(YoloConsoleFilter(project))
}

/**
 * Adapts the JediTerm hyperlink filters to the platform console `Filter` API.
 *
 * [project] and [typesProvider] are nullable/injectable only for offline tests (the underlying
 * filters accept a null project); the extension point always passes the real project.
 */
internal class YoloConsoleFilter(
    project: Project?,
    typesProvider: (Project?) -> YoloProjectTypes.Snapshot = { p ->
        if (p != null) YoloProjectTypes.snapshot(p) else YoloProjectTypes.Snapshot(emptySet(), emptySet())
    },
) : Filter {

    private val dir = project?.basePath ?: System.getProperty("user.home")
    private val wrapState = WrapState()
    private val filters: List<HyperlinkFilter> = listOf(
        FileLinkFilter(project, dir, wrapState),
        MemberLinkFilter(project, wrapState, typesProvider),
        TypeLinkFilter(project, typesProvider, wrapState),
        StackTraceLinkFilter(project, dir, wrapState),
        UrlLinkFilter()
    )

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val lineStart = entireLength - line.length
        if (lineStart < 0) return null
        val items = mutableListOf<Filter.ResultItem>()
        for (filter in filters) {
            val result = runCatching { filter.apply(line) }.getOrNull() ?: continue
            for (item in result.items) {
                val start = lineStart + item.startOffset
                val end = lineStart + item.endOffset
                if (start < lineStart || end > entireLength || start >= end) continue
                items += Filter.ResultItem(start, end, NavigateHyperlinkInfo(item.linkInfo))
            }
        }
        // Keep spans ascending — console/terminal consumers may assume in-order ranges.
        items.sortBy { it.highlightStartOffset }
        return items.takeIf { it.isNotEmpty() }?.let { Filter.Result(it) }
    }
}

/** Adapts JediTerm's [LinkInfo] (a Runnable + navigate-and-hide) to the platform hyperlink API. */
private class NavigateHyperlinkInfo(private val delegate: LinkInfo) : HyperlinkInfo {
    override fun navigate(project: Project) = delegate.navigate()
    override fun includeInOccurenceNavigation(): Boolean = false
}
