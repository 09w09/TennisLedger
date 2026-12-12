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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
    public void signInReadsAllPagesAndCanRestoreExactCentsWithoutChangingLocalPreview() throws Exception {
        Source source = new Source();
        WebLedgerImport importer = new WebLedgerImport(source);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String databaseName = "ledger-web-test-" + UUID.randomUUID() + ".db";
        try (LedgerStore store = new LedgerStore(context, databaseName)) {
            store.createLedger("本机账本");
            JSONObject snapshot = importer.download("fixture@example.com", "fixture password");
            assertEquals("本机账本", store.listLedgers().getJSONObject(0).getString("name"));
            assertEquals(2, snapshot.getJSONArray("ledgers").length());
            assertEquals(1, snapshot.getJSONArray("members").length());
            assertEquals(2, snapshot.getJSONArray("transactions").length());
            assertEquals(2, source.adminChecks);
            assertEquals(2, source.ledgerPasses);
            assertEquals(LOGOUT, source.requests.get(source.requests.size() - 1));

            store.restore(snapshot);
            assertEquals(1, store.listLedgers().length());
            assertEquals("网页版", store.listLedgers().getJSONObject(0).getString("name"));
            long cents = store.listMembers(2).getJSONObject(0).getLong("balance_cents");
            assertEquals(LedgerStore.MAX_CENTS, cents);
            assertEquals(2, store.listTransactions(2, null, 10).length());
        } finally {
            context.deleteDatabase(databaseName);
        }
    }

    @Test
    public void changedSourceIsReadAgainBeforeProvidingAStableSnapshot() throws Exception {
        Source source = new Source();
        source.ledgerNames = List.of("导入中修改前", "导入中修改后", "稳定账本", "稳定账本");
        JSONObject snapshot = new WebLedgerImport(source).download("fixture@example.com", "fixture password");
        assertEquals(4, source.ledgerPasses);
        assertEquals("稳定账本", snapshot.getJSONArray("ledgers").getJSONObject(0).getString("name"));
    }

    @Test
    public void continuouslyChangingSourceDoesNotProduceAnImportPreview() {
        Source source = new Source();
        source.ledgerNames = List.of("甲", "乙", "丙", "丁");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> new WebLedgerImport(source).download("fixture@example.com", "fixture password"));
        assertTrue(error.getMessage().contains("正在变化"));
        assertEquals(4, source.ledgerPasses);
        assertEquals(LOGOUT, source.requests.get(source.requests.size() - 1));
    }

    @Test
    public void invalidPasswordAndNonAdminDoNotStartDataReads() {
        Source source = new Source();
        source.loginStatus = 400;
        IllegalArgumentException invalidCredentials = assertThrows(IllegalArgumentException.class,
            () -> new WebLedgerImport(source).download("fixture@example.com", "fixture password"));
        assertTrue(invalidCredentials.getMessage().contains("登录失败"));
        assertEquals(List.of(LOGIN), source.requests);

        Source nonAdmin = new Source();
        nonAdmin.admin = false;
        IllegalArgumentException noAccess = assertThrows(IllegalArgumentException.class,
            () -> new WebLedgerImport(nonAdmin).download("fixture@example.com", "fixture password"));
        assertTrue(noAccess.getMessage().contains("管理员权限"));
        assertEquals(List.of(LOGIN, ADMIN, LOGOUT), nonAdmin.requests);
    }

    @Test
    public void interruptionOrEmptySourceCannotCreateAnImportPreview() {
        Source interrupted = new Source();
        interrupted.failTransactions = true;
        IllegalArgumentException networkError = assertThrows(IllegalArgumentException.class,
            () -> new WebLedgerImport(interrupted).download("fixture@example.com", "fixture password"));
        assertTrue(networkError.getMessage().contains("检查网络"));
        assertEquals(LOGOUT, interrupted.requests.get(interrupted.requests.size() - 1));

        Source empty = new Source();
        empty.empty = true;
        IllegalArgumentException emptyError = assertThrows(IllegalArgumentException.class,
            () -> new WebLedgerImport(empty).download("fixture@example.com", "fixture password"));
        assertTrue(emptyError.getMessage().contains("没有可导入"));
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
        public WebLedgerImport.Response request(String method, String path, String token, JSONObject body)
            throws IOException {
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
