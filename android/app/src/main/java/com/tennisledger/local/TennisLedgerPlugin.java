package com.tennisledger.local;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.sqlite.SQLiteConstraintException;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

@CapacitorPlugin(name = "TennisLedger")
public final class TennisLedgerPlugin extends Plugin {
    private static final String TAG = "TennisLedger";
    private static final long WEB_IMPORT_PREVIEW_LIFETIME_MS = 15 * 60 * 1_000;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService webReader = Executors.newCachedThreadPool();
    private final WebLedgerImport webImport = new WebLedgerImport();
    private final Object webImportLock = new Object();
    private LedgerStore store;
    private WebImportRequest webImportRequest;
    private boolean pickerOpen;

    // Mutable request state is guarded by webImportLock.
    private static final class WebImportRequest {
        final long id;
        final WebLedgerImport.Cancellation cancellation = new WebLedgerImport.Cancellation();
        PluginCall prepareCall;
        JSONObject snapshot;
        long expiresAt;

        WebImportRequest(long id, PluginCall prepareCall) {
            this.id = id;
            this.prepareCall = prepareCall;
        }
    }

    @Override
    public void load() {
        store = new LedgerStore(getContext().getApplicationContext());
    }

    @Override
    protected void handleOnDestroy() {
        synchronized (webImportLock) {
            cancelWebImportLocked();
            webReader.shutdown();
        }
        worker.execute(() -> store.close());
        worker.shutdown();
    }

    @PluginMethod
    public void listLedgers(PluginCall call) {
        run(call, () -> new JSObject().put("ledgers", store.listLedgers()));
    }

    @PluginMethod
    public void listMembers(PluginCall call) {
        run(call, () -> new JSObject().put("members", store.listMembers(id(call, "ledgerId"))));
    }

    @PluginMethod
    public void listTransactions(PluginCall call) {
        run(call, () -> {
            long ledgerId = id(call, "ledgerId");
            Long beforeId = call.getData().isNull("beforeId") ? null : id(call, "beforeId");
            int limit = call.getData().isNull("limit") ? 101
                : (int) integer(call, "limit", 1, LedgerStore.MAX_PAGE_SIZE);
            return new JSObject().put("transactions", store.listTransactions(ledgerId, beforeId, limit));
        });
    }

    @PluginMethod
    public void createLedger(PluginCall call) {
        run(call, () -> new JSObject().put("ledger", store.createLedger(text(call, "name"))));
    }

    @PluginMethod
    public void renameLedger(PluginCall call) {
        run(call, () -> new JSObject().put("ledger", store.renameLedger(id(call, "ledgerId"), text(call, "name"))));
    }

    @PluginMethod
    public void deleteLedger(PluginCall call) {
        run(call, () -> {
            store.deleteLedger(id(call, "ledgerId"), text(call, "name"));
            return new JSObject();
        });
    }

    @PluginMethod
    public void addMember(PluginCall call) {
        run(call, () -> {
            long initialCents = integer(call, "initialCents", -LedgerStore.MAX_CENTS, LedgerStore.MAX_CENTS);
            long memberId = store.addMember(id(call, "ledgerId"), text(call, "name"), initialCents);
            return new JSObject().put("memberId", memberId);
        });
    }

    @PluginMethod
    public void adjustBalance(PluginCall call) {
        run(call, () -> {
            String note = call.getData().isNull("note") ? null : text(call, "note");
            long amount = integer(call, "amountCents", -LedgerStore.MAX_CENTS, LedgerStore.MAX_CENTS);
            long balance = store.adjustBalance(id(call, "ledgerId"), id(call, "memberId"), amount, note);
            return new JSObject().put("balanceCents", balance);
        });
    }

    @PluginMethod
    public void deleteMember(PluginCall call) {
        run(call, () -> {
            store.deleteMember(id(call, "ledgerId"), id(call, "memberId"), text(call, "name"));
            return new JSObject();
        });
    }

    @PluginMethod
    public void copyText(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            try {
                ClipboardManager clipboard = getContext().getSystemService(ClipboardManager.class);
                if (clipboard == null) {
                    call.reject("无法访问剪贴板。");
                    return;
                }
                clipboard.setPrimaryClip(ClipData.newPlainText("TennisLedger", text(call, "text")));
                call.resolve();
            } catch (IllegalArgumentException | SecurityException e) {
                call.reject("无法复制到账本剪贴板。");
            }
        });
    }

    @PluginMethod
    public void exportBackup(PluginCall call) {
        pickDocument(call, createDocument("application/json", "TennisLedger-" + date() + ".json"), "backupDestination");
    }

    @PluginMethod
    public void importBackup(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*");
        pickDocument(call, intent, "backupSource");
    }

    @PluginMethod
    public void prepareWebImport(PluginCall call) {
        Object emailValue = call.getData().remove("email");
        Object passwordValue = call.getData().remove("password");
        try {
            long requestId = id(call, "requestId");
            if (!(emailValue instanceof String email) || !(passwordValue instanceof String password)) {
                throw LedgerStore.invalid("请输入原网页版管理员邮箱和密码。");
            }
            synchronized (webImportLock) {
                if (webReader.isShutdown()) {
                    call.resolve(new JSObject().put("cancelled", true));
                    return;
                }
                cancelWebImportLocked();
                WebImportRequest request = new WebImportRequest(requestId, call);
                webImportRequest = request;
                webReader.execute(() -> readWebImport(request, email.trim(), password));
            }
        } catch (IllegalArgumentException e) {
            call.reject(e.getMessage());
        }
    }

    private void readWebImport(WebImportRequest request, String email, String password) {
        try {
            JSONObject snapshot = webImport.download(email, password, request.cancellation);
            synchronized (webImportLock) {
                if (webImportRequest == request) worker.execute(() -> prepareWebImportPreview(request, snapshot));
            }
        } catch (CancellationException e) {
            finishWebImportRead(request, null, null, null);
        } catch (IllegalArgumentException e) {
            finishWebImportRead(request, null, null, e.getMessage());
        } catch (RuntimeException e) {
            finishWebImportRead(request, null, null, "读取网页版账本失败，请重试。");
        }
    }

    private void prepareWebImportPreview(WebImportRequest request, JSONObject snapshot) {
        try {
            request.cancellation.check();
            store.assertImportNamesAvailable(snapshot);
            JSObject counts = importResult(LedgerStore.importCounts(snapshot));
            finishWebImportRead(request, snapshot, counts, null);
        } catch (CancellationException e) {
            finishWebImportRead(request, null, null, null);
        } catch (IllegalArgumentException e) {
            finishWebImportRead(request, null, null, e.getMessage());
        } catch (RuntimeException | JSONException e) {
            finishWebImportRead(request, null, null, "读取网页版账本失败，请重试。");
        }
    }

    private void finishWebImportRead(WebImportRequest request, JSONObject snapshot, JSObject counts,
        String errorMessage) {
        PluginCall prepareCall;
        synchronized (webImportLock) {
            if (webImportRequest != request) return;
            prepareCall = request.prepareCall;
            request.prepareCall = null;
            if (snapshot == null) {
                webImportRequest = null;
            } else {
                request.snapshot = snapshot;
                request.expiresAt = SystemClock.elapsedRealtime() + WEB_IMPORT_PREVIEW_LIFETIME_MS;
            }
        }
        if (errorMessage != null) {
            prepareCall.reject(errorMessage);
        } else if (snapshot == null) {
            prepareCall.resolve(new JSObject().put("cancelled", true));
        } else {
            prepareCall.resolve(counts);
        }
    }

    private void cancelWebImportLocked() {
        WebImportRequest request = webImportRequest;
        webImportRequest = null;
        if (request == null) return;
        request.cancellation.cancel(webReader);
        if (request.prepareCall != null) {
            request.prepareCall.resolve(new JSObject().put("cancelled", true));
            request.prepareCall = null;
        }
    }

    @PluginMethod
    public void applyWebImport(PluginCall call) {
        run(call, () -> {
            long requestId = id(call, "requestId");
            JSONObject snapshot;
            synchronized (webImportLock) {
                WebImportRequest request = webImportRequest;
                if (request == null || request.id != requestId || request.snapshot == null) {
                    throw LedgerStore.invalid("网页版导入预览已失效，请重新登录。");
                }
                webImportRequest = null;
                if (SystemClock.elapsedRealtime() >= request.expiresAt) {
                    throw LedgerStore.invalid("网页版导入预览已失效，请重新登录。");
                }
                snapshot = request.snapshot;
            }
            try {
                return importResult(store.restore(snapshot));
            } catch (JSONException | SQLiteConstraintException e) {
                throw LedgerStore.invalid("网页版账目缺失、重复或不一致，当前账本未改变。");
            }
        });
    }

    @PluginMethod
    public void discardWebImport(PluginCall call) {
        try {
            long requestId = id(call, "requestId");
            boolean cancelled;
            synchronized (webImportLock) {
                cancelled = webImportRequest != null && webImportRequest.id == requestId;
                if (cancelled) cancelWebImportLocked();
            }
            call.resolve(new JSObject().put("cancelled", cancelled));
        } catch (IllegalArgumentException e) {
            call.reject(e.getMessage());
        }
    }

    @PluginMethod
    public void exportTransactions(PluginCall call) {
        try {
            long ledgerId = id(call, "ledgerId");
            pickDocument(call, createDocument("text/csv", "TennisLedger-" + ledgerId + "-" + date() + ".csv"),
                "transactionsDestination");
        } catch (IllegalArgumentException e) {
            call.reject(e.getMessage());
        }
    }

    @ActivityCallback
    private void backupDestination(PluginCall call, ActivityResult result) {
        Uri uri = selectedDocument(call, result);
        if (uri == null) return;
        run(call, () -> {
            byte[] snapshot = store.snapshot().toString().getBytes(StandardCharsets.UTF_8);
            if (snapshot.length > LedgerBackup.MAX_BYTES) throw LedgerStore.invalid("备份文件不能超过 64 MB。");
            try (OutputStream out = output(uri)) {
                out.write(snapshot);
            }
            return new JSObject().put("cancelled", false);
        });
    }

    @ActivityCallback
    private void backupSource(PluginCall call, ActivityResult result) {
        Uri uri = selectedDocument(call, result);
        if (uri == null) return;
        run(call, () -> {
            JSONObject backup;
            try {
                InputStream in = getContext().getContentResolver().openInputStream(uri);
                if (in == null) throw new IOException();
                backup = LedgerBackup.read(in);
            } catch (IOException | JSONException | NumberFormatException e) {
                throw LedgerStore.invalid("无法读取备份。请选择有效的 UTF-8 JSON 备份文件。");
            }
            try {
                return importResult(store.restore(backup)).put("cancelled", false);
            } catch (JSONException | SQLiteConstraintException e) {
                throw LedgerStore.invalid("备份数据缺失、重复或不一致，当前账本未改变。");
            }
        });
    }

    private static JSObject importResult(JSONObject counts) throws JSONException {
        return new JSObject()
            .put("ledgers", counts.getInt("ledgers"))
            .put("activeLedgers", counts.getInt("activeLedgers"))
            .put("deletedLedgers", counts.getInt("deletedLedgers"))
            .put("members", counts.getInt("members"))
            .put("transactions", counts.getInt("transactions"));
    }

    @ActivityCallback
    private void transactionsDestination(PluginCall call, ActivityResult result) {
        Uri uri = selectedDocument(call, result);
        if (uri == null) return;
        run(call, () -> {
            long ledgerId = id(call, "ledgerId");
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(output(uri), StandardCharsets.UTF_8))) {
                store.writeTransactionsCsv(ledgerId, writer);
            }
            return new JSObject().put("cancelled", false);
        });
    }

    private void pickDocument(PluginCall call, Intent intent, String callback) {
        getActivity().runOnUiThread(() -> {
            if (pickerOpen) {
                call.reject("已有一个文件选择窗口。");
                return;
            }

            pickerOpen = true;
            try {
                startActivityForResult(call, intent, callback);
            } catch (ActivityNotFoundException | SecurityException e) {
                pickerOpen = false;
                call.reject("无法打开系统文件选择器。");
            }
        });
    }

    private Uri selectedDocument(PluginCall call, ActivityResult result) {
        pickerOpen = false;
        if (call == null) return null;
        if (result.getResultCode() != Activity.RESULT_OK) {
            call.resolve(new JSObject().put("cancelled", true));
            return null;
        }

        Intent data = result.getData();
        Uri uri = data == null ? null : data.getData();
        if (uri == null) call.reject("系统未返回文件。");
        return uri;
    }

    private static Intent createDocument(String mimeType, String fileName) {
        return new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeType)
            .putExtra(Intent.EXTRA_TITLE, fileName);
    }

    private OutputStream output(Uri uri) throws IOException {
        OutputStream out = getContext().getContentResolver().openOutputStream(uri, "wt");
        if (out == null) throw new IOException();
        return out;
    }

    private static String date() {
        return LedgerStore.now().substring(0, 10);
    }

    private static String text(PluginCall call, String key) {
        Object value = call.getData().opt(key);
        if (!(value instanceof String)) throw LedgerStore.invalid("文本参数缺失或格式错误。");
        return (String) value;
    }

    private static long id(PluginCall call, String key) {
        return integer(call, key, 1, LedgerStore.MAX_ID);
    }

    private static long integer(PluginCall call, String key, long minimum, long maximum) {
        return LedgerBackup.integer(call.getData().opt(key), minimum, maximum, false);
    }

    @FunctionalInterface
    private interface Work {
        JSObject run() throws IOException, JSONException;
    }

    private void run(PluginCall call, Work work) {
        worker.execute(() -> {
            try {
                call.resolve(work.run());
            } catch (IllegalArgumentException e) {
                call.reject(e.getMessage());
            } catch (IOException | SecurityException e) {
                call.reject("无法读写所选文件。");
            } catch (RuntimeException | JSONException e) {
                Log.e(TAG, "Ledger operation failed", e);
                call.reject("本地账本操作失败，请重试。");
            }
        });
    }
}
