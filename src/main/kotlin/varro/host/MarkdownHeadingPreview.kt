package varro.host

import com.intellij.openapi.vfs.VirtualFile

/** Optional Markdown plugin service; the registered file editor handles the fallback. */
internal interface MarkdownHeadingPreview {
    fun open(file: VirtualFile, fragment: String): Boolean
}
