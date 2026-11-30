package varro.markdown

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import org.intellij.plugins.markdown.lang.psi.impl.MarkdownHeader
import varro.host.EditorIntegration
import varro.host.MarkdownHeadingPreview

internal class MarkdownHeadingNavigator(private val project: Project) : MarkdownHeadingPreview {
    override fun open(file: VirtualFile, fragment: String): Boolean {
        val app = ApplicationManager.getApplication()
        val offset = app.runReadAction<Int?> {
            val psi = PsiManager.getInstance(project).findFile(file) ?: return@runReadAction null
            PsiTreeUtil.findChildrenOfType(psi, MarkdownHeader::class.java)
                .firstOrNull { it.anchorText == fragment }?.textOffset
        }
        var opened = false
        app.invokeAndWait {
            val editors = FileEditorManager.getInstance(project).openFile(file, true)
            opened = editors.isNotEmpty()
            val composite = editors.filterIsInstance<TextEditorWithPreview>().firstOrNull() ?: return@invokeAndWait
            val editor = composite.textEditor.editor
            if (offset != null) {
                editor.caretModel.moveToOffset(offset.coerceAtMost(editor.document.textLength))
                // An existing preview follows the editor viewport; a new preview starts at the caret.
                editor.scrollingModel.scrollVertically(editor.logicalPositionToXY(editor.caretModel.logicalPosition).y)
            }
            EditorIntegration.showPreview(composite)
        }
        return opened
    }
}
