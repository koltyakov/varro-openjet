import { createSignal, flush } from 'solid-js';
import { render } from '@solidjs/web';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { RichComposerArea } from '../vendor/webview/components/chat-input/RichComposerArea';
import { installDraftStart } from './draft-start';

const send = vi.fn();
const moveToDraftStart = installDraftStart(send);
const focusReports = () => send.mock.calls.map(([message]) => message);
const report = (focused: boolean) => ({ type: 'host/composer-focus', payload: { focused } });
const DRAFT = 'first line\nsecond line';

let container: HTMLDivElement;
let dispose: () => void;
const onSelect = vi.fn<(start: number, end: number) => void>();
const onKeyDown = vi.fn<(event: KeyboardEvent) => void>();
const composer = () => container.querySelector<HTMLElement>('.rich-composer')!;

/** The real composer, so that a change in how it handles the key fails here. */
beforeEach(() => {
  vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)');
  container = document.body.appendChild(document.createElement('div'));
  onSelect.mockClear();
  onKeyDown.mockClear();
  const [cursor, setCursor] = createSignal(DRAFT.length);
  const [focused, setFocused] = createSignal(false);
  const nothing = () => {};
  dispose = render(
    () => (
      <>
        <RichComposerArea
          editorRef={nothing}
          placeholder=""
          value={DRAFT}
          cursorOffset={cursor()}
          chips={[]}
          isFocused={focused()}
          showCompletionMenu={false}
          completionItems={[]}
          completionSelectedIndex={0}
          onInput={nothing}
          onKeyDown={onKeyDown}
          onPaste={nothing}
          onFocus={() => setFocused(true)}
          onBlur={() => setFocused(false)}
          onClick={nothing}
          onKeyUp={nothing}
          onSelect={(start, end) => {
            onSelect(start, end);
            setCursor(start);
          }}
          onSelectCompletion={nothing}
        />
        <input />
      </>
    ),
    container
  );
  flush();
  send.mockClear();
});

afterEach(() => {
  dispose();
  container.remove();
  vi.restoreAllMocks();
});

it('tells the host when a composer gains and loses focus', () => {
  composer().focus();
  container.querySelector('input')!.focus();
  expect(focusReports()).toEqual([report(true), report(false)]);
});

it('moves to the start of the draft', () => {
  composer().focus();
  flush();
  onSelect.mockClear();
  moveToDraftStart();
  flush();
  expect(onSelect).toHaveBeenLastCalledWith(0, 0);
  expect(onKeyDown).not.toHaveBeenCalled();
});

it('leaves the draft alone and corrects the host when no composer has focus', () => {
  composer().focus();
  flush();
  send.mockClear();
  onSelect.mockClear();
  // Removing a focused element does not always report that it lost focus.
  vi.spyOn(document, 'activeElement', 'get').mockReturnValue(document.body);
  moveToDraftStart();
  expect(onSelect).not.toHaveBeenCalled();
  expect(focusReports()).toEqual([report(false)]);
});

it('does not interrupt text composition', () => {
  composer().focus();
  flush();
  onSelect.mockClear();
  composer().dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
  moveToDraftStart();
  expect(onSelect).not.toHaveBeenCalled();
  composer().dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
  flush();
  moveToDraftStart();
  expect(onSelect).toHaveBeenLastCalledWith(0, 0);
});
