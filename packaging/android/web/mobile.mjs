import {bytesToBase64} from './base64-bytes.mjs';
import {validateCustomList} from './auto-fill-lists.mjs';

const origin = 'https://appassets.androidplatform.net';
const status = document.getElementById('mobile-status');
const title = document.getElementById('mobile-name');
const recoveryBanner = document.getElementById('mobile-recovery');
const recoveryDialog = document.getElementById('mobile-recovery-dialog');
const recoverySelect = document.getElementById('mobile-recovery-select');
const buttons = ['new', 'open', 'save'].map(name => document.getElementById('mobile-' + name));
const pending = new Map();
let messageId = 0;
let port;
let ready = false;
let busy = false;
let externalDocument = false;
let name = '새 문서.hwpx';
let restoredDraftId;
let autoFillQueue = Promise.resolve();

window.pwhAutoFillLists = ({upsert, remove} = {}) => {
  const request = autoFillQueue.then(async () => {
    if (upsert && remove !== undefined) throw Error('목록 추가와 삭제는 따로 요청하세요.');
    const {value} = await send('readAutoFill');
    let lists = JSON.parse(value).map(validateCustomList);
    if (upsert) {
      const list = validateCustomList(upsert);
      lists = [...lists.filter(value => value.id !== list.id), list];
      if (lists.length > 100) throw Error('사용자 정의 목록은 100개까지 저장할 수 있습니다.');
    }
    if (remove !== undefined) {
      if (typeof remove !== 'string') throw Error('목록을 선택하세요.');
      lists = lists.filter(value => value.id !== remove);
    }
    if (upsert || remove !== undefined) await send('writeAutoFill', {value: JSON.stringify(lists)});
    return lists;
  });
  autoFillQueue = request.catch(() => {});
  return request;
};

function notice(message, error = false) {
  status.textContent = message;
  status.dataset.error = String(error);
}

function refreshButtons() {
  for (const button of buttons) button.disabled = !ready || !port || busy;
}

function send(action, data = {}) {
  return new Promise((resolve, reject) => {
    if (!port) {
      reject(Error('안드로이드 파일 기능이 연결되지 않았습니다.'));
      return;
    }
    const id = ++messageId;
    pending.set(id, {resolve, reject});
    port.postMessage(JSON.stringify({id, action, ...data}));
  });
}

window.addEventListener('message', event => {
  const nativeOrigin = !event.source && (event.origin === '' || event.origin === 'null');
  if (port || (event.origin !== origin && !nativeOrigin) || event.data !== 'pwh.android.connect' || event.ports.length !== 1) return;
  port = event.ports[0];
  port.onmessage = event => {
    const result = JSON.parse(event.data);
    if (result.event === 'close') {
      if (recoveryDialog.open) recoveryDialog.close();
      else if (!ready) void send('finish');
      else run(closeDocument);
      return;
    }
    if (result.event === 'externalDocument') {
      externalDocument = true;
      openExternalDocument();
      return;
    }
    const request = pending.get(result.id);
    if (!request) return;
    pending.delete(result.id);
    if (result.error) request.reject(Error(result.error));
    else request.resolve(result);
  };
  refreshButtons();
  if (ready) void send('ready');
});

function editor() {
  return window.pwhEditor;
}

function command(id) {
  return window.rhwpStudio.automation.execute(id);
}

function pastePosition() {
  const {cursor, selection, documentState} = editor().context();
  return JSON.stringify([documentState.documentEpoch, documentState.changeSeq, cursor, selection]);
}

async function pasteDocument(plainText = false) {
  const input = document.activeElement;
  if (!isDocumentInput(input)) return;
  const expected = pastePosition();
  const {text, html} = await send('clipboard');
  if (!text && !html) return;
  if (input !== document.activeElement || expected !== pastePosition()) {
    throw Error('문서의 입력 위치가 바뀌었습니다. 원하는 위치에서 다시 붙여넣어 주세요.');
  }
  const data = new DataTransfer();
  if (text) data.setData('text/plain', text);
  if (html && !plainText) data.setData('text/html', html);
  input.dispatchEvent(new ClipboardEvent('paste', {clipboardData: data, bubbles: true, cancelable: true}));
}

window.pwhReadNativeClipboard = () => send('clipboard');
window.addEventListener('pwh-native-paste-request', event => {
  event.preventDefault();
  run(pasteDocument);
});

function keepPageFitted() {
  const viewport = document.getElementById('scroll-container');
  let width = viewport.clientWidth;
  let frame;
  new ResizeObserver(() => {
    if (viewport.clientWidth === width) return;
    width = viewport.clientWidth;
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(() => {
      // Studio persists the fit mode when the user chooses a zoom command.
      let mode;
      try { mode = JSON.parse(localStorage.getItem('rhwp-settings'))?.view?.zoomFitMode; } catch {}
      if (mode === 'fitWidth' || mode === 'fitPage') {
        void command(mode === 'fitWidth' ? 'view:zoom-fit-width' : 'view:zoom-fit-page');
      }
    });
  }).observe(viewport);
}

function compactRibbonToggle() {
  const standard = document.getElementById('toolbox-basic-toggle');
  const toggle = document.createElement('button');
  toggle.type = 'button';
  toggle.className = 'mobile-ribbon-toggle';
  toggle.textContent = '도구';
  toggle.setAttribute('aria-controls', 'icon-toolbar');
  toggle.setAttribute('aria-expanded', 'false');
  toggle.addEventListener('click', () => {
    const open = toggle.getAttribute('aria-expanded') === 'false';
    toggle.setAttribute('aria-expanded', String(open));
    document.documentElement.classList.toggle('mobile-ribbon-open', open);
    if (open && standard.getAttribute('aria-expanded') === 'false') void command('view:toolbox-basic');
  });
  standard.after(toggle);
}

function mayDiscard() {
  return !editor()?.status()?.documentState?.dirty ||
    window.confirm('저장하지 않은 변경 사항이 있습니다. 변경 내용을 버리시겠어요?');
}

function revision() {
  const state = editor().status().documentState;
  return [state?.documentEpoch, state?.changeSeq].join('/');
}

async function closeDocument() {
  if (!mayDiscard()) return;
  if (editor().status().documentState?.dirty) {
    await window.pwhAndroidRecovery.discard();
    await forgetRestoredDraft();
  }
  await send('finish');
}

async function forgetRestoredDraft() {
  if (!restoredDraftId) return;
  try {
    await window.pwhAndroidRecovery.forget(restoredDraftId);
    restoredDraftId = undefined;
  } catch {
    notice('이전 복구본을 지우지 못했습니다. 파일 메뉴에서 확인해 주세요.', true);
  }
}

async function recoveryDrafts() {
  const current = window.pwhAndroidRecovery.currentId();
  return (await editor().legacyDrafts()).filter(draft => draft.id !== current && draft.id !== restoredDraftId && draft.data?.byteLength);
}

async function refreshRecoveryBanner() {
  recoveryBanner.hidden = (await recoveryDrafts()).length === 0;
}

async function showRecovery() {
  const drafts = await recoveryDrafts();
  if (!drafts.length) {
    recoveryBanner.hidden = true;
    notice('복구할 문서가 없습니다.');
    return;
  }
  recoverySelect.replaceChildren();
  for (const draft of drafts) {
    const when = new Date(draft.savedAt).toLocaleString('ko-KR');
    recoverySelect.add(new Option(`${draft.fileName} · ${when}`, draft.id));
  }
  recoveryDialog.showModal();
}

async function restoreDraft() {
  if (!mayDiscard()) return;
  const draft = (await recoveryDrafts()).find(value => value.id === recoverySelect.value);
  if (!draft) throw Error('복구본을 다시 선택해 주세요.');
  await replaceDocument(new Uint8Array(draft.data), draft.fileName || '복구 문서.hwpx');
  restoredDraftId = draft.id;
  editor().recovered();
  await window.pwhAndroidRecovery.checkpoint();
  await refreshRecoveryBanner();
  notice('복구본을 열었습니다. 저장할 위치를 선택해 주세요.');
}

document.getElementById('mobile-recovery-open').addEventListener('click', () => run(showRecovery));
document.getElementById('mobile-recovery-close').addEventListener('click', () => recoveryDialog.close());
document.getElementById('mobile-recovery-restore').addEventListener('click', () => {
  recoveryDialog.close();
  run(restoreDraft);
});
recoveryDialog.addEventListener('close', openExternalDocument);
document.addEventListener('visibilitychange', () => {
  if (document.hidden && ready) void window.pwhAndroidRecovery.checkpoint();
});

function setName(value) {
  name = value;
  title.textContent = value.replace(/\.hwpx$/i, '');
  document.title = 'Pwh · ' + value;
}

function run(action) {
  if (!ready || !port || busy) return;
  busy = true;
  refreshButtons();
  action().catch(error => notice(error.message || '문서를 처리하지 못했습니다.', true)).finally(() => {
    busy = false;
    refreshButtons();
    openExternalDocument();
  });
}

async function newDocument() {
  if (!mayDiscard()) return;
  const response = await fetch('./blank.hwpx');
  if (!response.ok) throw Error('빈 문서를 준비할 수 없습니다.');
  await replaceDocument(new Uint8Array(await response.arrayBuffer()), '새 문서.hwpx');
  notice('');
}

function openExternalDocument() {
  if (!externalDocument || !ready || !port || busy || recoveryDialog.open) return;
  externalDocument = false;
  run(async () => readSelectedDocument(await send('externalDocument', {cancelled: !mayDiscard()})));
}

async function openDocument() {
  if (mayDiscard()) await readSelectedDocument(await send('open'));
}

async function readSelectedDocument(selected) {
  if (selected.cancelled) return;
  const expected = revision();
  notice('문서를 여는 중입니다.');
  try {
    const response = await fetch('/document/' + encodeURIComponent(selected.token));
    if (!response.ok) throw Error('선택한 문서를 읽을 수 없습니다.');
    const bytes = new Uint8Array(await response.arrayBuffer());
    if (expected !== revision()) throw Error('열기를 준비하는 동안 현재 문서가 바뀌었습니다. 다시 시도해 주세요.');
    await replaceDocument(bytes, selected.name);
    notice('문서를 열었습니다.');
  } finally {
    await send('releaseOpenFile', {token: selected.token});
  }
}

async function replaceDocument(bytes, nextName) {
  const before = editor().status().documentState;
  const previous = before?.dirty ? editor().recoveryExport() : null;
  try {
    await editor().load(bytes, nextName);
  } catch (error) {
    // A parser exception leaves the original WASM document and view in place.
    if (previous && !previous.contentLoss.count && editor().status().documentState?.documentEpoch !== before?.documentEpoch) {
      await editor().load(previous.bytes, name);
      editor().recovered();
    }
    if (error?.name === 'DocumentOpenCancelledError') throw Error('문서 열기를 취소했습니다.');
    throw Error('문서를 열 수 없습니다. HWP/HWPX 파일의 형식과 상태를 확인해 주세요.');
  }
  await forgetRestoredDraft();
  setName(nextName);
  await command('view:zoom-fit-width');
}

async function saveDocument() {
  const before = editor().status().documentState;
  const artifact = editor().export();
  if (artifact.contentLoss.count) throw Error('원본의 일부 요소를 보존할 수 없어 저장을 중단했습니다.');
  notice('저장할 사본을 준비하는 중입니다.');
  await send('beginSave', {size: artifact.bytes.length, name});
  try {
    await sendChunks(artifact.bytes);
    const result = await send('save');
    if (result.cancelled) {
      notice('저장을 취소했습니다.');
      return;
    }
    const current = editor().status().documentState;
    if (before?.documentEpoch === current?.documentEpoch && before?.changeSeq === current?.changeSeq) {
      await editor().saved(result.name);
      setName(result.name);
      await forgetRestoredDraft();
      await refreshRecoveryBanner();
    }
    notice(result.name + ' 저장 완료');
  } catch (error) {
    await send('abortSave');
    throw error;
  }
}

async function sendChunks(bytes) {
  const chunkSize = 128 * 1024;
  for (let offset = 0; offset < bytes.length; offset += chunkSize) {
    const data = bytesToBase64(bytes.subarray(offset, offset + chunkSize));
    await send('saveChunk', {offset, data});
  }
}

async function printDocument() {
  const {pages, documentState} = editor().outputInfo();
  const {width, height} = pages[0];
  await send('beginPrint', {name, pageCount: pages.length,
    widthMils: Math.round(width * 1000 / 96), heightMils: Math.round(height * 1000 / 96)});
  try {
    for (const {pageIndex} of pages) {
      notice(`인쇄 페이지를 준비하는 중입니다. (${pageIndex + 1}/${pages.length})`);
      const page = await editor().renderOutputPng(pageIndex, 150, documentState);
      const bytes = new Uint8Array(await page.arrayBuffer());
      await send('beginPrintPage', {size: bytes.length});
      await sendChunks(bytes);
      await send('finishPrintPage');
    }
    await send('print');
    notice('');
  } catch (error) {
    await send('abortPrint');
    throw error;
  }
}

const actions = {'file:new-doc': newDocument, 'file:open': openDocument, 'file:save': saveDocument,
  'file:save-as': saveDocument, 'file:save-as-hwpx': saveDocument, 'file:print': printDocument,
  'file:android-recovery': showRecovery};
buttons.forEach((button, index) => button.addEventListener('click', () => run([newDocument, openDocument, saveDocument][index])));
document.addEventListener('click', event => {
  const action = actions[event.target.closest?.('[data-cmd]')?.dataset.cmd];
  if (!action) return;
  event.preventDefault();
  event.stopImmediatePropagation();
  const menu = event.target.closest('.menu-dropdown');
  if (menu) document.dispatchEvent(new MouseEvent('mousedown', {bubbles: true}));
  run(action);
}, true);
function documentInput() {
  return window.rhwpStudio?.plugins?.deps.getInputHandler()?.textarea;
}

function isDocumentInput(element) {
  return !!element && element === documentInput();
}

function dialogOwnsKeyboard() {
  return recoveryDialog.open || [...document.querySelectorAll('.modal-overlay')].some(
    dialog => dialog.getClientRects().length && getComputedStyle(dialog).visibility === 'visible'
  );
}

function usesOwnKeyboard(target) {
  return !!target.closest?.('input, textarea, select, [contenteditable], [role="dialog"], [role="menu"]')
    && !isDocumentInput(target);
}

function fileShortcut(event) {
  const keys = window.pwhAndroidEditorKeys;
  if (!keys) return;
  const control = event.ctrlKey || event.metaKey;
  if (control && !event.altKey && keys.letter(event) === 'v' && isDocumentInput(event.target)) {
    return () => pasteDocument(event.shiftKey);
  }
  const id = keys.command(event);
  return id === 'file:print-to-pdf' ? printDocument : actions[id];
}

function consumeShortcut(event) {
  event.preventDefault();
  event.stopImmediatePropagation();
}

window.pwhAndroidFileShortcut = event => {
  const action = ready && fileShortcut(event);
  if (!action || dialogOwnsKeyboard()) return false;
  consumeShortcut(event);
  if (!event.repeat) run(action);
  return true;
};

window.pwhAndroidPhysicalAltKey = (letter, shiftKey, repeat) => {
  const target = document.activeElement;
  if (!ready || !target || usesOwnKeyboard(target) || dialogOwnsKeyboard()) return false;
  const event = new KeyboardEvent('keydown', {
    key: shiftKey ? letter.toUpperCase() : letter,
    code: 'Key' + letter.toUpperCase(),
    altKey: true,
    shiftKey,
    repeat,
    bubbles: true,
    cancelable: true
  });
  return window.pwhAndroidEditorKeys.matches(event) && !target.dispatchEvent(event);
};

document.addEventListener('keydown', event => {
  if (!ready || event.defaultPrevented || isDocumentInput(event.target)) return;
  if (!(event.ctrlKey || event.metaKey || event.altKey || /^F\d+$/.test(event.key))) return;
  if (usesOwnKeyboard(event.target) || dialogOwnsKeyboard()) return;
  const input = documentInput();
  if (input && window.pwhAndroidEditorKeys.matches(event)) {
    input.focus({preventScroll: true});
    if (document.activeElement === input) {
      const routed = new KeyboardEvent('keydown', {
        key: event.key,
        code: event.code,
        location: event.location,
        repeat: event.repeat,
        isComposing: event.isComposing,
        ctrlKey: event.ctrlKey,
        metaKey: event.metaKey,
        altKey: event.altKey,
        shiftKey: event.shiftKey,
        bubbles: true,
        cancelable: true
      });
      if (!input.dispatchEvent(routed)) {
        consumeShortcut(event);
        return;
      }
    }
  }
  window.pwhAndroidFileShortcut(event);
}, true);

async function boot() {
  window.__PWH_SECTION_EDIT__ = true;
  window.pwhWasmBytes = fetch('./rhwp_bg.wasm').then(response => {
    if (!response.ok) throw Error('조판 코어를 불러올 수 없습니다.');
    return response.arrayBuffer();
  });
  await import('./editor.js');
  await editor().ready();
  const blank = await fetch('./blank.hwpx');
  if (!blank.ok) throw Error('빈 문서를 불러올 수 없습니다.');
  await editor().load(new Uint8Array(await blank.arrayBuffer()), name);
  await command('view:zoom-fit-width');
  const menu = document.querySelector('[data-menu="file"] .menu-dropdown');
  if (menu) {
    if (!menu.querySelector('[data-cmd="file:print"]')) {
      const print = document.createElement('div');
      print.className = 'md-item';
      print.dataset.cmd = 'file:print';
      print.innerHTML = '<span class="md-icon icon-print"></span><span class="md-label">인쇄</span><span class="md-shortcut">Ctrl+P</span>';
      menu.insertBefore(print, menu.querySelector('[data-cmd="file:about"]'));
    }
    const recovery = document.createElement('div');
    recovery.className = 'md-item';
    recovery.dataset.cmd = 'file:android-recovery';
    recovery.innerHTML = '<span class="md-icon"></span><span class="md-label">복구본 보기</span>';
    menu.insertBefore(recovery, menu.querySelector('[data-cmd="file:about"]'));
  }
  ready = true;
  compactRibbonToggle();
  keepPageFitted();
  refreshButtons();
  notice('');
  await refreshRecoveryBanner().catch(() => notice('저장된 복구본을 확인하지 못했습니다.', true));
  if (port) void send('ready');
}

boot().catch(error => notice(error.message || '편집기를 시작할 수 없습니다.', true));
