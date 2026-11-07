package com.cnsharp.yolo.terminal

import com.cnsharp.yolo.Yolo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.vfs.VirtualFile
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import javax.swing.JComponent
import javax.swing.TransferHandler

/**
 * Enables dragging files (from the OS file manager or the IDE's Project view) onto a terminal: their
 * paths are sent as user input. Works for both engines — the only difference is how text reaches the
 * process, supplied by [sendText] (JediTerm writes to its TTY connector, Reworked Terminal calls
 * `TerminalView.sendText`).
 *
 * Any pre-existing [TransferHandler] (JediTerm's paste, or the Reworked Terminal editor's own drop
 * handling) is preserved by delegating non-file flavors to it. The write is pushed to a pooled thread
 * so a stalled stdin pipe can never block the UI thread.
 */
internal object FileDropSupport {

    private val LOG = Logger.getInstance(FileDropSupport::class.java)

    fun install(component: JComponent, sendText: (String) -> Unit) {
        val delegate = component.transferHandler
        component.transferHandler = object : TransferHandler() {
            override fun canImport(support: TransferSupport): Boolean =
                support.isDataFlavorSupported(DataFlavor.javaFileListFlavor) ||
                    virtualFileFlavor(support.transferable) != null ||
                    (delegate?.canImport(support) ?: false)

            override fun importData(support: TransferSupport): Boolean {
                if (support.isDataFlavorSupported(DataFlavor.javaFileListFlavor) ||
                    virtualFileFlavor(support.transferable) != null
                ) {
                    val text = extractDroppedPaths(support.transferable)
                        .takeIf { it.isNotEmpty() }
                        ?.joinToString(" ") { quotePath(it) }
                    if (text != null) {
                        ApplicationManager.getApplication().executeOnPooledThread {
                            runCatching { sendText(text) }
                                .onFailure { LOG.warn("${Yolo.NAME}: failed to insert dropped file path", it) }
                        }
                    }
                    return true
                }
                return delegate?.importData(support) ?: false
            }
        }
    }

    /**
     * The IDE's Project-view drag advertises a `VirtualFile` (array) flavor. Its holder class
     * (`com.intellij.ide.DataFlavors`) is not on the plugin's compile classpath, so we match the flavor
     * by its representation class instead of referencing the constant.
     */
    private fun virtualFileFlavor(transferable: Transferable): DataFlavor? =
        transferable.transferDataFlavors.firstOrNull { flavor ->
            val rc = runCatching { flavor.representationClass }.getOrNull()
            rc == VirtualFile::class.java || rc == Array<VirtualFile>::class.java
        }

    /** Pull file paths from a drop, accepting both OS file drags and IDE-internal VirtualFile drags. */
    private fun extractDroppedPaths(transferable: Transferable): List<String> {
        runCatching {
            (transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>)
                ?.filterIsInstance<File>()?.map { it.absolutePath }
        }.getOrNull()?.let { if (it.isNotEmpty()) return it }

        virtualFileFlavor(transferable)?.let { flavor ->
            runCatching { transferable.getTransferData(flavor) }
                .getOrNull()
                ?.let { data ->
                    val paths = when (data) {
                        is Array<*> -> data.filterIsInstance<VirtualFile>().map { it.path }
                        is List<*> -> data.filterIsInstance<VirtualFile>().map { it.path }
                        else -> emptyList()
                    }
                    if (paths.isNotEmpty()) return paths
                }
        }

        return emptyList()
    }

    /** Quote a path that contains whitespace so the agent's input treats it as one argument. */
    private fun quotePath(path: String): String =
        if (path.any { it.isWhitespace() }) "\"$path\"" else path
}
