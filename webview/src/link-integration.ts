import { isSafeExternalHref } from '../vendor/webview/lib/external-link';

type Send = (message: unknown) => void;
type LinkContext =
  | { webviewSection: 'varroExternalLink'; varroLinkUrl: string }
  | { webviewSection: 'varroFileLink'; varroFilePath: string };

/** Let the shared UI handle its links first, then catch otherwise unhandled anchors. */
export function installLinkIntegration(
  window: Pick<Window, 'addEventListener'>,
  send: Send
) {
  // Solid delegates clicks to document. Window runs after those handlers regardless
  // of registration order, avoiding a second open from the shared UI.
  window.addEventListener('click', (event) => {
    if (event.defaultPrevented || event.button !== 0) return;
    const anchor = (event.target as Element | null)?.closest?.('a[href]');
    const href = anchor?.getAttribute('href');
    if (!href || href.startsWith('#')) return;
    event.preventDefault();
    if (isSafeExternalHref(href)) {
      send({ type: 'vscode/open-external', payload: { url: href } });
    }
  });

  // VS Code consumes these attributes natively. JCEF needs an explicit host popup.
  // Let the transcript's selection menu handle selected text first.
  window.addEventListener('contextmenu', (event) => {
    if (event.defaultPrevented) return;
    const target = event.target as Element | null;
    const nearest = target?.closest?.('[data-vscode-context]');
    if (!nearest) return;
    const context = readContext(nearest);
    const link = readLinkContext(context);
    const quote = nearest.closest('blockquote[data-vscode-context]');
    const quoteText = (quote === nearest ? context : readContext(quote))?.varroQuoteText;
    const quoteContext = typeof quoteText === 'string' && quoteText ? { varroQuoteText: quoteText } : null;
    if (!link && !quoteContext) return;
    event.preventDefault();
    send({
      type: 'host/link-context-menu',
      payload: { ...link, ...quoteContext, x: event.clientX, y: event.clientY },
    });
  });
}

function readContext(element: Element | null): Record<string, unknown> | null {
  const raw = element?.getAttribute('data-vscode-context');
  if (!raw) return null;
  try {
    const parsed: unknown = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? parsed as Record<string, unknown> : null;
  } catch {
    return null;
  }
}

function readLinkContext(context: Record<string, unknown> | null): LinkContext | null {
  if (
    context?.webviewSection === 'varroExternalLink' &&
    typeof context.varroLinkUrl === 'string' &&
    isSafeExternalHref(context.varroLinkUrl)
  ) {
    return { webviewSection: context.webviewSection, varroLinkUrl: context.varroLinkUrl };
  }
  if (
    context?.webviewSection === 'varroFileLink' &&
    typeof context.varroFilePath === 'string' &&
    context.varroFilePath.trim()
  ) {
    return { webviewSection: context.webviewSection, varroFilePath: context.varroFilePath };
  }
  return null;
}
