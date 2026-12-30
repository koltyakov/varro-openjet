import { flush, Show } from 'solid-js';
import { render } from '@solidjs/web';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { installReceiveChannel } from './receive-channel';
import { RestartBlocked } from '../vendor/webview/components/RestartBlocked';
import { ServerStatus } from '../vendor/webview/components/ServerStatus';
import { createMountBridgeOperations } from '../vendor/webview/hooks/mount-bridge';
import { cleanupBridge, initializeBridge, onMessage } from '../vendor/webview/lib/bridge';
import { defaultAppState, resetDefaultAppState } from '../vendor/webview/lib/state';

type HostWindow = Window & {
  __sendToExtension?: (message: unknown) => void;
  __varroReceive?: (payload: unknown) => void;
};
type Sent = { type: string; payload?: { force?: boolean; checkId?: number } };
const hostWindow = window as HostWindow;

/**
 * The real screen, bridge and message handlers. Only the Kotlin host is replaced: it answers like
 * `restartServer` and `RestartCheck` in `VarroProjectService.kt`.
 */
describe('restart screen', () => {
  let container: HTMLDivElement;
  let cleanups: Array<() => void>;
  let sent: Sent[];
  let running: number;

  const restarts = () => sent.filter((message) => message.type === 'server/restart');
  const checks = () => sent.filter((message) => message.type === 'server/restart/check');
  const heading = () => container.querySelector('h2')?.textContent;

  function receive(type: string, payload: unknown) {
    // The host sends JSON, so nothing may depend on shared objects.
    hostWindow.__varroReceive!(JSON.parse(JSON.stringify({ type, payload })));
    flush();
  }

  function restart(force: boolean, checkId?: number) {
    if (running > 0 && !force) {
      receive('server/restart-blocked', {
        totalSessionCount: running,
        directories: [{ directory: '/repo/app', sessionCount: running }],
        ...(checkId === undefined ? {} : { checkId }),
      });
    } else receive('server/status', { state: 'starting' });
  }

  async function press(label: string) {
    const button = [...container.querySelectorAll('button')].find(
      (element) => (element.getAttribute('aria-label') ?? element.textContent?.trim()) === label
    );
    if (!button) throw new Error(`Missing button: ${label}`);
    button.click();
    flush();
    await vi.advanceTimersByTimeAsync(1);
    flush();
  }

  async function poll() {
    await vi.advanceTimersByTimeAsync(3001);
    flush();
  }

  beforeEach(() => {
    vi.useFakeTimers();
    vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible');
    sent = [];
    running = 0;
    resetDefaultAppState();
    flush();
    hostWindow.__sendToExtension = (message) => {
      const received = JSON.parse(JSON.stringify(message)) as Sent;
      sent.push(received);
      // The host always answers later, never while the page is still sending.
      setTimeout(() => {
        if (received.type === 'server/restart') restart(received.payload?.force === true);
        if (received.type === 'server/restart/check') restart(false, received.payload?.checkId);
      }, 1);
    };
    installReceiveChannel(hostWindow, (data) =>
      window.dispatchEvent(new MessageEvent('message', { data }))
    );
    initializeBridge();
    const noop = () => {};
    const operations = createMountBridgeOperations({
      ensureConnectionInitialized: noop,
      getServerState: () => defaultAppState.state.serverStatus.state,
      invalidateConnection: noop,
      getCurrentWorkspacePath: () => '/repo/app',
      setCurrentWorkspacePath: noop,
      resetWorkspaceForChange: noop,
      reloadWorkspaceAfterChange: noop,
      isInitialized: () => true,
      createSession: noop,
      abortSession: noop,
      refreshMcps: noop,
      refreshProviders: noop,
      applyTheme: noop,
    });
    container = document.createElement('div');
    document.body.append(container);
    cleanups = [
      onMessage(operations.handleExtensionMessage),
      // As in App.tsx.
      render(
        () => (
          <Show when={defaultAppState.state.restartBlocked} fallback={<ServerStatus />}>
            <RestartBlocked />
          </Show>
        ),
        container
      ),
    ];
    flush();
  });

  afterEach(() => {
    for (const cleanup of cleanups.toReversed()) cleanup();
    cleanupBridge();
    container.remove();
    resetDefaultAppState();
    flush();
    delete hostWindow.__sendToExtension;
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('interrupts running chats only after a separate confirmation', async () => {
    running = 3;
    restart(false);
    expect(heading()).toBe('Waiting to restart OpenCode');
    expect(container.textContent).toContain('3 sessions');

    await press('Force restart');
    expect(heading()).toBe('Force restart OpenCode?');
    expect(container.textContent).toContain('Restarting now may interrupt all 3 sessions.');
    expect(document.activeElement?.textContent?.trim()).toBe('Keep waiting');
    expect(restarts()).toEqual([]);

    await press('Force restart');
    expect(restarts()).toEqual([{ type: 'server/restart', payload: { force: true } }]);
    expect(defaultAppState.state.serverStatus.state).toBe('starting');
    expect(defaultAppState.state.restartBlocked).toBeNull();
  });

  it('keeps chats running when the confirmation is declined', async () => {
    running = 1;
    restart(false);
    await press('Force restart');
    await press('Keep waiting');
    expect(heading()).toBe('Waiting to restart OpenCode');

    await press('Force restart');
    document.activeElement!.dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })
    );
    flush();
    expect(heading()).toBe('Waiting to restart OpenCode');

    await poll();
    expect(checks()).toHaveLength(1);
    expect(restarts()).toEqual([]);
  });

  it.each(['Cancel restart', 'Close restart status'])(
    '%s ends the wait for good, even after the chats finish',
    async (label) => {
      running = 2;
      restart(false);
      await poll();
      expect(checks()).toHaveLength(1);

      await press(label);
      expect(defaultAppState.state.restartBlocked).toBeNull();
      // An answer to an earlier poll can still arrive.
      restart(false, 1);
      expect(defaultAppState.state.restartBlocked).toBeNull();

      running = 0;
      await vi.advanceTimersByTimeAsync(30_000);
      expect(checks()).toHaveLength(1);
      expect(restarts()).toEqual([]);
      expect(defaultAppState.state.serverStatus.state).not.toBe('starting');
    }
  );

  it('restarts without force once the last chat finishes', async () => {
    running = 2;
    restart(false);
    running = 1;
    await poll();
    expect(container.textContent).toContain('OpenCode will restart when the last session finishes.');
    running = 0;
    await poll();
    expect(defaultAppState.state.restartBlocked).toBeNull();
    expect(defaultAppState.state.serverStatus.state).toBe('starting');
    expect(restarts()).toEqual([]);
    await vi.advanceTimersByTimeAsync(30_000);
    expect(checks()).toHaveLength(2);
  });

  it('restarts at once, without a confirmation, when no chat is running', async () => {
    receive('server/status', { state: 'error', message: 'OpenCode stopped' });
    expect(container.querySelector('.restart-panel')).toBeNull();
    await press('Restart OpenCode');
    expect(restarts()).toEqual([{ type: 'server/restart' }]);
    expect(container.querySelector('.restart-panel')).toBeNull();
    expect(defaultAppState.state.serverStatus.state).toBe('starting');
  });

  it('cannot be told that nothing is running, so the host must restart instead', () => {
    running = 1;
    restart(false);
    receive('server/restart-blocked', { totalSessionCount: 0, directories: [], checkId: 1 });
    expect(defaultAppState.state.restartBlocked?.totalSessionCount).toBe(1);
  });
});
