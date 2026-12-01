package com.cnsharp.yolo.terminal

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.util.Key

/**
 * Reflective access to the action-popup inline-button keys. They are public API on new IDEs
 * (`ActionUtil` fields, no `@ApiStatus.Internal`) but do not exist on older ones — 2023.3's
 * `ActionUtil` has neither field — so everything here stays by-name and resolves to null there:
 *
 *  - [INLINE_ACTIONS] (2024.1+): actions rendered as clickable icon buttons at the right side of a
 *    popup item. Rendering needs the New UI (the only UI from 2024.2 on).
 *  - [ALWAYS_VISIBLE] (2024.3+): per inline action, keeps its button visible without hovering the
 *    row; before that, inline buttons only appear on the hovered/selected row.
 */
internal object InlineActionKeys {

    val INLINE_ACTIONS: Key<List<AnAction>>? = key("INLINE_ACTIONS")
    val ALWAYS_VISIBLE: Key<Boolean>? = key("ALWAYS_VISIBLE_INLINE_ACTION")

    /** Stamps the always-visible flag onto an inline action's presentation when the key exists. */
    fun stampAlwaysVisible(presentation: Presentation) {
        ALWAYS_VISIBLE?.let { presentation.putClientProperty(it, true) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> key(name: String): Key<T>? = runCatching {
        Class.forName("com.intellij.openapi.actionSystem.ex.ActionUtil")
            .getField(name).get(null) as? Key<T>
    }.getOrNull()
}
