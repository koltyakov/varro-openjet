import createPurifier, {
  type Config,
  type DOMPurify,
  type WindowLike,
} from '../node_modules/dompurify/dist/purify.es.mjs';

// Varro 0.38.8 expects a fragment even when DOMPurify rejects the input.
// Keep the Markdown instance's hooks separate from the default SVG sanitizer.
function forRenderer(purifier: DOMPurify) {
  function sanitize(source: string, config: Config & { RETURN_DOM_FRAGMENT: true }): DocumentFragment;
  function sanitize(source: string, config: Config & { RETURN_DOM_FRAGMENT?: false }): string;
  function sanitize(source: string, config: Config): string | DocumentFragment {
    if (config.RETURN_DOM_FRAGMENT) {
      return purifier.sanitize(source, { ...config, RETURN_DOM_FRAGMENT: true }) ?? document.createDocumentFragment();
    }
    return purifier.sanitize(source, config);
  }
  return { sanitize, addHook: purifier.addHook };
}

export default Object.assign(
  (root: WindowLike) => forRenderer(createPurifier(root)),
  forRenderer(createPurifier),
);
