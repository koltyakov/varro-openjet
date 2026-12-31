/**
 * JetBrains host bridge for the vendored Varro webview.
 *
 * Upstream Varro talks to its VS Code host through exactly four `window`
 * globals, installed by an inline bootstrap in `src/extension/webview-html.ts`:
 *
 *   - `window.__initialWebviewState`  boot snapshot (serialized by the host)
 *   - `window.__initialTheme`         theme kind, mirrored from the snapshot
 *   - `window.__sendToExtension(msg)` webview -> host channel
 *   - `window.__vscodeWebviewState`   synchronous per-view key/value store
 *
 * Host -> webview traffic arrives as ordinary `window.postMessage` events, which
 * `src/webview/lib/bridge.ts` listens for.
 *
 * This module reimplements that contract on top of JCEF. The Kotlin host
 * generates the page shell (see `WebviewHtml.kt`), inlines the boot snapshot the
 * same way VS Code does, and installs one raw primitive for us:
 *
 *   `window.__varroHostSend(json)` - a `JBCefJSQuery` injection that hands a
 *   string to the Kotlin side.
 *
 * The host extension API registers transport, persistence, capabilities and
 * context providers before the UI loads. Vendored sources stay byte-identical
 * to upstream; the legacy globals remain the native page-shell boundary.
 */

import './host-theme.css';
import { installProjectStorage } from './project-storage';
import { installViewStateChannel } from './view-state';
import { registerHostExtension } from '../vendor/webview/host/extensions';
import { adaptHostContext, databaseProvider } from './database-extension';
import pluginMetadata from './plugin-metadata';
import { supportsDetachedEditors } from './host-capabilities';
import { installDraftStart } from './draft-start';
import { installLinkIntegration } from './link-integration';
import { matchNativeDropPaths } from './native-drop-paths';
import { installReceiveChannel as installNativeReceiveChannel } from './receive-channel';

type HostWindow = Window & {
  __varroHostSend?: (json: string) => void;
  __varroInitialViewState?: Record<string, unknown>;
  __initialWebviewState?: { theme?: unknown; serverStatus?: unknown; browserStorage?: Record<string, string> };
  __initialTheme?: unknown;
  __sendToExtension?: (message: unknown) => void;
  __vscodeWebviewState?: {
    getState(): Record<string, unknown>;
    setState(state: Record<string, unknown>): void;
  };
  __varroReceive?: (payload: unknown) => void;
  __varroNativeDropPaths?: string[];
};

const hostWindow = window as HostWindow;
const nativeFilePaths = new WeakMap<File, string>();
const internalTransfers = new WeakSet<DataTransfer>();
const dragImages = new WeakMap<
  DataTransfer,
  { element: Element; offsetX: number; offsetY: number }
>();

/**
 * The host sends JSON strings, one message per call. Serializing here rather
 * than in Kotlin keeps structured-clone-style failures (functions, cycles,
 * DOM nodes) on the webview side, where upstream's `sendToExtension` already
 * reports them as transport errors instead of losing the message silently.
 */
function installSendChannel() {
  hostWindow.__sendToExtension = (message: unknown) => {
    const send = hostWindow.__varroHostSend;
    if (!send) throw new Error('Varro JetBrains host channel is unavailable');
    send(JSON.stringify(message));
  };
}

/**
 * Host -> webview delivery. `executeJavaScript` cannot post a `MessageEvent`
 * directly, so the host calls this shim and we re-dispatch it as the `message`
 * event upstream's bridge is already listening for.
 */
/**
 * A native database context the browser cannot validate must not cost the user
 * the message carrying it, the rest of its batch, or the whole view at boot. The
 * unadapted value stays readable: the UI ignores the native database fields.
 */
function adaptOrPassThrough<T>(value: T): T {
  try {
    return adaptHostContext(value) as T;
  } catch (error) {
    console.error('Varro could not adapt native host context', error);
    return value;
  }
}

// The setup view still names the upstream IDE in its instructions. Scope the
// adaptation to that view and disconnect before chat starts streaming.
const setupCopy = new MutationObserver(() => {
  for (const paragraph of document.querySelectorAll('.server-status-surface p')) {
    const text = paragraph.firstChild;
    if (text instanceof Text && text.data.includes('VS Code')) {
      text.data = text.data.replace('in VS Code', 'in the IDE').replace('VS Code', 'IDE');
    }
  }
});

function adaptSetup(status: unknown) {
  setupCopy.disconnect();
  if (status && typeof status === 'object' && 'state' in status &&
      (status.state === 'starting' || status.state === 'error')) {
    setupCopy.observe(document.body, { childList: true, subtree: true });
  }
}

function installReceiveChannel() {
  const moveToDraftStart = installDraftStart((message) => hostWindow.__sendToExtension?.(message));
  adaptSetup(hostWindow.__initialWebviewState?.serverStatus);
  installNativeReceiveChannel(hostWindow, (payload: unknown) => {
    if (payload && typeof payload === 'object' && 'type' in payload && payload.type === 'host/draft-start') {
      moveToDraftStart();
      return;
    }
    if (payload && typeof payload === 'object' && 'type' in payload &&
        payload.type === 'server/status' && 'payload' in payload) adaptSetup(payload.payload);
    window.dispatchEvent(new MessageEvent('message', { data: adaptOrPassThrough(payload) }));
  });
}

/**
 * VS Code webviews never navigate, and neither should this one: a stray link or
 * form submit would replace the Solid app with a blank document that only an IDE
 * restart recovers from. Route those intents to the host instead.
 */
function guardNavigation() {
  installLinkIntegration(window, (message) => hostWindow.__sendToExtension?.(message));

  window.addEventListener('dragover', (event) => event.preventDefault());
  document.addEventListener(
    'drop',
    (event) => {
      if (!event.isTrusted) return;
      event.preventDefault();
      const paths = hostWindow.__varroNativeDropPaths ?? [];
      hostWindow.__varroNativeDropPaths = [];
      if (!paths.length) return;
      const files = Array.from(event.dataTransfer?.files ?? []);
      if (files.length) {
        // Chromium hides File.path. JCEF supplies the original local paths without
        // copying project files to temporary attachments. Keep PDF handling upstream.
        const matched = matchNativeDropPaths(files, paths);
        files.forEach((file, index) => {
          const path = matched[index];
          if (path) nativeFilePaths.set(file, path);
        });
      } else {
        event.stopImmediatePropagation();
        hostWindow.__sendToExtension?.({ type: 'files/drop', payload: { paths } });
      }
    },
    true
  );
  document.addEventListener('submit', (event) => event.preventDefault(), true);
}

/**
 * JCEF does not consistently start Chromium's native drag session for small
 * HTML drag handles. Drive the same drag events from pointer input so upstream
 * reorder controls keep their existing DataTransfer-based implementation.
 */
function installInternalDragBridge() {
  const DRAG_THRESHOLD = 5;
  let source: HTMLElement | null = null;
  let hovered: Element | null = null;
  let transfer: DataTransfer | null = null;
  let dragImage: { element: Element; offsetX: number; offsetY: number } | null = null;
  let dragPreview: HTMLElement | null = null;
  let pointerID = -1;
  let originX = 0;
  let originY = 0;
  let dragging = false;
  let suppressClick = false;

  function dispatch(
    target: EventTarget,
    type: string,
    event: PointerEvent,
    relatedTarget: EventTarget | null = null
  ) {
    return target.dispatchEvent(
      new DragEvent(type, {
        bubbles: true,
        cancelable: true,
        clientX: event.clientX,
        clientY: event.clientY,
        dataTransfer: transfer,
        relatedTarget,
      })
    );
  }

  function restoreSource() {
    if (source) source.draggable = true;
  }

  function showDragPreview(event: PointerEvent) {
    const image = dragImage?.element ?? source;
    if (!image) return;

    const bounds = image.getBoundingClientRect();
    const preview = image.cloneNode(true) as HTMLElement;
    preview.setAttribute('aria-hidden', 'true');
    Object.assign(preview.style, {
      position: 'fixed',
      zIndex: '2147483647',
      top: '0',
      left: '0',
      width: `${bounds.width}px`,
      maxHeight: 'min(240px, 70vh)',
      overflow: 'hidden',
      boxSizing: 'border-box',
      margin: '0',
      pointerEvents: 'none',
      opacity: '0.9',
      background: 'var(--color-vscode-sidebar)',
      border: '1px solid var(--color-vscode-accent)',
      borderRadius: 'var(--radius-control)',
      boxShadow: 'var(--shadow-popover)',
    });
    document.body.append(preview);
    dragPreview = preview;
    moveDragPreview(event);
  }

  function moveDragPreview(event: PointerEvent) {
    if (!dragPreview) return;
    const offsetX = dragImage?.offsetX ?? 0;
    const offsetY = dragImage?.offsetY ?? 0;
    dragPreview.style.transform = `translate3d(${event.clientX - offsetX}px, ${event.clientY - offsetY}px, 0)`;
  }

  function clear() {
    restoreSource();
    dragPreview?.remove();
    source = null;
    hovered = null;
    transfer = null;
    dragImage = null;
    dragPreview = null;
    pointerID = -1;
    dragging = false;
  }

  document.addEventListener(
    'pointerdown',
    (event) => {
      if (event.button !== 0 || !event.isPrimary) return;
      const target = (event.target as Element | null)?.closest<HTMLElement>('[draggable="true"]');
      if (!target) return;

      source = target;
      pointerID = event.pointerId;
      originX = event.clientX;
      originY = event.clientY;
      // Prevent JCEF from starting a late native session alongside the bridge.
      source.draggable = false;
    },
    true
  );

  window.addEventListener(
    'pointermove',
    (event) => {
      if (!source || event.pointerId !== pointerID) return;
      if (!dragging) {
        if (Math.hypot(event.clientX - originX, event.clientY - originY) < DRAG_THRESHOLD) return;
        transfer = new DataTransfer();
        internalTransfers.add(transfer);
        dragging = dispatch(source, 'dragstart', event);
        dragImage = dragImages.get(transfer) ?? null;
        if (!dragging) {
          clear();
          return;
        }
        showDragPreview(event);
        suppressClick = true;
      }

      event.preventDefault();
      moveDragPreview(event);
      const next = document.elementFromPoint(event.clientX, event.clientY);
      if (next !== hovered) {
        if (hovered) dispatch(hovered, 'dragleave', event, next);
        if (next) dispatch(next, 'dragenter', event, hovered);
        hovered = next;
      }
      if (hovered) dispatch(hovered, 'dragover', event);
    },
    true
  );

  window.addEventListener(
    'pointerup',
    (event) => {
      if (!source || event.pointerId !== pointerID) return;
      if (dragging && hovered) {
        const accepted = !dispatch(hovered, 'dragover', event);
        if (accepted) dispatch(hovered, 'drop', event);
        dispatch(source, 'dragend', event);
      }
      clear();
      window.setTimeout(() => {
        suppressClick = false;
      }, 0);
    },
    true
  );

  window.addEventListener(
    'pointercancel',
    (event) => {
      if (!source || event.pointerId !== pointerID) return;
      if (dragging) dispatch(source, 'dragend', event);
      suppressClick = false;
      clear();
    },
    true
  );

  document.addEventListener(
    'click',
    (event) => {
      if (!suppressClick) return;
      suppressClick = false;
      event.preventDefault();
      event.stopImmediatePropagation();
    },
    true
  );
}

/**
 * JCEF delivers IDE-level shortcuts to the browser component, not to the IDE, so
 * the webview has to hand back the ones the host owns. `Shift+Escape` hides the
 * tool window; the rest ride the normal `commands/state` channel.
 */
function forwardHostShortcuts() {
  window.addEventListener(
    'keydown',
    (event) => {
      if (event.key === 'Escape' && event.shiftKey) {
        event.preventDefault();
        hostWindow.__sendToExtension?.({ type: 'host/hide-panel' });
      }
    },
    true
  );
}

/** Supply macOS line navigation when JCEF omits the native editing command. */
function installMacLineNavigation() {
  if (!navigator.platform.startsWith('Mac')) return;

  document.addEventListener('keydown', (event) => {
    if (
      event.defaultPrevented ||
      !event.metaKey ||
      event.ctrlKey ||
      event.altKey ||
      event.isComposing ||
      (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight')
    )
      return;

    const target = event.target;
    if (!(target instanceof HTMLElement) || !target.isContentEditable) return;

    const selection = window.getSelection();
    if (!selection?.rangeCount || typeof selection.modify !== 'function') return;

    selection.modify(
      event.shiftKey ? 'extend' : 'move',
      event.key === 'ArrowLeft' ? 'left' : 'right',
      'lineboundary'
    );
    event.preventDefault();
  });
}

installSendChannel();
hostWindow.__varroInitialViewState = adaptOrPassThrough(hostWindow.__varroInitialViewState);
installViewStateChannel(hostWindow);
const projectStorage = installProjectStorage(hostWindow);
installReceiveChannel();
guardNavigation();
installInternalDragBridge();
forwardHostShortcuts();
installMacLineNavigation();

hostWindow.__initialTheme = hostWindow.__initialWebviewState?.theme;
hostWindow.__initialWebviewState = adaptOrPassThrough(hostWindow.__initialWebviewState);
registerHostExtension({
  apiVersion: 1,
  id: 'openjet.host',
  requires: ['context-providers', 'project-storage', 'file-paths'],
  metadata: { name: 'Varro OpenJet', ...pluginMetadata, ideName: 'JetBrains' },
  capabilities: { detachedEditors: supportsDetachedEditors() },
  presentation: { attachmentDetails: 'tooltip' },
  services: {
    projectStorage,
    viewState: hostWindow.__vscodeWebviewState,
    send: (message) => hostWindow.__sendToExtension!(message),
    filePath: (file) => nativeFilePaths.get(file),
    setDragImage: (transfer, element, offsetX, offsetY) => {
      if (!internalTransfers.has(transfer)) return false;
      dragImages.set(transfer, { element, offsetX, offsetY });
      return true;
    },
  },
  contexts: [databaseProvider],
});

// The vendored entry point mounts the app and sends `ready`, which makes the
// host replay context, config, status and recovery state. Importing it last
// guarantees every global above is in place before that handshake starts.
await import('../vendor/webview/index');
