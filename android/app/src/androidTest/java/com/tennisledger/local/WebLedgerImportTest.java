package com.tennisledger.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class WebLedgerImportTest {
    private static final String USER_ID = "12345678-1234-1234-1234-123456789abc";
    private static final String LOGIN = "/auth/v1/token?grant_type=password";
    private static final String LOGOUT = "/auth/v1/logout?scope=local";
    private static final String ADMIN = "/rest/v1/admins?select=user_id&user_id=eq." + USER_ID;
    private static final String TOKEN = "only.this.session";

    @Test
    public void signInReadsAllPagesAndAppendsExactCents() throws Exception {
        Source source = new Source();
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String databaseName = "ledger-web-test-" + UUID.randomUUID() + ".db";
        try (LedgerStore store = new LedgerStore(context, databaseName)) {
            long localId = store.createLedger("本机账本").getLong("id");
            long overlappingId = store.createLedger("本机训练").getLong("id");
            store.addMember(localId, "本机用户", 135);
            JSONObject snapshot = download(source);
            assertEquals("本机账本", store.listLedgers().getJSONObject(0).getString("name"));
            assertEquals(2, snapshot.getJSONArray("ledgers").length());
            assertEquals(1, snapshot.getJSONArray("members").length());
            assertEquals(2, snapshot.getJSONArray("transactions").length());
            assertEquals(2, source.adminChecks);
            assertEquals(2, source.ledgerPasses);
            assertEquals(LOGOUT, source.requests.get(source.requests.size() - 1));

            JSONObject preview = LedgerStore.importCounts(snapshot);
            JSONObject restored = store.restore(snapshot);
            assertEquals(2, preview.getInt("ledgers"));
            assertEquals(1, preview.getInt("activeLedgers"));
            assertEquals(1, preview.getInt("deletedLedgers"));
            assertEquals(preview.toString(), restored.toString());
            JSONArray ledgers = store.listLedgers();
            assertEquals(3, ledgers.length());
            long importedId = 0;
            for (int i = 0; i < ledgers.length(); i++) {
                JSONObject row = ledgers.getJSONObject(i);
                if (row.getString("name").equals("网页版")) importedId = row.getLong("id");
            }
            assertTrue(importedId > overlappingId);
            assertEquals(135, store.listMembers(localId).getJSONObject(0).getLong("balance_cents"));
            assertEquals(1, store.listTransactions(localId, null, 10).length());
            assertEquals(LedgerStore.MAX_CENTS, store.listMembers(importedId).getJSONObject(0).getLong("balance_cents"));
            assertEquals(2, store.listTransactions(importedId, null, 10).length());
        } finally {
            context.deleteDatabase(databaseName);
        }
    }

    @Test
    public void downloadedArchiveNameConflictAfterPreviewRejectsTheEntireImport() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String databaseName = "ledger-web-test-" + UUID.randomUUID() + ".db";
        try (LedgerStore store = new LedgerStore(context, databaseName)) {
            JSONObject downloaded = download(new Source());
            store.assertImportNamesAvailable(downloaded);

            long localId = store.createLedger("历史账本").getLong("id");
            store.addMember(localId, "本机用户", 135);
            JSONObject before = store.snapshot();

            IllegalArgumentException previewConflict = assertThrows(IllegalArgumentException.class,
                () -> store.assertImportNamesAvailable(downloaded));
            IllegalArgumentException conflict = assertThrows(IllegalArgumentException.class, () -> store.restore(downloaded));

            assertTrue(previewConflict.getMessage().contains("历史账本"));
            assertTrue(conflict.getMessage().contains("历史账本"));
            JSONObject after = store.snapshot();
            for (String table : new String[]{"ledgers", "members", "transactions"}) {
                assertEquals(before.getJSONArray(table).toString(), after.getJSONArray(table).toString());
            }
        } finally {
            context.deleteDatabase(databaseName);
        }
    }

    @Test
    public void changedSourceIsReadAgainBeforeProvidingAStableSnapshot() throws Exception {
        Source source = new Source();
        source.ledgerNames = List.of("导入中修改前", "导入中修改后", "稳定账本", "稳定账本");
        JSONObject snapshot = download(source);
        assertEquals(4, source.ledgerPasses);
        assertEquals("稳定账本", snapshot.getJSONArray("ledgers").getJSONObject(0).getString("name"));
    }

    @Test
    public void continuouslyChangingSourceDoesNotProduceAnImportPreview() {
        Source source = new Source();
        source.ledgerNames = List.of("甲", "乙", "丙", "丁");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> download(source));
        assertTrue(error.getMessage().contains("正在变化"));
        assertEquals(4, source.ledgerPasses);
        assertEquals(LOGOUT, source.requests.get(source.requests.size() - 1));
    }

    @Test
    public void invalidPasswordAndNonAdminDoNotStartDataReads() {
        Source source = new Source();
        source.loginStatus = 400;
        IllegalArgumentException invalidCredentials = assertThrows(IllegalArgumentException.class,
            () -> download(source));
        assertTrue(invalidCredentials.getMessage().contains("登录失败"));
        assertEquals(List.of(LOGIN), source.requests);

        Source nonAdmin = new Source();
        nonAdmin.admin = false;
        IllegalArgumentException noAccess = assertThrows(IllegalArgumentException.class,
            () -> download(nonAdmin));
        assertTrue(noAccess.getMessage().contains("管理员权限"));
        assertEquals(List.of(LOGIN, ADMIN, LOGOUT), nonAdmin.requests);
    }

    @Test
    public void interruptionOrEmptySourceCannotCreateAnImportPreview() {
        Source interrupted = new Source();
        interrupted.failTransactions = true;
        IllegalArgumentException networkError = assertThrows(IllegalArgumentException.class,
            () -> download(interrupted));
        assertTrue(networkError.getMessage().contains("检查网络"));
        assertEquals(LOGOUT, interrupted.requests.get(interrupted.requests.size() - 1));

        Source empty = new Source();
        empty.empty = true;
        IllegalArgumentException emptyError = assertThrows(IllegalArgumentException.class,
            () -> download(empty));
        assertTrue(emptyError.getMessage().contains("没有可导入"));
    }

    @Test
    public void cancelledPageCannotProducePreviewAndClosesItsLoginSession() throws Exception {
        Source source = new Source();
        WebLedgerImport.Cancellation cancellation = new WebLedgerImport.Cancellation();
        WebLedgerImport importer = new WebLedgerImport((method, path, token, body, signal) -> {
            WebLedgerImport.Response response = source.request(method, path, token, body, signal);
            if (path.startsWith("/rest/v1/members?")) cancellation.cancel(Runnable::run);
            return response;
        });
        assertThrows(CancellationException.class,
            () -> importer.download("fixture@example.com", "fixture password", cancellation));
        assertEquals(1, source.adminChecks);
        assertTrue(source.requests.stream().noneMatch(path -> path.startsWith("/rest/v1/transactions?")));
        assertEquals(LOGOUT, source.requests.get(source.requests.size() - 1));

        // The discarded request cannot affect a subsequent read.
        assertEquals(2, download(new Source()).getJSONArray("ledgers").length());
    }

    @Test
    public void cancellingSchedulesOneDisconnectAndPreventsAttachingAfterward() throws Exception {
        WebLedgerImport.Cancellation cancellation = new WebLedgerImport.Cancellation();
        ArrayDeque<Runnable> cleanup = new ArrayDeque<>();
        TestConnection active = new TestConnection();
        cancellation.attach(active);
        cancellation.cancel(cleanup::add);
        assertThrows(CancellationException.class, cancellation::check);
        cancellation.disconnect(active);
        assertEquals(0, active.disconnects);
        cleanup.remove().run();
        assertEquals(1, active.disconnects);

        TestConnection late = new TestConnection();
        assertThrows(CancellationException.class, () -> cancellation.attach(late));
        cancellation.disconnect(late);
        assertEquals(1, late.disconnects);
        assertTrue(cleanup.isEmpty());
    }

    private static JSONObject download(Source source) {
        return new WebLedgerImport(source).download(
            "fixture@example.com", "fixture password", new WebLedgerImport.Cancellation());
    }

    private static final class TestConnection extends HttpsURLConnection {
        int disconnects;

        TestConnection() throws IOException {
            super(new URL("https://example.invalid/"));
        }

        @Override public void disconnect() { disconnects++; }
        @Override public void connect() { throw new AssertionError("Cannot connect in this test"); }
        @Override public boolean usingProxy() { return false; }
        @Override public String getCipherSuite() { return null; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
    }

    private static final class Source implements WebLedgerImport.Transport {
        final List<String> requests = new ArrayList<>();
        List<String> ledgerNames = List.of("网页版", "网页版");
        int ledgerPasses;
        int adminChecks;
        int loginStatus = 200;
        boolean admin = true;
        boolean failTransactions;
        boolean empty;

        @Override
        public WebLedgerImport.Response request(String method, String path, String token, JSONObject body,
            WebLedgerImport.Cancellation cancellation) throws IOException {
            requests.add(path);
            if (path.equals(LOGIN)) {
                assertEquals("POST", method);
                assertNull(token);
                assertEquals("fixture@example.com", body.optString("email"));
                assertEquals("fixture password", body.optString("password"));
                return response(loginStatus, """
                    {"user":{"id":"%s"},"access_token":"%s","refresh_token":"discarded"}
                    """.formatted(USER_ID, TOKEN));
            }

            assertEquals(TOKEN, token);
            assertNull(body);
            if (path.equals(LOGOUT)) {
                assertEquals("POST", method);
                return response(204, "");
            }

            assertEquals("GET", method);
            if (path.equals(ADMIN)) {
                adminChecks++;
                return response(200, admin ? "[{\"user_id\":\"" + USER_ID + "\"}]" : "[]");
            }

            Uri uri = Uri.parse(path);
            assertEquals("id.asc", uri.getQueryParameter("order"));
            assertEquals("250", uri.getQueryParameter("limit"));
            assertTrue(uri.getQueryParameter("select").startsWith("id::text,"));
            if (empty) return response(200, "[]");
            String after = uri.getQueryParameter("id");
            return switch (uri.getPath()) {
                case "/rest/v1/ledgers" -> response(200, ledgerPage(after));
                case "/rest/v1/members" -> response(200, after == null ? """
                    [{"id":"3","ledger_id":"2","name":"甲","balance":"999999999999.99",
                      "created_at":"2026-01-02T00:00:00Z"}]
                    """ : "[]");
                case "/rest/v1/transactions" -> {
                    if (failTransactions) throw new IOException("injected transport failure");
                    yield response(200, transactionsPage(after));
                }
                default -> throw new AssertionError("Unexpected request path " + uri.getPath());
            };
        }

        private String ledgerPage(String after) {
            if (after == null) {
                return """
                    [{"id":"2","name":"%s","created_at":"2026-01-01T00:00:00Z","deleted_at":null}]
                    """.formatted(ledgerNames.get(ledgerPasses++));
            }
            if (after.equals("gt.2")) {
                return """
                    [{"id":"10","name":"历史账本","created_at":"2026-01-01T00:00:00Z","deleted_at":"2026-01-02T00:00:00Z"}]
                    """;
            }
            assertEquals("gt.10", after);
            return "[]";
        }

        private static String transactionsPage(String after) {
            if (after == null) {
                return """
                    [{"id":"4","ledger_id":"2","member_id":"3","member_name":"甲",
                      "amount":"999999999999.98","balance_before":"0.00","balance_after":"999999999999.98",
                      "note":null,"created_at":"2026-01-02T00:00:00Z"}]
                    """;
            }
            if (after.equals("gt.4")) {
                return """
                    [{"id":"5","ledger_id":"2","member_id":"3","member_name":"甲",
                      "amount":"0.01","balance_before":"999999999999.98","balance_after":"999999999999.99",
                      "note":"补一分","created_at":"2026-01-02T00:00:01Z"}]
                    """;
            }
            assertEquals("gt.5", after);
            return "[]";
        }
    }

    private static WebLedgerImport.Response response(int status, String json) {
        return new WebLedgerImport.Response(status, json.getBytes(StandardCharsets.UTF_8));
    }
}
