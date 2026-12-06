import { createStore } from 'solid-js';
import { expect, it, vi } from 'vitest';
import { parseExtensionMessage } from '../vendor/shared/extension-message';
import type { WebviewMessage } from '../vendor/shared/protocol';

it('sends a plain snapshot of store-backed parts nested in a prompt request', async () => {
  const send = vi.fn((message: WebviewMessage) => structuredClone(message));
  vi.stubGlobal('window', Object.assign(new EventTarget(), { __sendToExtension: send }));
  try {
    const { postMessage } = await import('../vendor/webview/lib/bridge');
    const [part] = createStore({ type: 'text', text: 'Hello' });
    const payload = { id: 1, method: 'POST', path: '/session/one/prompt_async', body: { parts: [part] } };
    expect(postMessage({ type: 'api/request', payload })).toBe(true);
    expect(send.mock.results[0]?.value).toEqual({
      type: 'api/request',
      payload: { ...payload, body: { parts: [{ type: 'text', text: 'Hello' }] } },
    });
  } finally {
    vi.unstubAllGlobals();
  }
});

it.each([null, [], [{ info: { id: 'message-1' }, parts: [{ type: 'text', text: 'é ✓' }] }]])(
  'accepts JSON API response data from the Kotlin host: %j',
  (data) => {
    const message = { type: 'api/response', payload: { id: 1, data } };
    expect(parseExtensionMessage(JSON.parse(JSON.stringify(message)))).toEqual(message);
  }
);

it('preserves JSON API errors from the Kotlin host', () => {
  const message = { type: 'api/response', payload: { id: 2, error: 'Request failed' } };
  expect(parseExtensionMessage(JSON.parse(JSON.stringify(message)))).toEqual(message);
});

it('decodes optional upstream byte responses without changing the JSON contract', () => {
  const data = [{ text: 'é ✓' }];
  const bytes = new TextEncoder().encode(JSON.stringify(data));
  const buffer = new Uint8Array(bytes.length + 4);
  buffer.set(bytes, 2);
  expect(parseExtensionMessage({
    type: 'api/response',
    payload: { id: 3, encodedData: buffer.subarray(2, 2 + bytes.length) },
  })).toEqual({ type: 'api/response', payload: { id: 3, data } });
});

it.each(['[]', new TextEncoder().encode('{"truncated":')])(
  'settles malformed encoded responses with an error',
  (encodedData) => {
    expect(parseExtensionMessage({
      type: 'api/response', payload: { id: 4, encodedData },
    })).toEqual({
      type: 'api/response', payload: { id: 4, error: 'Invalid encoded API response' },
    });
  }
);
