import { afterEach, expect, it, vi } from 'vitest';
import {
  applyQueuedMessageClaimResult,
  claimQueuedMessageDispatch,
} from '../vendor/webview/lib/state-queued-messages';

const { item, send } = vi.hoisted(() => ({
  item: {
    id: 'q1', sessionId: 'session-a', text: 'private prompt',
    terminalSelection: { text: 'private output', terminalName: 'Terminal' },
  },
  send: vi.fn(() => true),
}));

vi.mock('../vendor/webview/lib/bridge', () => ({ postMessage: send }));
vi.mock('../vendor/webview/lib/state-stored-values', () => ({ readWebviewInstanceContext: () => null }));
vi.mock('../vendor/webview/lib/state-storage', () => ({ STORAGE_KEYS: {} }));
vi.mock('../vendor/webview/lib/app-state', () => ({
  isLoading: () => false,
  state: {
    activeSessionId: 'session-b',
    sessionStatus: { 'session-a': { type: 'idle' } },
    queuedMessages: [item, { id: 'q2', sessionId: 'session-b' }],
  },
}));

afterEach(() => vi.unstubAllGlobals());

it('keeps queue diagnostics local and content-free without changing the host claim or lease', async () => {
  const host = { varroQueueTrace: [] as unknown[] };
  vi.stubGlobal('window', host);
  const claim = claimQueuedMessageDispatch(item);
  const payload = { requestId: 1, itemId: item.id, sessionId: item.sessionId };
  expect(send).toHaveBeenCalledExactlyOnceWith({ type: 'queued-messages/claim', payload });
  applyQueuedMessageClaimResult({ ...payload, granted: true, lease: 7 });
  expect(await claim).toBe(7);
  expect(host.varroQueueTrace).toMatchObject([
    { event: 'claim.request', sessionId: item.sessionId, queue: ['q1'] },
    { event: 'claim.result', granted: true, lease: 7, pending: true },
  ]);
  expect(JSON.stringify(host.varroQueueTrace)).not.toContain('private');
  expect(send).toHaveBeenCalledTimes(1);
});
