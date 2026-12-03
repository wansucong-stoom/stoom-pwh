// The Android adapter uses the installed Studio's parser and existing autosave store.
// Fail the build if an editor update changes any of the integration points.
export function integrateAndroidEditor(source) {
  let editor = source;
  function replaceOnce(before, after) {
    const first = editor.indexOf(before);
    if (first < 0 || editor.indexOf(before, first + before.length) >= 0) {
      throw Error('The Android editor integration point changed: ' + before);
    }
    editor = editor.slice(0, first) + after + editor.slice(first + before.length);
  }

  // The WASM loader swaps documents only after parsing succeeds. Keep the old
  // canvas, cursor and history until the existing prepareDocumentLoad runs.
  replaceOnce('X?.showBlankPage(), i.dataReadProgressShown', 'i.dataReadProgressShown');
  replaceOnce('suppressDialogs: !0 }),\n\tsaved: fz', 'suppressDialogs: !0, skipRecent: !0 }),\n\tsaved: fz');
  replaceOnce('exportBytes: () => J.exportHwp(),', `exportBytes: () => {
    const draft = J.exportHwpxWithReport();
    if (draft.contentLoss.count) throw Error("일부 요소를 보존할 수 없어 복구본을 만들지 못했습니다.");
    return draft.bytes;
  },`);
  replaceOnce('if (globalThis.pwhEditor?.interacting?.()) {', 'if (e !== "android-background" && globalThis.pwhEditor?.interacting?.()) {');
  replaceOnce('uz.connect(Y), zD(', `window.pwhAndroidRecovery = {
    currentId: () => uz.getCurrentDraftId(),
    forget: HP,
    discard: () => uz.discardCurrentDraft("android-discard"),
    checkpoint: () => lz.isDirty() ? uz.flushNow("android-background") : Promise.resolve()
  };
  uz.connect(Y), zD(`);
  replaceOnce('idleDelayMs: e.idleDelaySeconds * 1e3', 'idleDelayMs: Math.min(e.idleDelaySeconds, 3) * 1e3');
  // The Studio owns the prefix and the continuation, including when Ctrl stays down.
  // Native file actions run only after the Studio has declined the key sequence.
  replaceOnce('if (E_(this, e)) return;', 'if (E_(this, e) || window.pwhAndroidFileShortcut?.(e)) return;');
  replaceOnce('window.pwhAndroidRecovery = {', `window.pwhAndroidEditorKeys = {
    letter: x_,
    command: event => R_(event, L_),
    matches: event => !!(w_(event, x_(event)) || R_(event, L_))
  };
  window.pwhAndroidRecovery = {`);
  return editor;
}
