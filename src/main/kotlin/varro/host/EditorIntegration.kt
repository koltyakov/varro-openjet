package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.fileEditor.impl.HTMLEditorProvider
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.testFramework.LightVirtualFile
import com.intellij.diff.DiffContentFactory as DiffFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFileManager
import varro.protocol.Json
import varro.protocol.str
import varro.server.WorkspacePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference

/**
 * IDE-side actions the webview asks for: opening files, diffs and read-only tool
 * output, picking files, and searching the project.
 *
 * Port of the editor-facing parts of `sidebar-provider-actions.ts`,
 * `file-search-service.ts`, `session-diff-document-provider.ts` and
 * `tool-output-document-provider.ts`.
 */
class EditorIntegration(private val project: Project) {

    private val log = logger<EditorIntegration>()

    private fun projectRoot(): String? = project.guessProjectDir()?.path ?: project.basePath

    // --- Opening --------------------------------------------------------------

    /** Host-computed config paths can be outside project roots and are not file-citation searches. */
    fun openConfiguration(path: Path, locate: (String) -> Int? = { null }): Boolean {
        var opened = false
        ApplicationManager.getApplication().invokeAndWait {
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: error("OpenCode configuration is not available at $path")
            require(!file.isDirectory) { "OpenCode configuration is a directory: $path" }
            // The open document can be newer than the file.
            val offset = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file)?.text?.let(locate)
            opened = if (offset == null) FileEditorManager.getInstance(project).openFile(file, true).isNotEmpty()
                else FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, file, offset), true) != null
        }
        return opened
    }

    /**
     * Opens a path in the editor.
     *
     * @return `"opened"`, `"unavailable"` or `"cancelled"`, which is what the webview's
     *   `openPathWithResult` promise resolves to.
     */
    fun openPath(path: String, line: Int?, kind: String?, endLine: Int? = null, sessionDirectory: String? = null,
        isCancelled: () -> Boolean = { false }, exact: Boolean = false, fragment: String? = null,
        workspaceDiff: Boolean = false): String {
        return try {
            val roots = workspaceRoots()
            if (workspaceDiff) {
                val base = sessionDirectory ?: roots.firstOrNull()
                val file = (base?.let { Path.of(it).resolve(path) } ?: Path.of(path)).normalize()
                var opened = false
                ApplicationManager.getApplication().invokeAndWait {
                    if (!isCancelled()) opened = try {
                        WorkspaceDiff.open(project, file)
                    } catch (_: NoClassDefFoundError) {
                        // A product without the optional VCS classes can still open the file.
                        false
                    }
                }
                if (opened) return "opened"
            }
            val matches = FileReferences.resolve(path, sessionDirectory, roots, exactOnly = exact, excluded = { candidate ->
                ApplicationManager.getApplication().runReadAction<Boolean> {
                    LocalFileSystem.getInstance().findFileByNioFile(candidate)?.let {
                        ProjectFileIndex.getInstance(project).isExcluded(it)
                    } == true
                }
            }, cancelled = isCancelled)
            if (matches.isEmpty()) return "unavailable"
            if (isCancelled()) return "cancelled"
            val selected = if (matches.size == 1) matches.single() else chooseReference(path, matches, sessionDirectory ?: roots.firstOrNull())
                ?: return "cancelled"
            if (isCancelled()) return "cancelled"
            openResolvedPath(selected.toString(), line, kind, endLine, fragment)
        } catch (_: java.util.concurrent.CancellationException) {
            "cancelled"
        } catch (failure: Exception) {
            log.warn("Failed to open file $path", failure)
            "unavailable"
        }
    }

    internal fun workspaceRoots(): List<String> = ApplicationManager.getApplication().runReadAction<List<String>> {
        (listOfNotNull(projectRoot()) + com.intellij.openapi.roots.ProjectRootManager.getInstance(project).contentRoots.map { it.path }).distinct()
    }

    private fun chooseReference(path: String, matches: List<Path>, root: String?): Path? {
        var selected: Path? = null
        ApplicationManager.getApplication().invokeAndWait {
            val choices = com.intellij.openapi.ui.ComboBox(matches.map {
                WorkspacePaths.relativeWithin(it.toString(), root) ?: it.toString()
            }.toTypedArray())
            val dialog = object : com.intellij.openapi.ui.DialogWrapper(project) {
                init { title = "Choose a File for $path"; init() }
                override fun createCenterPanel(): javax.swing.JComponent = choices
            }
            if (dialog.showAndGet()) selected = matches[choices.selectedIndex]
        }
        return selected
    }

    private fun openResolvedPath(path: String, line: Int?, kind: String?, endLine: Int?, fragment: String?): String {
        val file = resolve(path) ?: return "unavailable"
        if (fragment != null) {
            if (file.isDirectory) return "unavailable"
            try {
                when (FileReferences.fragmentKind(file.name)) {
                    FileReferences.FragmentKind.MARKDOWN ->
                        if (project.getService(MarkdownHeadingPreview::class.java)?.open(file, fragment) == true) return "opened"
                    FileReferences.FragmentKind.HTML -> if (com.intellij.ui.jcef.JBCefApp.isSupported()) {
                        val url = FileReferences.htmlPreviewUrl(file.toNioPath(), fragment)
                        var opened = false
                        ApplicationManager.getApplication().invokeAndWait {
                            opened = HTMLEditorProvider.openEditor(project, file.name, HTMLEditorProvider.Request.url(url)) != null
                        }
                        if (opened) return "opened"
                    }
                    null -> return "unavailable"
                }
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log.warn("Preview unavailable for $path; opening its registered editor", failure)
            }
        }
        var result = "unavailable"
        ApplicationManager.getApplication().invokeAndWait {
            result = when {
                file.isDirectory -> {
                    // A directory has no editor; revealing it in the Project view is
                    // the closest equivalent to VS Code's reveal-in-explorer.
                    com.intellij.ide.projectView.ProjectView.getInstance(project).select(null, file, true)
                    "opened"
                }
                kind == "directory" -> "unavailable"
                else -> {
                    val manager = FileEditorManager.getInstance(project)
                    openResponseFile(line,
                        openRegistered = { manager.openFile(file, true).isNotEmpty() },
                        openAtLine = { zeroBasedLine ->
                            val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file)
                            val range = FileReferences.lineRange(zeroBasedLine + 1, endLine, document?.lineCount ?: 1)
                            val editor = manager.openTextEditor(OpenFileDescriptor(project, file, range.first, 0), true)
                            editor?.let {
                                val start = it.document.getLineStartOffset(range.first)
                                it.caretModel.moveToOffset(start)
                                it.selectionModel.setSelection(start, if (endLine == null) start else it.document.getLineEndOffset(range.last))
                            }
                            editor?.scrollingModel?.scrollToCaret(ScrollType.CENTER)
                            editor != null || manager.isFileOpen(file)
                        },
                    )
                }
            }
        }
        return result
    }

    /**
     * Opens arbitrary tool text in a read-only tab. The webview clamps long tool
     * output rather than scrolling it in place, so this is the escape hatch to the
     * full text.
     */
    fun openText(content: String, title: String, language: String?, previewOnly: Boolean = false) {
        ApplicationManager.getApplication().invokeLater {
            val fileType = openTextFileType(language)
            val file = LightVirtualFile(sanitizeTitle(title), fileType, content).apply {
                isWritable = false
            }
            val editors = FileEditorManager.getInstance(project).openFile(file, true)
            if (previewOnly) editors.filterIsInstance<TextEditorWithPreview>().forEach(::showPreview)
        }
    }

    /** Opens a two-sided diff for a file change reported by a session. */
    fun openDiff(path: String, before: String, after: String, title: String) {
        ApplicationManager.getApplication().invokeLater {
            val factory = DiffFactory.getInstance()
            val fileType = FileTypeManager.getInstance().getFileTypeByFileName(Paths.get(path).fileName.toString())
            val request = SimpleDiffRequest(
                title,
                factory.create(project, before, fileType),
                factory.create(project, after, fileType),
                "Before",
                "After",
            )
            DiffManager.getInstance().showDiff(project, request)
        }
    }

    /**
     * Writes a completed plan into the project's OpenCode plans directory and
     * opens it, so the user can keep or edit it independently of the session.
     */
    fun openPlanDocument(content: String, title: String?): String? {
        val root = projectRoot() ?: return null
        val name = buildString {
            append(java.time.LocalDate.now())
            append('-')
            append(sanitizeTitle(title ?: "plan").replace(Regex("""[^A-Za-z0-9._-]+"""), "-").trim('-').lowercase())
            if (!endsWith(".md")) append(".md")
        }
        val target = Paths.get(root, ".opencode", "plans", name)
        return runCatching {
            Files.createDirectories(target.parent)
            Files.writeString(target, content)
            VfsUtil.markDirtyAndRefresh(false, false, false, target.toFile())
            openPath(target.toString(), null, "file")
            target.toString()
        }.onFailure { log.warn("Failed to write plan document", it) }.getOrNull()
    }

    // --- Picking and reading --------------------------------------------------

    fun pickFile(): JsonObject? {
        val result = AtomicReference<JsonObject?>(null)
        ApplicationManager.getApplication().invokeAndWait {
            val descriptor = FileChooserDescriptorFactory.createSingleFileOrFolderDescriptor()
                .withTitle("Add to Varro Context")
            val chosen = FileChooser.chooseFile(descriptor, project, project.guessProjectDir())
            if (chosen != null) {
                result.set(
                    Json.obj(
                        "path" to chosen.path,
                        "workspaceDirectory" to projectRoot(),
                    ),
                )
            }
        }
        return result.get()
    }

    /**
     * Reads a file the webview names. Like upstream's `restrictToWorkspace`,
     * the path must resolve, after following links, inside an open project
     * root, so the page is never a read primitive for arbitrary local files.
     */
    fun readWorkspaceFile(path: String): JsonObject? {
        val verified = resolveWithinRoots(path, workspaceRoots()) ?: return null
        if (Files.isDirectory(verified)) return null
        val size = runCatching { Files.size(verified) }.getOrNull() ?: return null
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(verified) ?: return null
        if (size > MAX_READ_BYTES) {
            return Json.obj("path" to file.path, "truncated" to true, "content" to "")
        }
        val content = runCatching { VfsUtil.loadText(file) }.getOrNull() ?: return null
        return Json.obj(
            "path" to file.path,
            "relativePath" to (WorkspacePaths.relativeWithin(file.path, projectRoot()) ?: file.name),
            "content" to content,
            "truncated" to false,
        )
    }

    fun resolveWorkspacePath(path: String): JsonObject? = describeWithinRoots(path, workspaceRoots(), projectRoot())

    /**
     * Resolves a possibly relative path against the project root. The webview
     * sends both absolute paths (from tool output) and workspace-relative ones
     * (from user typing), so both have to work.
     */
    fun resolve(path: String): VirtualFile? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return null
        val candidate = Paths.get(trimmed).let { parsed ->
            if (parsed.isAbsolute) parsed else projectRoot()?.let { Paths.get(it).resolve(parsed) } ?: parsed
        }.normalize()
        return LocalFileSystem.getInstance().refreshAndFindFileByPath(candidate.toString().replace('\\', '/'))
            ?: VirtualFileManager.getInstance().findFileByUrl("file://$candidate")
    }

    // --- Search ---------------------------------------------------------------

    /**
     * Ranked file search for the composer's `@` picker.
     *
     * Uses project VFS entries without reading file contents or waiting for smart mode.
     * Non-blocking read actions yield to writes; newer queries cancel older scans.
     */
    fun searchFiles(query: String, limit: Int, isCancelled: () -> Boolean = { false }): JsonArray {
        val root = projectRoot()
        val normalized = query.trim().lowercase()
        val results = JsonArray()

        val files = try {
            com.intellij.openapi.application.ReadAction.nonBlocking<List<VirtualFile>> {
                if (normalized.isEmpty()) {
                    recentFiles()
                } else {
                    val ranked = FileSearch<VirtualFile>(normalized, limit, isCancelled)
                    // The project file index also works during indexing and excludes library/excluded roots.
                    ProjectFileIndex.getInstance(project).iterateContent { file ->
                        com.intellij.openapi.progress.ProgressManager.checkCanceled()
                        if (isCancelled()) throw java.util.concurrent.CancellationException("File search superseded")
                        if (!file.isDirectory && file.isValid) {
                            ranked.offer(file, WorkspacePaths.relativeWithin(file.path, root) ?: file.path)
                        }
                        true
                    }
                    ranked.results()
                }
            }.expireWith(project).expireWhen(isCancelled)
                .submit(com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService()).get()
        } catch (failure: Exception) {
            if (isCancelled() || failure is com.intellij.openapi.progress.ProcessCanceledException ||
                failure is java.util.concurrent.CancellationException) throw java.util.concurrent.CancellationException("File search cancelled")
            log.warn("File search failed", failure)
            emptyList()
        }

        files.take(limit.coerceIn(1, 100)).forEach { file ->
            results.add(
                Json.obj(
                    "path" to file.path,
                    "relativePath" to (WorkspacePaths.relativeWithin(file.path, root) ?: file.name),
                    "type" to if (file.isDirectory) "directory" else "file",
                ),
            )
        }
        return results
    }

    private fun recentFiles(): List<VirtualFile> =
        com.intellij.openapi.fileEditor.impl.EditorHistoryManager.getInstance(project)
            .fileList
            .filter { it.isValid && !it.isDirectory && it.isInLocalFileSystem }

    /**
     * Highlighting for a language hint: a VS Code language ID, a code-fence tag, or
     * the lowercase IntelliJ file type name sent with editor text. Unregistered
     * hints open as plain text, matching upstream's `tool-output-document-provider.ts`.
     */
    private fun openTextFileType(language: String?): FileType {
        if (language == null || language.equals("plaintext", ignoreCase = true)) return PlainTextFileType.INSTANCE
        val manager = FileTypeManager.getInstance()
        val usable = { type: FileType -> type.takeUnless { it == FileTypes.UNKNOWN || it.isBinary } }
        return openTextExtension(language)?.let { usable(manager.getFileTypeByExtension(it)) }
            ?: manager.registeredFileTypes.firstOrNull { it.name.equals(language, ignoreCase = true) }?.let(usable)
            ?: usable(manager.getFileTypeByExtension(language.lowercase()))
            ?: PlainTextFileType.INSTANCE
    }

    private fun sanitizeTitle(title: String): String =
        title.replace(Regex("""[\\/:*?"<>|]"""), "-").take(120).ifBlank { "varro" }

    companion object {
        internal fun showPreview(editor: TextEditorWithPreview) {
            val state = editor.getState(FileEditorStateLevel.FULL) as? TextEditorWithPreview.MyFileEditorState ?: return
            // Apply a per-editor state without changing the user's global Markdown layout.
            editor.setState(TextEditorWithPreview.MyFileEditorState(
                TextEditorWithPreview.Layout.SHOW_PREVIEW,
                state.firstState, state.secondState, state.isVerticalSplit,
            ))
        }

        private const val MAX_READ_BYTES = 2L * 1024 * 1024

        /** Shape of a VS Code language ID, from upstream `webview-message.ts`. */
        private val OPEN_TEXT_LANGUAGE_ID = Regex("^[A-Za-z0-9][\\w.+#-]{0,39}$")

        /** VS Code language IDs whose IntelliJ file type is found by extension rather than name. */
        private val OPEN_TEXT_EXTENSIONS = mapOf(
            "markdown" to "md", "shellscript" to "sh", "bash" to "sh", "zsh" to "sh",
            "javascript" to "js", "javascriptreact" to "jsx", "typescript" to "ts", "typescriptreact" to "tsx",
            "python" to "py", "ruby" to "rb", "rust" to "rs", "csharp" to "cs", "powershell" to "ps1",
        )

        /**
         * Language hint for `vscode/open-text`. A bad hint costs highlighting, not the
         * click that asked to open the text, so a malformed one becomes `plaintext`.
         */
        internal fun openTextLanguage(payload: JsonObject?): String? {
            val raw = payload?.get("language")
            if (raw == null || raw.isJsonNull) return null
            val value = payload.str("language")
            return if (value != null && OPEN_TEXT_LANGUAGE_ID.matches(value)) value else "plaintext"
        }

        internal fun openTextExtension(language: String): String? = OPEN_TEXT_EXTENSIONS[language.lowercase()]

        /**
         * Canonical path of [input] when it lies inside one of [roots] after
         * following links, or `null`. Raw `..` segments are refused outright, a
         * relative path is tried against each root in order, and an absolute one
         * must already sit inside a root. Mirrors upstream `resolvePath` with
         * `restrictToWorkspace` and sibling workspace folders allowed.
         */
        internal fun resolveWithinRoots(input: String, roots: List<String>): Path? {
            val trimmed = input.trim()
            if (trimmed.isEmpty() || trimmed.indexOf('\u0000') >= 0) return null
            if (trimmed.replace('\\', '/').split('/').contains("..")) return null
            val parsed = runCatching { Paths.get(trimmed) }.getOrNull() ?: return null
            val realRoots = roots.mapNotNull { root -> runCatching { Paths.get(root).toRealPath() }.getOrNull() }
            val candidates = if (parsed.isAbsolute) listOf(parsed) else realRoots.map { it.resolve(parsed) }
            for (candidate in candidates) {
                val real = runCatching { candidate.normalize().toRealPath() }.getOrNull() ?: continue
                if (realRoots.any { real.startsWith(it) }) return real
            }
            return null
        }

        /** A file or folder named in a paste, or `null` when there is none: names like `@team/pkg` look the same. */
        internal fun describeWithinRoots(input: String, roots: List<String>, projectRoot: String?): JsonObject? {
            val real = resolveWithinRoots(input, roots) ?: return null
            val path = real.toString().replace(java.io.File.separatorChar, '/')
            val root = projectRoot?.let { runCatching { Paths.get(it).toRealPath().toString() }.getOrNull() }
            return Json.obj(
                "path" to path,
                "relativePath" to (WorkspacePaths.relativeWithin(path, root) ?: path),
                "type" to if (Files.isDirectory(real)) "directory" else "file",
            )
        }

        /** No line target means the registered image, PDF or custom editor owns the file. */
        internal fun openResponseFile(line: Int?, openRegistered: () -> Boolean, openAtLine: (Int) -> Boolean): String {
            val opened = if (line != null && line > 0) openAtLine(line - 1) else openRegistered()
            return if (opened) "opened" else "unavailable"
        }
    }
}
