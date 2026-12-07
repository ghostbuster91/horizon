// GHE pages, after horizon.js: from the content script registered at run time for the GHE
// the options name, or injected by the background where a browser does not act on that
// registration (ContentScripts.ensureRunning). Whichever comes second starts nothing.
if (globalThis.horizonStarted !== true) {
  globalThis.horizonStarted = true;
  horizonContent();
}
