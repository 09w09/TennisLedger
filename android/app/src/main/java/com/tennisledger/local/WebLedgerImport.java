package com.tennisledger.local;

import android.net.Uri;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class WebLedgerImport {
    // This is the original web app's public client configuration. Auth and RLS control reads.
    private static final String SOURCE = "https://ekaomifzlplttwubmsbh.supabase.co";
    private static final String PUBLISHABLE_KEY = "sb_publishable_DOmNChiKpW2UPnPQPurhyQ_SYbYg6oD";
    private static final String SIGN_IN = "/auth/v1/token?grant_type=password";
    private static final String SIGN_OUT = "/auth/v1/logout?scope=local";
    private static final int PAGE_SIZE = 250;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final long MAX_IMPORT_DURATION_MS = 120_000;
    private static final Pattern UUID = Pattern.compile(
        "[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}"
    );

    private enum Table {
        LEDGERS("ledgers", "id::text,name,created_at,deleted_at"),
        MEMBERS("members", "id::text,ledger_id::text,name,balance::text,created_at"),
        TRANSACTIONS("transactions",
            "id::text,ledger_id::text,member_id::text,member_name,amount::text,"
                + "balance_before::text,balance_after::text,note,created_at");

        final String name;
        final String select;
        final String[] fields;

        Table(String name, String select) {
            this.name = name;
            this.select = select;
            fields = select.replace("::text", "").split(",");
        }
    }

    @FunctionalInterface
    interface Transport {
        Response request(String method, String path, String accessToken, JSONObject body,
            Cancellation cancellation) throws IOException;
    }

    static final class Cancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicReference<HttpsURLConnection> connection = new AtomicReference<>();

        void cancel(Executor executor) {
            cancelled.set(true);
            HttpsURLConnection attached = connection.getAndSet(null);
            if (attached != null) executor.execute(attached::disconnect);
        }

        void check() {
            if (cancelled.get()) throw new CancellationException();
        }

        void attach(HttpsURLConnection active) {
            connection.set(active);
            check();
        }

        void disconnect(HttpsURLConnection active) {
            if (connection.compareAndSet(active, null)) active.disconnect();
        }
    }

    record Response(int status, byte[] body) {
        String json() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private final Transport transport;

    WebLedgerImport() {
        this(WebLedgerImport::httpsRequest);
    }

    WebLedgerImport(Transport transport) {
        this.transport = transport;
    }

    JSONObject download(String email, String password, Cancellation cancellation) {
        cancellation.check();
        if (email.isEmpty() || email.length() > 320 || password.isEmpty() || password.length() > 1_024) {
            throw LedgerStore.invalid("请输入原网页版管理员邮箱和密码。");
        }

        String accessToken = null;
        long deadline = SystemClock.elapsedRealtime() + MAX_IMPORT_DURATION_MS;
        try {
            JSONObject credentials = new JSONObject().put("email", email).put("password", password);
            Response reply;
            try {
                reply = transport.request("POST", SIGN_IN, null, credentials, cancellation);
            } finally {
                credentials.remove("password");
            }
            if (reply.status() == 400 || reply.status() == 401 || reply.status() == 403 || reply.status() == 422) {
                throw LedgerStore.invalid("登录失败，请检查网页版管理员邮箱和密码。");
            }
            requireSuccess(reply);

            JSONObject authentication = new JSONObject(reply.json());
            String token = LedgerBackup.requiredText(authentication, "access_token");
            if (token.length() > 16_384 || !token.matches("[A-Za-z0-9._-]+")) {
                throw LedgerStore.invalid("网页版返回的登录结果无效。");
            }
            accessToken = token;
            String userId = LedgerBackup.requiredText(authentication.getJSONObject("user"), "id");
            if (!UUID.matcher(userId).matches()) throw LedgerStore.invalid("网页版返回的账号信息无效。");
            requireAdmin(accessToken, userId, cancellation);
            JSONObject snapshot = stableSnapshot(accessToken, deadline, cancellation);
            requireAdmin(accessToken, userId, cancellation);
            cancellation.check();
            if (snapshot.getJSONArray("ledgers").length() == 0) {
                throw LedgerStore.invalid("网页版没有可导入的账本。");
            }
            return snapshot;
        } catch (IOException | SecurityException e) {
            cancellation.check();
            throw LedgerStore.invalid("无法连接网页版，请检查网络后重试。");
        } catch (JSONException e) {
            cancellation.check();
            throw LedgerStore.invalid("网页版返回的数据格式无效。");
        } finally {
            if (accessToken != null) {
                try {
                    // A cancelled read still logs out any session it already obtained.
                    transport.request("POST", SIGN_OUT, accessToken, null, new Cancellation());
                } catch (IOException | SecurityException ignored) {
                    // The short-lived token is discarded even when the logout request cannot be sent.
                }
            }
        }
    }

    private void requireAdmin(String accessToken, String userId, Cancellation cancellation)
        throws IOException, JSONException {
        cancellation.check();
        String path = "/rest/v1/admins?select=user_id&user_id=eq." + userId;
        Response reply = transport.request("GET", path, accessToken, null, cancellation);
        cancellation.check();
        requireSuccess(reply);
        JSONArray admins = new JSONArray(reply.json());
        if (admins.length() != 1 || !userId.equalsIgnoreCase(admins.getJSONObject(0).getString("user_id"))) {
            throw LedgerStore.invalid("此账号没有网页版账本管理员权限。");
        }
    }

    private JSONObject stableSnapshot(String accessToken, long deadline, Cancellation cancellation)
        throws IOException, JSONException {
        // The web project exposes separate tables. Compare two complete ordered reads
        // to detect changes while paging, then retry once before asking the user to retry.
        for (int attempt = 0; attempt < 2; attempt++) {
            JSONObject snapshot = new JSONObject()
                .put("format", LedgerBackup.LEGACY_FORMAT)
                .put("version", LedgerBackup.VERSION);
            int bytesRemaining = LedgerBackup.MAX_BYTES;
            try {
                for (Table table : Table.values()) {
                    JSONArray rows = new JSONArray();
                    bytesRemaining = scanTable(accessToken, table, rows, false, bytesRemaining, deadline, cancellation);
                    snapshot.put(table.name, rows);
                }
                for (Table table : Table.values()) {
                    scanTable(accessToken, table, snapshot.getJSONArray(table.name), true, 0, deadline, cancellation);
                }
                return snapshot;
            } catch (SnapshotChanged ignored) {
                // The next attempt reads all three tables again.
            }
        }
        throw LedgerStore.invalid("网页版账目正在变化，请在停止记账后重新导入。");
    }

    private int scanTable(String accessToken, Table table, JSONArray rows, boolean verifying,
        int bytesRemaining, long deadline, Cancellation cancellation) throws IOException, JSONException, SnapshotChanged {
        long cursor = 0;
        int rowIndex = 0;
        while (true) {
            cancellation.check();
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw LedgerStore.invalid("读取网页版数据超时，请检查网络后重试。");
            }
            Uri.Builder query = new Uri.Builder()
                .encodedPath("/rest/v1/" + table.name)
                .appendQueryParameter("select", table.select)
                .appendQueryParameter("order", "id.asc")
                .appendQueryParameter("limit", String.valueOf(PAGE_SIZE));
            if (cursor > 0) query.appendQueryParameter("id", "gt." + cursor);
            Response reply = transport.request("GET", query.build().toString(), accessToken, null, cancellation);
            cancellation.check();
            requireSuccess(reply);
            JSONArray page = new JSONArray(reply.json());
            if (page.length() == 0) {
                if (verifying && rowIndex != rows.length()) throw new SnapshotChanged();
                return bytesRemaining;
            }
            if (page.length() > PAGE_SIZE) throw LedgerStore.invalid("网页版返回的分页数据无效。");
            if (!verifying) {
                bytesRemaining -= reply.body().length;
                if (bytesRemaining < 0) throw LedgerStore.invalid("网页版账本超过 64 MB，无法在应用内直接导入。");
            }
            for (int i = 0; i < page.length(); i++) {
                JSONObject row = page.getJSONObject(i);
                long id = LedgerBackup.id(row, "id", true);
                if (id <= cursor) throw LedgerStore.invalid("网页版返回的分页顺序无效。");
                cursor = id;
                if (verifying) {
                    if (rowIndex >= rows.length() || !sameRow(table, rows.getJSONObject(rowIndex), row)) {
                        throw new SnapshotChanged();
                    }
                } else {
                    for (String field : table.fields) row.get(field);
                    rows.put(row);
                }
                rowIndex++;
            }
        }
    }

    private static boolean sameRow(Table table, JSONObject expected, JSONObject actual)
        throws JSONException {
        for (String field : table.fields) {
            if (!expected.get(field).equals(actual.get(field))) return false;
        }
        return true;
    }

    private static void requireSuccess(Response reply) {
        if (reply.status() >= 200 && reply.status() < 300) return;
        if (reply.status() == 429) throw LedgerStore.invalid("网页版请求过于频繁，请稍后重试。");
        if (reply.status() == 401 || reply.status() == 403) {
            throw LedgerStore.invalid("网页版授权已失效或账号没有权限，请重新登录。");
        }
        throw LedgerStore.invalid("网页版服务未能完成请求，请稍后重试。");
    }

    private static Response httpsRequest(String method, String path, String accessToken, JSONObject body,
        Cancellation cancellation) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(SOURCE + path).openConnection();
        int timeout = path.equals(SIGN_OUT) ? 4_000 : 12_000;
        try {
            cancellation.attach(connection);
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestMethod(method);
            connection.setRequestProperty("apikey", PUBLISHABLE_KEY);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Cache-Control", "no-store");
            if (accessToken != null) connection.setRequestProperty("Authorization", "Bearer " + accessToken);
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(payload.length);
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                } finally {
                    Arrays.fill(payload, (byte) 0);
                }
            }
            cancellation.check();
            int status = connection.getResponseCode();
            return new Response(status, status >= 200 && status < 300 && !path.equals(SIGN_OUT)
                ? responseBytes(connection, cancellation) : new byte[0]);
        } finally {
            cancellation.disconnect(connection);
        }
    }

    private static byte[] responseBytes(HttpsURLConnection connection, Cancellation cancellation) throws IOException {
        try (InputStream input = connection.getInputStream();
            ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8_192];
            for (int count; (count = input.read(buffer)) != -1;) {
                cancellation.check();
                if (output.size() + count > MAX_RESPONSE_BYTES) {
                    throw LedgerStore.invalid("网页版返回的数据超过单次读取上限。");
                }
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static final class SnapshotChanged extends Exception {}
}
