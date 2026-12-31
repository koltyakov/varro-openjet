import { expect, it, vi } from 'vitest';
import { parseExtensionMessage } from '../vendor/shared/extension-message';
import { parseLocalImagePath } from '../vendor/shared/local-images';
import { STOPPED_BEFORE_ADMISSION } from '../vendor/shared/opencode-endpoints';
import { VARRO_API_ENDPOINTS } from '../vendor/shared/protocol';
import { normalizeRecycleBinEntries } from '../vendor/shared/recycle-bin';

it('accepts authoritative pin snapshots without an outstanding RPC', () => {
  for (const sessionIds of [[], ['ses_one', 'ses_two']]) {
    const message = { type: 'pinned-sessions/sync', payload: { sessionIds } };
    expect(parseExtensionMessage(message)).toEqual(message);
  }
  for (const sessionIds of [null, 'ses_one', [1], [''], ['ses_one', null]]) {
    expect(parseExtensionMessage({ type: 'pinned-sessions/sync', payload: { sessionIds } })).toBeNull();
  }
});

it('accepts local file image targets but rejects network and executable paths', () => {
  expect(parseLocalImagePath('file:///workspace/screen%23shot.png')).toBe('/workspace/screen#shot.png');
  expect(parseLocalImagePath('screen%20shot.png')).toBe('screen shot.png');
  for (const path of ['https://example.test/a.png', '\\\\attacker.test\\a.png', '%2F%2Fattacker.test/a.png', 'javascript:alert(1)']) {
    expect(parseLocalImagePath(path)).toBeNull();
  }
});

it('accepts the host todo-mark and learned prompt-cache snapshots', () => {
  const todo = { type: 'todo-sessions/sync', payload: { sessionIds: ['ses_one'] } };
  expect(parseExtensionMessage(todo)).toEqual(todo);
  const learned = {
    type: 'promptCache/learned',
    payload: {
      learned: { 'anthropic/claude-sonnet-5-5': { ms: 3_600_000, bounded: true } },
    },
  };
  expect(parseExtensionMessage(learned)).toEqual(learned);
  expect(parseExtensionMessage({ ...learned, payload: {} })).toBeNull();
  expect(parseExtensionMessage({ ...learned, type: 'warming/state' })).toBeNull();
  for (const command of ['command/open-skill-settings', 'command/open-mcp-settings']) {
    expect(parseExtensionMessage({ type: command })).toEqual({ type: command });
  }
});

it('preserves busy send preferences and opt-in Auto approve dots in host config updates', () => {
  const message = { type: 'config/update', payload: {
    desktopSessionPaneSide: 'right', defaultPermissionMode: 'auto',
    chatFontSize: 13, chatEditorFontSize: 12, chatFontFamily: 'default', showAutoApproveDots: true,
    groupActiveEdits: true, answerScrollGestures: false, autoHideScrollbar: true,
  } };
  for (const busySendMode of ['queue', 'steer', 'interrupt']) {
    const update = { ...message, payload: { ...message.payload, busySendMode } };
    expect(parseExtensionMessage(update)).toEqual(busySendMode === 'interrupt' ? message : update);
  }
});

it('accepts every chat and input width the settings page offers', () => {
  // VarroSettings.kt lists the same values.
  const base = {
    desktopSessionPaneSide: 'right', defaultPermissionMode: 'auto',
    chatFontSize: 13, chatEditorFontSize: 12, chatFontFamily: 'default',
  };
  const parse = (widths: object) => parseExtensionMessage({ type: 'config/update', payload: { ...base, ...widths } });
  for (const chatMaxWidth of ['narrow', 'standard', 'wide', 'extraWide']) {
    for (const composerMaxWidth of ['matchChat', 'compact', 'narrow', 'standard', 'wide']) {
      expect(parse({ chatMaxWidth, composerMaxWidth })).toMatchObject({ payload: { chatMaxWidth, composerMaxWidth } });
    }
  }
  expect(parse({ chatMaxWidth: '960px', composerMaxWidth: 'extraWide' })).toEqual({ type: 'config/update', payload: base });
});

it('keeps the draft tag beside each host attachment payload', () => {
  const draftKey = 'varro.inputDraft:["sidebar","/repo","ses_one"]:session';
  const contextFile = { path: '/repo/a.png', relativePath: 'a.png', type: 'file' };
  for (const message of [
    { type: 'files/dropped', payload: [contextFile] },
    { type: 'images/stored', payload: { id: 'image', contextFile } },
    { type: 'pdfs/stored', payload: { id: 'pdf', contextFile } },
    { type: 'terminal-selection/update', payload: null },
  ]) {
    expect(parseExtensionMessage(message)).toEqual(message);
    expect(parseExtensionMessage({ ...message, draftKey })).toEqual({ ...message, draftKey });
  }
});

it('accepts the host view attention update and draft scope', () => {
  const attention = { type: 'view-attention/update', payload: { present: false, active: true } };
  expect(parseExtensionMessage(attention)).toEqual(attention);
  expect(parseExtensionMessage({ ...attention, payload: { present: false } })).toBeNull();
  const config = { type: 'config/update', payload: {
    desktopSessionPaneSide: 'right', defaultPermissionMode: 'auto',
    chatFontSize: 13, chatEditorFontSize: 12, chatFontFamily: 'default',
  } };
  for (const draftScope of ['shared', 'perSession', 'window']) {
    const update = { ...config, payload: { ...config.payload, draftScope } };
    expect(parseExtensionMessage(update)).toEqual(draftScope === 'window' ? config : update);
  }
});

it('hides terminal actions only when the host reports no terminal', async () => {
  const { supportsEditors, supportsTerminals } = await import('../vendor/webview/host/extensions');
  try {
    for (const terminals of [true, false]) {
      vi.stubGlobal('window', { __initialWebviewState: { hostCapabilities: { terminals } } });
      expect(supportsTerminals()).toBe(terminals);
      expect(supportsEditors()).toBe(true);
    }
  } finally {
    vi.unstubAllGlobals();
  }
});

it('matches the strings the Kotlin host uses for a withheld send and skill deletion', () => {
  // PromptAdmissions.kt and ApiRoutes.kt repeat these.
  expect(STOPPED_BEFORE_ADMISSION).toBe('Stopped before sending.');
  expect(VARRO_API_ENDPOINTS.skill).toBe('/varro/skill');
  expect(VARRO_API_ENDPOINTS.dictationPolish).toBe('/varro/dictation-polish');
  expect(VARRO_API_ENDPOINTS.shellTitle).toBe('/varro/shell-title');
});

it('lists OpenJet and Varro recycle-bin entries together', () => {
  const root = { id: 'ses_a', projectID: 'prj', directory: '/repo', title: 'A', version: '2', time: { created: 1, updated: 2 } };
  const varro = { rootID: 'ses_a', root, sessions: [root], deletedAt: 10, expiresAt: 20 };
  const other = { ...root, id: 'ses_b' };
  const openJet = { rootID: 'ses_b', root: other, sessions: [other], deletedAt: 11, expiresAt: 30, archivedTimes: { ses_b: 11 }, retained: true };
  expect(normalizeRecycleBinEntries([varro, openJet])?.map((entry) => entry.rootID).sort()).toEqual(['ses_a', 'ses_b']);
});

it('accepts the pasted images the host restores for the shared draft and a session draft', () => {
  // DraftImageStore.kt validates and stores exactly these fields.
  const image = {
    id: 'image-1', url: 'data:image/png;base64,AAAAAA==', mime: 'image/png', filename: 'pasted-image-1.png',
    size: 4, contentKey: 'hash', attachmentSequence: 2,
  };
  const message = { type: 'composer/images-sync', payload: { images: [image] } };
  expect(parseExtensionMessage(message)).toEqual(message);
  const draftKey = 'varro.inputDraft:["sidebar","/repo","ses_one"]:session';
  expect(parseExtensionMessage({ ...message, draftKey })).toEqual({ ...message, draftKey });
});

it('accepts the host notice that a hidden view is shown again', () => {
  expect(parseExtensionMessage({ type: 'view/shown' })).toEqual({ type: 'view/shown' });
});

it('asks the host to show a sending session, but only the folder for a plain session link', async () => {
  const requests: unknown[] = [];
  vi.stubGlobal('window', Object.assign(new EventTarget(), {
    __sendToExtension: (message: unknown) => { requests.push(message); },
  }));
  try {
    const { client } = await import('../vendor/webview/lib/client');
    void client.varro.session.openReference('ses_source', { reveal: true }).catch(() => {});
    void client.varro.session.openReference('ses_source').catch(() => {});
    await Promise.resolve();
    // RestProxy.kt reads `reveal` from this body.
    expect(requests).toMatchObject([
      { type: 'api/request', payload: { method: 'POST', path: '/varro/session/ses_source/reference', body: { reveal: true } } },
      { type: 'api/request', payload: { method: 'POST', path: '/varro/session/ses_source/reference' } },
    ]);
  } finally {
    vi.unstubAllGlobals();
  }
});
