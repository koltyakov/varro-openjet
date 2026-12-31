const COMPOSER = '.rich-composer';

/**
 * macOS IDEs bind Cmd+Up, so the page never receives it. The host needs to know when a composer has
 * focus to claim the key only then. The returned function replays the key for that composer.
 */
export function installDraftStart(send: (message: unknown) => void) {
  let focused = false;
  let composing = false;

  function report(next: boolean) {
    if (next === focused) return;
    focused = next;
    send({ type: 'host/composer-focus', payload: { focused } });
  }

  const isComposer = (target: EventTarget | null) => target instanceof Element && target.matches(COMPOSER);
  document.addEventListener('focusin', (event) => report(isComposer(event.target)));
  document.addEventListener('focusout', () => report(false));
  document.addEventListener('compositionstart', () => (composing = true));
  document.addEventListener('compositionend', () => (composing = false));

  return () => {
    const composer = document.activeElement;
    // A composer that was removed while it had focus does not report losing it.
    if (!isComposer(composer)) return report(false);
    // The input method owns the keyboard until its text is committed.
    if (composing) return;
    composer!.dispatchEvent(
      new KeyboardEvent('keydown', {
        key: 'ArrowUp',
        code: 'ArrowUp',
        metaKey: true,
        bubbles: true,
        cancelable: true,
      })
    );
  };
}
