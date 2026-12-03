import { afterEach, expect, it, vi } from 'vitest';
import purifier from './markdown-purifier';

const { sanitize } = vi.hoisted(() => ({ sanitize: vi.fn() }));
vi.mock('../node_modules/dompurify/dist/purify.es.mjs', () => ({
  default: Object.assign(() => ({ sanitize }), { sanitize }),
}));

afterEach(() => vi.unstubAllGlobals());

it('renders an empty fragment when the Markdown or SVG sanitizer rejects the input', () => {
  const document = { createDocumentFragment: vi.fn(() => ({})) };
  vi.stubGlobal('document', document);
  sanitize.mockReturnValue(null);
  for (const renderer of [purifier, purifier(globalThis)]) {
    expect(renderer.sanitize('unparseable', { RETURN_DOM_FRAGMENT: true })).toEqual({});
  }
  expect(document.createDocumentFragment).toHaveBeenCalledTimes(2);
  const vetted = {};
  sanitize.mockReturnValue(vetted);
  expect(purifier.sanitize('valid', { RETURN_DOM_FRAGMENT: true })).toBe(vetted);
  sanitize.mockReturnValue('');
  expect(purifier.sanitize('removed', {})).toBe('');
});
