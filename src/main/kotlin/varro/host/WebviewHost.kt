package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefJSQuery
import varro.protocol.Json
import varro.protocol.bool
import varro.protocol.int
import varro.protocol.long
import varro.protocol.obj
import varro.protocol.str
import varro.settings.VarroSettings
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.network.CefRequest
import java.util.concurrent.atomic.AtomicBoolean
import java.awt.Point
import java.awt.datatransfer.StringSelection
import javax.swing.JComponent

/**
 * Hosts the Varro webview in a JCEF browser and implements the host side of its
 * bridge.
 *
 * This is the JetBrains replacement for `src/extension/webview-session.ts` plus
 * `sidebar-provider-bridge.ts`. The contract it has to satisfy is narrow:
 *
 *   webview -> host   one JSON string per message, via `JBCefJSQuery`
 *   host -> webview   `window.__varroReceive(payload)`, which the bridge shim
 *                     re-dispatches as the `message` event the webview listens for
 *
 * @param initialStateProvider builds the boot snapshot. Called on every (re)load
 *   so a reload always starts from current state rather than a stale copy.
 * @param viewStateProvider last persisted `vscode.getState()` snapshot.
 * @param onMessage receives parsed webview messages.
 * @param draftImages reads the pasted images saved for one of this view's drafts.
 */
class WebviewHost(
    private val project: Project,
    val surface: Surface,
    val viewId: String,
    private val initialStateProvider: () -> JsonObject,
    private val viewStateProvider: () -> JsonObject,
    /** The second value tells whether the page that sent the message is still on screen. */
    private val onMessage: (JsonObject, isOnScreen: () -> Boolean) -> Unit,
    private val onReadinessChanged: () -> Unit = {},
    draftImages: (key: String?) -> com.google.gson.JsonArray,
) : Disposable {

    enum class Surface(val id: String) { SIDEBAR("sidebar"), EDITOR("editor") }

    private val log = logger<WebviewHost>()
    private val metrics = HostBridgeMetrics.configured(surface.id)

    private val browser: JBCefBrowser = JcefBrowserFactory.create()

    private val jsQuery: JBCefJSQuery = JBCefJSQuery.create(browser as com.intellij.ui.jcef.JBCefBrowserBase)

    /**
     * Messages produced before the document finished loading. `executeJavaScript`
     * against a document that has not evaluated the bridge shim yet is silently
     * dropped, and the host starts pushing status and context the moment the
     * server comes up - which is routinely before the first paint.
     */
    private val outbound = WebviewOutbox(
        schedule = { task -> com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService()
            .schedule(task, 8, java.util.concurrent.TimeUnit.MILLISECONDS) },
        send = ::sendNow,
        resynchronize = { ApplicationManager.getApplication().invokeLater { if (!disposed.get()) reload() } },
    )

    private val ready = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)
    private val windowChatThemeReversed = AtomicBoolean(VarroSettings.getInstance().windowChatThemeReversed)
    private val chatFocused = AtomicBoolean(false)
    private val composerFocused = AtomicBoolean(false)
    private var postedAttention: JsonObject? = null
    private val messages = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "Varro messages $viewId").apply { isDaemon = true }
    }
    private val tasks = ViewTasks()
    internal val drafts = DraftAttachments(::post, draftImages)
    internal val starters = StarterWatch(project) { post("starters/update", it) }

    fun runTask(latest: Boolean = false, work: (() -> Boolean) -> Unit) = tasks.submit(latest, work)

    val component: JComponent get() = browser.component
    val isReady: Boolean get() = ready.get() && !disposed.get()
    private val presence = ViewPresence { isReady && component.isShowing }
    val isAutomationReady: Boolean get() = PermissionAutomationLease.eligible(isReady, surface == Surface.EDITOR, component.isShowing)

    init {
        // Retain hidden editor documents and requests, but transfer automatic work to a visible view.
        component.addHierarchyListener { event ->
            if (event.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && !disposed.get()) {
                if (!component.isShowing) presence.left()
                onReadinessChanged()
                postAttention()
                // Hiding a tool window does not always reach the page, so tell a loaded view that it
                // is back. It then shows output it missed at once. A loading view reads that itself.
                if (component.isShowing && isReady) post("view/shown")
            }
        }
        ViewAttention.getInstance().listen(this, ::postAttention)
        Disposer.register(this, browser)
        installMessageChannel()
        installAssetHandler()
        installLoadHandler()
        installThemeListeners()
        varro.actions.DraftStartShortcut.install(component, this, { composerFocused.get() && isReady && component.isShowing }) {
            post("host/draft-start")
        }
        ProjectFileDropTarget.install(browser.component, this,
            canDropDatabase = { project.getService(DatabaseContextSource::class.java)?.canDrop(it) == true },
            databaseDrop = { attached ->
                project.getService(DatabaseContextSource::class.java)?.captureDrop(attached)?.takeIf { it.isNotEmpty() }?.let { snapshots ->
                    Json.message("files/drop-content", Json.obj("files" to snapshots.map(AttachmentStore::databaseContent)))
                }
            },
        ) { message ->
            dispatchMessage(message)
        }
        browser.jbCefClient.addDragHandler({ cefBrowser, data, _ ->
            val paths = JcefDragFiles.paths(data)
            cefBrowser.executeJavaScript("window.__varroNativeDropPaths = ${Json.stringify(paths)};", WebviewAssets.INDEX_URL, 0)
            false
        }, browser.cefBrowser)
    }

    // --- webview -> host ------------------------------------------------------

    private fun installMessageChannel() {
        jsQuery.addHandler { raw ->
            if (!disposed.get()) {
                val parsed = runCatching { Json.parse(raw) }.getOrNull()
                val envelope = if (parsed != null && parsed.isJsonObject) parsed.asJsonObject else null
                if (envelope == null) {
                    log.warn("Ignoring malformed webview message")
                } else {
                    // Preserve write order without blocking CEF's IO thread.
                    // The service dispatches API requests separately so long
                    // requests cannot hold up cancellation or draft persistence.
                    dispatchMessage(envelope)
                }
            }
            null
        }
    }

    private fun dispatchMessage(message: JsonObject) {
        if (disposed.get()) return
        // Shortcuts depend on this, so it does not wait behind other messages.
        if (message.str("type") == "host/composer-focus") {
            composerFocused.set(message.obj("payload").bool("focused") == true)
            return
        }
        val isOnScreen = presence.current()
        try {
            messages.execute {
                if (!disposed.get()) runCatching {
                    if (message.str("type") == "host/benchmark-ack") {
                        message.obj("payload").long("id")?.let { metrics?.acknowledge(it) }
                    } else onMessage(message, isOnScreen)
                }
                    .onFailure { log.warn("Webview message handler failed", it) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { /* View closed. */ }
    }

    /** JS statements that hand `message` to [jsQuery]; embedded in the page shell. */
    private fun hostSendSnippet(): String = jsQuery.inject("message")

    // --- host -> webview ------------------------------------------------------

    /** Queues an extension message for the webview, flushing once the page is live. */
    fun post(message: JsonElement) {
        if (disposed.get()) return
        postEncoded(WebviewMessage.encode(message))
    }

    internal fun postEncoded(message: WebviewMessage) { if (!disposed.get()) outbound.post(message) }

    fun post(type: String, payload: Any? = Unit) = post(Json.message(type, payload))

    internal fun openSession(payload: JsonObject) =
        outbound.navigate(WebviewMessage.encode(Json.message("command/open-session", payload)))

    internal fun markCommandsReady() = outbound.markCommandsReady()

    private fun sendNow(json: String) {
        if (disposed.get()) return
        val cefBrowser = browser.cefBrowser
        // The payload is JSON, so embedding it as a literal is safe; `__varroReceive`
        // re-dispatches it as a MessageEvent with this object as `event.data`.
        val acknowledgement = metrics?.sent(json.length)?.let { id ->
            "window.__varroHostSend(JSON.stringify({type:'host/benchmark-ack',payload:{id:$id}}));"
        }.orEmpty()
        val script = "if (window.__varroReceiveBatch) { window.__varroReceiveBatch($json); $acknowledgement }"
        // Host messages carry session content; never deliver them to a foreign document.
        if (cefBrowser.url?.let(WebviewAssets::isOwnedUrl) == false) return
        runCatching { cefBrowser.executeJavaScript(script, cefBrowser.url ?: WebviewAssets.INDEX_URL, 0) }
            .onFailure { log.warn("Failed to post message to the Varro webview", it) }
    }

    fun markReady() {
        if (disposed.get()) return
        val changed = !ready.getAndSet(true)
        if (changed) metrics?.ready()
        outbound.markReady()
        if (changed) onReadinessChanged()
        // A reloaded document starts from the attended default, so send it the current state again.
        ApplicationManager.getApplication().invokeLater {
            postedAttention = null
            postAttention()
        }
    }

    val isChatFocused: Boolean get() = chatFocused.get() && isReady && component.isShowing

    fun setChatFocused(focused: Boolean) {
        if (chatFocused.getAndSet(focused) != focused) ApplicationManager.getApplication().invokeLater { postAttention() }
    }

    /** Lets the view leave replies unread while nobody is there to see them. Runs on the EDT. */
    private fun postAttention() {
        if (disposed.get() || project.isDisposed) return
        val next = ViewAttention.payload(isReady, component.isShowing, ViewAttention.isWindowActive(project),
            chatFocused.get(), ViewAttention.getInstance().isActive) ?: return
        if (next == postedAttention) return
        postedAttention = next
        post("view-attention/update", next)
    }

    // --- Asset serving --------------------------------------------------------

    /**
     * Serves the bundle from plugin resources.
     *
     * A request handler is used rather than a custom scheme: `CefApp` scheme
     * registration has to happen before the platform initializes CEF, which a
     * plugin cannot reliably order, whereas a per-client request handler works on
     * an already-running CEF and is plain JCEF API.
     */
    private fun installAssetHandler() {
        browser.jbCefClient.addRequestHandler(
            object : CefRequestHandlerAdapter() {
                // The page must never leave its own origin: the bridge functions and
                // host messages would otherwise run against foreign content. Links are
                // opened externally by the bridge's click guard before this point.
                override fun onBeforeBrowse(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    request: CefRequest?,
                    userGesture: Boolean,
                    isRedirect: Boolean,
                ): Boolean {
                    val url = request?.url
                    if (WebviewAssets.isAllowedNavigation(url)) return false
                    log.warn("Blocked Varro webview navigation to ${url?.take(200)}")
                    return true
                }

                override fun getResourceRequestHandler(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    request: CefRequest?,
                    isNavigation: Boolean,
                    isDownload: Boolean,
                    requestInitiator: String?,
                    disableDefaultHandling: BoolRef?,
                ): CefResourceRequestHandler? {
                    val url = request?.url ?: return null
                    if (!WebviewAssets.isOwnedUrl(url)) return null
                    disableDefaultHandling?.set(true)
                    return object : CefResourceRequestHandlerAdapter() {
                        override fun getResourceHandler(
                            cefBrowser: CefBrowser?,
                            frame: CefFrame?,
                            request: CefRequest?,
                        ): CefResourceHandler {
                            val resolved = WebviewAssets.resolve(request?.url ?: url) { renderDocument() }
                            if (resolved == null) log.warn("Unresolved webview asset: ${request?.url}")
                            return WebviewAssets.Handler(resolved)
                        }
                    }
                }
            },
            browser.cefBrowser,
        )

        // A webview must never navigate away; a popup would strand the Solid app.
        browser.jbCefClient.addLifeSpanHandler(
            object : CefLifeSpanHandlerAdapter() {
                override fun onBeforePopup(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    targetUrl: String?,
                    targetFrameName: String?,
                ): Boolean {
                    // Handled as an external link by the bridge shim's click guard;
                    // returning true cancels the popup.
                    return true
                }
            },
            browser.cefBrowser,
        )
    }

    private fun installLoadHandler() {
        browser.jbCefClient.addLoadHandler(
            object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(cefBrowser: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                    if (frame?.isMain != true) return
                }

                override fun onLoadError(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    errorCode: org.cef.handler.CefLoadHandler.ErrorCode?,
                    errorText: String?,
                    failedUrl: String?,
                ) {
                    if (frame?.isMain != true) return
                    log.warn("Varro webview failed to load $failedUrl: $errorText ($errorCode)")
                }
            },
            browser.cefBrowser,
        )
    }

    /** Builds the page shell; invoked by the asset handler on every document load. */
    private fun renderDocument(): String {
        outbound.documentLoading()
        presence.left()
        composerFocused.set(false)
        if (ready.getAndSet(false)) onReadinessChanged()
        return runCatching {
            WebviewHtml.render(
                theme = ThemeBridge.current(),
                initialState = initialStateProvider().apply {
                    if (surface == Surface.EDITOR) {
                        add("windowChatTheme", ThemeBridge.windowChatTheme(
                            ThemeBridge.current().kind, windowChatThemeReversed.get(),
                        ))
                    }
                },
                viewState = viewStateProvider(),
                hostSendSnippet = hostSendSnippet(),
                assetVersion = WebviewAssets.assetVersion,
                staticImports = WebviewAssets.staticImports,
            )
        }.getOrElse { failure ->
            log.error("Failed to render the Varro webview document", failure)
            WebviewHtml.renderLoading(ThemeBridge.current())
        }
    }

    /** Rebuilds the document from current state. Used after a theme or config change. */
    fun reload() {
        if (disposed.get()) return
        starters.reset()
        metrics?.loading()
        presence.left()
        composerFocused.set(false)
        if (ready.getAndSet(false)) onReadinessChanged()
        outbound.reset()
        drafts.reset()
        // JBCefBrowser ignores a request for the address it already shows.
        if (browser.cefBrowser.url == WebviewAssets.INDEX_URL) browser.cefBrowser.reload()
        else browser.loadURL(WebviewAssets.INDEX_URL)
    }

    // --- Theme ----------------------------------------------------------------

    /**
     * Theme changes are pushed as a CSS variable update plus a `theme/update`
     * message, not a reload: a reload would discard the transcript scroll position
     * and any unsent composer text.
     */
    private fun installThemeListeners() {
        val connection = ApplicationManager.getApplication().messageBus.connect(this)
        connection.subscribe(
            LafManagerListener.TOPIC,
            LafManagerListener { applyTheme() },
        )
        connection.subscribe(
            EditorColorsManager.TOPIC,
            EditorColorsListener { _: EditorColorsScheme? -> applyTheme() },
        )
    }

    fun applyTheme() {
        if (disposed.get()) return
        val theme = ThemeBridge.current()
        val declarations = theme.variables.entries.joinToString(";") { (name, value) ->
            "d.style.setProperty('$name', '${value.replace("'", "\\'")}')"
        }
        val script = """
            (function() {
              var d = document.documentElement;
              $declarations;
              var classes = ['vscode-light','vscode-dark','vscode-high-contrast','vscode-high-contrast-light'];
              classes.forEach(function(name) { d.classList.remove(name); document.body.classList.remove(name); });
              d.classList.add('${theme.kind.bodyClass}');
              document.body.classList.add('${theme.kind.bodyClass}');
              document.body.dataset.vscodeThemeKind = '${theme.kind.id}';
            })();
        """.trimIndent()
        val cefBrowser = browser.cefBrowser
        runCatching { cefBrowser.executeJavaScript(script, cefBrowser.url ?: WebviewAssets.INDEX_URL, 0) }
            .onFailure { log.warn("Failed to apply the Varro webview theme", it) }
        post("theme/update", Json.obj("theme" to theme.kind.id).apply {
            if (surface == Surface.EDITOR) {
                add("windowChatTheme", ThemeBridge.windowChatTheme(theme.kind, windowChatThemeReversed.get()))
            }
        })
    }

    fun setWindowChatThemeReversed(reversed: Boolean) {
        if (surface != Surface.EDITOR) return
        windowChatThemeReversed.set(reversed)
        VarroSettings.getInstance().windowChatThemeReversed = reversed
    }

    // --- Focus and devtools ---------------------------------------------------

    fun requestFocus() {
        if (disposed.get()) return
        runCatching { browser.cefBrowser.setFocus(true) }
    }

    fun openDevTools() {
        if (disposed.get()) return
        runCatching { browser.openDevtools() }
            .onFailure { log.warn("Failed to open Varro webview devtools", it) }
    }

    fun showLinkContextMenu(payload: JsonObject) {
        val items = LinkContextMenu.items(payload)
        if (items.isEmpty()) return
        val x = payload.int("x") ?: return
        val y = payload.int("y") ?: return
        ApplicationManager.getApplication().invokeLater {
            if (disposed.get() || project.isDisposed || !component.isShowing) return@invokeLater
            val actions = DefaultActionGroup()
            for (item in items) {
                actions.add(object : AnAction(item.label) {
                    override fun actionPerformed(event: AnActionEvent) {
                        CopyPasteManager.getInstance().setContents(StringSelection(item.text))
                    }
                })
            }
            JBPopupFactory.getInstance().createActionGroupPopup(
                null, actions,
                com.intellij.ide.DataManager.getInstance().getDataContext(component),
                JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false,
            ).show(RelativePoint(component, Point(x.coerceIn(0, component.width), y.coerceIn(0, component.height))))
        }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        starters.close()
        outbound.close()
        messages.shutdownNow()
        tasks.close()
        metrics?.close()
        runCatching { Disposer.dispose(jsQuery) }
    }
}
