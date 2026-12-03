package win.stoom.pwh.preview;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.webkit.WebChromeClient;
import android.webkit.ValueCallback;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.json.JSONException;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private static final String HOME = ORIGIN + "/assets/index.html";
    private static final String HWPX = "application/vnd.hancom.hwpx";
    private static final int PICK_OPEN = 1;
    private static final int PICK_SAVE = 2;
    private static final int PICK_IMAGE = 3;
    private static final int CHUNK_SIZE = 128 * 1024;

    private final ExecutorService files = Executors.newSingleThreadExecutor();
    private WebView web;
    private WebMessagePort port;
    private int openRequest;
    private int saveRequest;
    private ValueCallback<Uri[]> imageRequest;
    private Uri externalDocument;
    private volatile OpenFile opened;
    private SaveFile pendingSave;
    private PrintTransfer pendingPrint;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        receiveDocument(getIntent());
        web = new WebView(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(7, 16, 25));
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets inset = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(inset.left, inset.top, inset.right, inset.bottom);
                return insets;
            });
        }
        setContentView(root);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                                        FileChooserParams parameters) {
                String[] types = parameters.getAcceptTypes();
                if (types.length == 0 || openRequest != 0 || saveRequest != 0 || imageRequest != null) {
                    callback.onReceiveValue(null);
                    return true;
                }
                for (String type : types) {
                    if (!type.startsWith("image/")) {
                        callback.onReceiveValue(null);
                        return true;
                    }
                }
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                picker.addCategory(Intent.CATEGORY_OPENABLE);
                picker.setType("image/*");
                picker.putExtra(Intent.EXTRA_MIME_TYPES, types);
                imageRequest = callback;
                try {
                    startActivityForResult(picker, PICK_IMAGE);
                } catch (android.content.ActivityNotFoundException unavailable) {
                    imageRequest = null;
                    callback.onReceiveValue(null);
                }
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !HOME.equals(request.getUrl().toString());
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (!"GET".equals(request.getMethod())) return missing();
                Uri url = request.getUrl();
                if (!"https".equals(url.getScheme()) || !"appassets.androidplatform.net".equals(url.getAuthority())
                        || url.getQuery() != null) return missing();
                String path = url.getPath();
                if (path == null) return missing();
                try {
                    OpenFile document = opened;
                    if (document != null && path.equals("/document/" + document.token)) {
                        return new WebResourceResponse("application/octet-stream", null, 200, "OK",
                            Collections.singletonMap("Cache-Control", "no-store"), new FileInputStream(document.file));
                    }
                    String type = contentType(path);
                    if (type != null) {
                        String asset = path.substring("/assets/".length());
                        return new WebResourceResponse(type, textType(type) ? "UTF-8" : null,
                            getAssets().open(asset));
                    }
                } catch (IOException ignored) {
                    return missing();
                }
                return missing();
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (HOME.equals(url) && port == null) connectEditor(view);
            }
        });
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        files.execute(this::removeOldTransfers);
        web.loadUrl(HOME);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        int modifiers = event.getMetaState();
        if (port == null || web == null || !web.hasFocus() || event.getAction() != KeyEvent.ACTION_DOWN
                || key < KeyEvent.KEYCODE_A || key > KeyEvent.KEYCODE_Z
                || (modifiers & KeyEvent.META_ALT_LEFT_ON) == 0
                || (modifiers & KeyEvent.META_ALT_RIGHT_ON) != 0 || event.isCtrlPressed() || event.isMetaPressed()) {
            return super.dispatchKeyEvent(event);
        }

        // Left Alt can turn a physical letter into a dead key before Chromium delivers it.
        // Let the editor try its shortcut first. Preserve Android input where it declines.
        char letter = (char) ('a' + key - KeyEvent.KEYCODE_A);
        web.evaluateJavascript("window.pwhAndroidPhysicalAltKey?.('" + letter + "',"
                + event.isShiftPressed() + "," + (event.getRepeatCount() != 0) + ")",
                handled -> {
                    if (!"true".equals(handled) && web != null && web.hasFocus() && hasWindowFocus()) {
                        super.dispatchKeyEvent(event);
                    }
                });
        return true;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receiveDocument(intent);
    }

    private void receiveDocument(Intent intent) {
        Uri uri = intent == null ? null : intent.getData();
        if (uri != null && Intent.ACTION_VIEW.equals(intent.getAction()) && "content".equals(uri.getScheme())) {
            externalDocument = uri;
            notifyExternalDocument();
        }
    }

    private void notifyExternalDocument() {
        if (externalDocument != null) send(object("event", "externalDocument"));
    }

    private static String contentType(String path) {
        switch (path) {
            case "/assets/index.html": return "text/html";
            case "/assets/mobile.css":
            case "/assets/rhwp-studio.css": return "text/css";
            case "/assets/editor.js":
            case "/assets/mobile.mjs":
            case "/assets/auto-fill-lists.mjs":
            case "/assets/base64-bytes.mjs": return "text/javascript";
            case "/assets/pwh-icon.png": return "image/png";
            case "/assets/rhwp_bg.wasm": return "application/wasm";
            case "/assets/blank.hwpx": return HWPX;
            default: return null;
        }
    }

    private static boolean textType(String type) {
        return type.startsWith("text/");
    }

    private static WebResourceResponse missing() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
            Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }

    private void connectEditor(WebView view) {
        WebMessagePort[] channel = view.createWebMessageChannel();
        port = channel[0];
        port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort origin, WebMessage message) {
                try {
                    JSONObject request = new JSONObject(message.getData());
                    int id = request.getInt("id");
                    dispatch(id, request.getString("action"), request);
                } catch (JSONException ignored) {
                    // Only complete messages from the bundled editor trigger work.
                }
            }
        });
        view.postWebMessage(new WebMessage("pwh.android.connect", new WebMessagePort[]{channel[1]}), Uri.parse(ORIGIN));
    }

    private void dispatch(int id, String action, JSONObject request) {
        if (id < 1) return;
        switch (action) {
            case "ready":
                reply(id, new JSONObject());
                notifyExternalDocument();
                break;
            case "clipboard":
                readClipboard(id);
                break;
            case "readAutoFill":
                files.execute(() -> reply(id, object("value", autoFillPreferences().getString("lists", "[]"))));
                break;
            case "writeAutoFill":
                files.execute(() -> saveAutoFill(id, request.optString("value", "")));
                break;
            case "externalDocument":
                Uri uri = externalDocument;
                externalDocument = null;
                if (uri == null || request.optBoolean("cancelled")) reply(id, object("cancelled", true));
                else files.execute(() -> loadSelected(id, uri));
                break;
            case "open":
                if (openRequest != 0 || saveRequest != 0 || imageRequest != null) {
                    fail(id, "이미 문서 창이 열려 있습니다.");
                    return;
                }
                openRequest = id;
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                picker.addCategory(Intent.CATEGORY_OPENABLE);
                picker.setType("*/*");
                launchPicker(picker, PICK_OPEN, id);
                break;
            case "beginSave":
                files.execute(() -> beginSave(id, request));
                break;
            case "beginPrint":
                files.execute(() -> beginPrint(id, request));
                break;
            case "beginPrintPage":
                files.execute(() -> beginPrintPage(id, request));
                break;
            case "finishPrintPage":
                files.execute(() -> finishPrintPage(id));
                break;
            case "print":
                files.execute(() -> showPrint(id));
                break;
            case "abortPrint":
                files.execute(() -> {
                    clearPrint();
                    reply(id, new JSONObject());
                });
                break;
            case "saveChunk":
                files.execute(() -> writeChunk(id, request));
                break;
            case "save":
                files.execute(() -> showSave(id));
                break;
            case "abortSave":
                files.execute(() -> {
                    clearSave();
                    reply(id, new JSONObject());
                });
                break;
            case "releaseOpenFile":
                files.execute(() -> {
                    OpenFile document = opened;
                    if (document != null && document.token.equals(request.optString("token"))) {
                        opened = null;
                        document.file.delete();
                    }
                    reply(id, new JSONObject());
                });
                break;
            case "finish":
                reply(id, new JSONObject());
                finish();
                break;
            default:
                fail(id, "지원하지 않는 파일 작업입니다.");
        }
    }

    private SharedPreferences autoFillPreferences() {
        return getSharedPreferences("pwh-auto-fill", MODE_PRIVATE);
    }

    private void saveAutoFill(int id, String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > 1000000) {
            fail(id, "자동 채우기 목록의 전체 저장 용량을 초과했습니다.");
            return;
        }
        if (autoFillPreferences().edit().putString("lists", value).commit()) reply(id, new JSONObject());
        else fail(id, "자동 채우기 목록을 저장하지 못했습니다.");
    }

    private void readClipboard(int id) {
        try {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (!hasWindowFocus() || clipboard == null) {
                fail(id, "Pwh 편집 화면에서 다시 붙여넣어 주세요.");
                return;
            }
            ClipData data = clipboard.getPrimaryClip();
            JSONObject values = new JSONObject();
            if (data != null && data.getItemCount() > 0) {
                ClipData.Item item = data.getItemAt(0);
                CharSequence text = item.getText();
                if (text != null) values.put("text", text.toString());
                if (item.getHtmlText() != null) values.put("html", item.getHtmlText());
            }
            reply(id, values);
        } catch (RuntimeException | JSONException error) {
            fail(id, "안드로이드 클립보드를 읽지 못했습니다.");
        }
    }

    private void launchPicker(Intent intent, int code, int id) {
        try {
            startActivityForResult(intent, code);
        } catch (android.content.ActivityNotFoundException error) {
            if (code == PICK_OPEN) openRequest = 0;
            else {
                saveRequest = 0;
                files.execute(this::clearSave);
            }
            fail(id, "기기에 문서 선택 앱이 없습니다.");
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent intent) {
        super.onActivityResult(code, result, intent);
        if (code == PICK_IMAGE) {
            ValueCallback<Uri[]> callback = imageRequest;
            imageRequest = null;
            Uri selected = result == RESULT_OK && intent != null ? intent.getData() : null;
            if (callback != null) callback.onReceiveValue(selected != null && "content".equals(selected.getScheme())
                ? new Uri[]{selected} : null);
            return;
        }
        if (code != PICK_OPEN && code != PICK_SAVE) return;
        int id = code == PICK_OPEN ? openRequest : saveRequest;
        if (code == PICK_OPEN) openRequest = 0;
        else saveRequest = 0;
        Uri uri = result == RESULT_OK && intent != null ? intent.getData() : null;
        if (uri == null) {
            if (code == PICK_SAVE) files.execute(this::clearSave);
            reply(id, object("cancelled", true));
            return;
        }
        if (!"content".equals(uri.getScheme())) {
            if (code == PICK_SAVE) files.execute(this::clearSave);
            fail(id, "안드로이드 문서 창에서 파일을 선택해 주세요.");
            return;
        }
        if (code == PICK_OPEN) files.execute(() -> loadSelected(id, uri));
        else files.execute(() -> saveSelected(id, uri));
    }

    private void loadSelected(int id, Uri uri) {
        File cache = null;
        try {
            String name = displayName(uri, "문서.hwpx");
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException();
                byte[] signature = new byte[8];
                int count = readPrefix(input, signature);
                boolean zip = count >= 4 && signature[0] == 'P' && signature[1] == 'K'
                    && signature[2] == 3 && signature[3] == 4;
                boolean hwp = count == 8 && java.util.Arrays.equals(signature,
                    new byte[]{(byte) 0xd0, (byte) 0xcf, 0x11, (byte) 0xe0, (byte) 0xa1, (byte) 0xb1, 0x1a, (byte) 0xe1});
                if (!zip && !hwp) {
                    fail(id, "HWP 또는 HWPX 문서를 선택해 주세요.");
                    return;
                }
                cache = File.createTempFile("pwh-open-", ".tmp", getCacheDir());
                try (OutputStream output = new FileOutputStream(cache)) {
                    output.write(signature, 0, count);
                    copy(input, output);
                }
                if (zip) {
                    try (ZipFile archive = new ZipFile(cache)) {
                        if (archive.getEntry("word/document.xml") != null && archive.getEntry("[Content_Types].xml") != null) {
                            fail(id, "Word 문서(DOCX)입니다. Pwh Desktop에서 HWPX로 저장한 뒤 열어 주세요.");
                            cache.delete();
                            return;
                        }
                    }
                    name = hwpxFileName(name);
                } else if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".hwp")) {
                    name += ".hwp";
                }
            }
            OpenFile previous = opened;
            opened = new OpenFile(cache);
            if (previous != null) previous.file.delete();
            JSONObject result = object("token", opened.token);
            result.put("name", name);
            reply(id, result);
        } catch (ZipException error) {
            if (cache != null) cache.delete();
            fail(id, "압축 구조가 손상된 문서입니다. 원본 파일을 확인해 주세요.");
        } catch (IOException | RuntimeException | JSONException error) {
            if (cache != null) cache.delete();
            fail(id, "선택한 문서를 읽을 수 없습니다.");
        }
    }

    private static int readPrefix(InputStream input, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int amount = input.read(buffer, offset, buffer.length - offset);
            if (amount < 0) break;
            offset += amount;
        }
        return offset;
    }

    private void beginSave(int id, JSONObject request) {
        clearSave();
        try {
            long size = request.getLong("size");
            String name = hwpxFileName(safeName(request.getString("name"), "문서.hwpx"));
            if (size < 4) throw new IOException();
            File cache = File.createTempFile("pwh-save-", ".tmp", getCacheDir());
            pendingSave = new SaveFile(cache, name, size, false);
            reply(id, new JSONObject());
        } catch (IOException | JSONException error) {
            fail(id, "저장할 문서를 준비할 수 없습니다.");
        }
    }

    private void writeChunk(int id, JSONObject request) {
        try {
            if (pendingSave == null || request.getLong("offset") != pendingSave.offset) throw new IOException();
            String data = request.getString("data");
            if (data.length() > ((CHUNK_SIZE + 2) / 3) * 4) throw new IOException();
            byte[] bytes = Base64.decode(data, Base64.NO_WRAP);
            if (bytes.length == 0 || bytes.length > CHUNK_SIZE
                    || bytes.length > pendingSave.size - pendingSave.offset) throw new IOException();
            if (pendingSave.offset == 0) {
                byte[] signature = pendingSave.png ? new byte[]{(byte) 0x89, 'P', 'N', 'G'} : new byte[]{'P','K',3,4};
                if (bytes.length < signature.length
                        || !java.util.Arrays.equals(signature, java.util.Arrays.copyOf(bytes, signature.length))) throw new IOException();
            }
            try (OutputStream output = new FileOutputStream(pendingSave.file, true)) {
                output.write(bytes);
            }
            pendingSave.offset += bytes.length;
            reply(id, new JSONObject());
        } catch (IOException | JSONException | IllegalArgumentException error) {
            clearSave();
            fail(id, "문서 저장용 데이터가 올바르지 않습니다.");
        }
    }

    private void showSave(int id) {
        SaveFile transfer = pendingSave;
        if (transfer == null || transfer.png || !transfer.complete()) {
            clearSave();
            fail(id, "저장 데이터가 모두 준비되지 않았습니다.");
            return;
        }
        showSavePicker(id, transfer.name);
    }

    private void showSavePicker(int id, String name) {
        runOnUiThread(() -> {
            if (isFinishing()) return;
            if (openRequest != 0 || saveRequest != 0 || imageRequest != null) {
                fail(id, "이미 문서 창이 열려 있습니다.");
                return;
            }
            saveRequest = id;
            Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.setType(HWPX);
            picker.putExtra(Intent.EXTRA_TITLE, name);
            launchPicker(picker, PICK_SAVE, id);
        });
    }

    private void beginPrint(int id, JSONObject request) {
        clearPrint();
        int count = request.optInt("pageCount");
        int width = request.optInt("widthMils");
        int height = request.optInt("heightMils");
        if (count < 1 || width < 1 || height < 1) {
            fail(id, "인쇄할 페이지나 용지 크기를 확인할 수 없습니다.");
            return;
        }
        pendingPrint = new PrintTransfer(safeName(request.optString("name"), "Pwh 문서"), count,
                                         printMediaSize(width, height));
        reply(id, new JSONObject());
    }

    private void beginPrintPage(int id, JSONObject request) {
        clearSave();
        try {
            long size = request.getLong("size");
            if (pendingPrint == null || pendingPrint.pages.size() >= pendingPrint.count || size < 8) throw new IOException();
            File cache = File.createTempFile("pwh-print-", ".png", getCacheDir());
            pendingSave = new SaveFile(cache, pendingPrint.name, size, true);
            reply(id, new JSONObject());
        } catch (IOException | JSONException error) {
            fail(id, "인쇄용 페이지를 준비할 수 없습니다.");
        }
    }

    private void finishPrintPage(int id) {
        if (pendingPrint == null || pendingSave == null || !pendingSave.png || !pendingSave.complete()) {
            fail(id, "인쇄용 페이지가 모두 준비되지 않았습니다.");
            return;
        }
        pendingPrint.pages.add(pendingSave.file);
        pendingSave = null;
        reply(id, new JSONObject());
    }

    private void showPrint(int id) {
        PrintTransfer transfer = pendingPrint;
        if (transfer == null || transfer.pages.size() != transfer.count) {
            fail(id, "인쇄 페이지를 다시 준비해 주세요.");
            return;
        }
        pendingPrint = null;
        runOnUiThread(() -> {
            String name = transfer.name.replaceFirst("(?i)\\.hwpx?$", "");
            AndroidPrintJob job = new AndroidPrintJob(this, name, transfer.pages);
            try {
                PrintManager manager = getSystemService(PrintManager.class);
                if (manager == null || isFinishing()) throw new IllegalStateException();
                PrintAttributes settings = new PrintAttributes.Builder()
                    .setMediaSize(transfer.paper)
                    .setMinMargins(PrintAttributes.Margins.NO_MARGINS).build();
                manager.print(name, job, settings);
                reply(id, new JSONObject());
            } catch (RuntimeException error) {
                job.onFinish();
                fail(id, "안드로이드 인쇄 창을 열 수 없습니다.");
            }
        });
    }

    private static PrintAttributes.MediaSize printMediaSize(int width, int height) {
        PrintAttributes.MediaSize[] standard = {
            PrintAttributes.MediaSize.ISO_A3, PrintAttributes.MediaSize.ISO_A4, PrintAttributes.MediaSize.ISO_A5,
            PrintAttributes.MediaSize.ISO_B4, PrintAttributes.MediaSize.ISO_B5, PrintAttributes.MediaSize.JIS_B4,
            PrintAttributes.MediaSize.JIS_B5, PrintAttributes.MediaSize.NA_LETTER, PrintAttributes.MediaSize.NA_LEGAL
        };
        for (PrintAttributes.MediaSize size : standard) {
            PrintAttributes.MediaSize oriented = width > height ? size.asLandscape() : size.asPortrait();
            if (Math.abs(oriented.getWidthMils() - width) <= 12 && Math.abs(oriented.getHeightMils() - height) <= 12) {
                return oriented;
            }
        }
        return new PrintAttributes.MediaSize("PWH_DOCUMENT", "원본 문서 용지", width, height);
    }

    private void saveSelected(int id, Uri uri) {
        SaveFile transfer = pendingSave;
        if (transfer == null) {
            fail(id, "저장할 문서를 다시 준비해 주세요.");
            return;
        }
        String name = displayName(uri, null);
        if (name != null && !hasHwpxExtension(name) && transfer.nameRetries < 2) {
            // The system can append a collision number after an unregistered extension.
            // Create a correctly named document through a fresh grant from the picker.
            removeEmptySaveDocument(uri);
            String suggested = hwpxFileName(name);
            if (transfer.nameRetries++ > 0) {
                String stem = transfer.name.substring(0, transfer.name.length() - ".hwpx".length());
                suggested = stem + " (" + UUID.randomUUID().toString().substring(0,8) + ").hwpx";
            }
            runOnUiThread(() -> Toast.makeText(this, "파일 이름을 조정했습니다. 저장을 다시 눌러 주세요.",
                                                Toast.LENGTH_LONG).show());
            showSavePicker(id, suggested);
            return;
        }
        try {
            if (!hasHwpxExtension(name)) throw new IOException("Unverified file extension");
            try (InputStream input = new FileInputStream(transfer.file);
                 OutputStream output = getContentResolver().openOutputStream(uri, "wt")) {
                if (output == null) throw new IOException();
                copy(input, output);
            }
            reply(id, object("name", name));
        } catch (IOException | RuntimeException error) {
            removeEmptySaveDocument(uri);
            fail(id, "문서를 저장하지 못했습니다. .hwpx로 끝나는 다른 이름이나 저장 위치를 선택해 주세요.");
        } finally {
            clearSave();
        }
    }

    private void removeEmptySaveDocument(Uri uri) {
        if (!DocumentsContract.isDocumentUri(this, uri)) return;
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0) && cursor.getLong(0) == 0) {
                // ACTION_CREATE_DOCUMENT gave this operation a new file, even on a name collision.
                DocumentsContract.deleteDocument(getContentResolver(), uri);
            }
        } catch (IOException | RuntimeException ignored) {
            // A provider can decline deletion. The edited document is still open.
        }
    }

    private static boolean hasHwpxExtension(String name) {
        return name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".hwpx");
    }

    private static String hwpxFileName(String name) {
        String fixed = name.replaceFirst("(?i)\\.hwpx((?: *\\(\\d+\\))+)$", "$1.hwpx");
        if (hasHwpxExtension(fixed)) return fixed;
        return fixed.replaceFirst("(?i)\\.hwp$", "") + ".hwpx";
    }

    private String displayName(Uri uri, String fallback) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return safeName(cursor.getString(0), fallback);
        } catch (RuntimeException ignored) {
            return fallback;
        }
        return fallback;
    }

    private static String safeName(String input, String fallback) {
        if (input == null) return fallback;
        String name = input.replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        return name.isEmpty() ? fallback : name;
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[CHUNK_SIZE];
        int count;
        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
    }

    private void clearSave() {
        if (pendingSave != null) pendingSave.file.delete();
        pendingSave = null;
    }

    private void clearPrint() {
        if (pendingSave != null && pendingSave.png) clearSave();
        if (pendingPrint != null) for (File file : pendingPrint.pages) file.delete();
        pendingPrint = null;
    }

    private void removeOldTransfers() {
        File[] stale = getCacheDir().listFiles((directory, name) ->
            name.startsWith("pwh-open-") || name.startsWith("pwh-save-") || name.startsWith("pwh-print-"));
        if (stale != null) for (File file : stale) file.delete();
    }

    private static JSONObject object(String name, Object value) {
        JSONObject object = new JSONObject();
        try {
            object.put(name, value);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        return object;
    }

    private void reply(int id, JSONObject result) {
        try {
            result.put("id", id);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        send(result);
    }

    private void fail(int id, String message) {
        reply(id, object("error", message));
    }

    private void send(JSONObject message) {
        runOnUiThread(() -> {
            if (port != null && !isFinishing()) port.postMessage(new WebMessage(message.toString()));
        });
    }

    @Override public void onBackPressed() {
        if (port == null) super.onBackPressed();
        else send(object("event", "close"));
    }

    @Override protected void onDestroy() {
        files.execute(() -> {
            clearSave();
            clearPrint();
            OpenFile document = opened;
            opened = null;
            if (document != null) document.file.delete();
        });
        files.shutdown();
        if (port != null) port.close();
        port = null;
        web.destroy();
        super.onDestroy();
    }

    private static final class OpenFile {
        final String token = UUID.randomUUID().toString();
        final File file;
        OpenFile(File file) { this.file = file; }
    }

    private static final class SaveFile {
        final File file;
        final String name;
        final long size;
        final boolean png;
        int nameRetries;
        long offset;
        SaveFile(File file, String name, long size, boolean png) {
            this.file = file;
            this.name = name;
            this.size = size;
            this.png = png;
        }
        boolean complete() { return offset == size && file.length() == size; }
    }

    private static final class PrintTransfer {
        final String name;
        final int count;
        final PrintAttributes.MediaSize paper;
        final List<File> pages = new ArrayList<>();
        PrintTransfer(String name, int count, PrintAttributes.MediaSize paper) {
            this.name = name;
            this.count = count;
            this.paper = paper;
        }
    }
}
