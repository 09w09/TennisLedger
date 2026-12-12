package com.tennisledger.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.database.sqlite.SQLiteConstraintException;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class LedgerStoreTest {
    private Context context;
    private String databaseName;
    private LedgerStore store;

    @Before
    public void openDatabase() {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        databaseName = "ledger-test-" + UUID.randomUUID() + ".db";
        store = new LedgerStore(context, databaseName);
    }

    @After
    public void closeDatabase() {
        store.close();
        context.deleteDatabase(databaseName);
    }

    @Test
    public void initialBalanceAndAdjustmentRollBackWhenHistoryInsertFails() throws Exception {
        long ledgerId = ledger("场地费");
        store.getWritableDatabase().execSQL(
            "CREATE TRIGGER fail_history BEFORE INSERT ON transactions BEGIN SELECT RAISE(ABORT,'forced failure'); END");
        assertThrows(SQLiteConstraintException.class, () -> store.addMember(ledgerId, "甲", 100));
        assertEquals(0, store.listMembers(ledgerId).length());
        assertEquals(0, store.listTransactions(ledgerId, null, 100).length());

        store.getWritableDatabase().execSQL("DROP TRIGGER fail_history");
        long memberId = store.addMember(ledgerId, "甲", 100);
        store.getWritableDatabase().execSQL(
            "CREATE TRIGGER fail_history BEFORE INSERT ON transactions BEGIN SELECT RAISE(ABORT,'forced failure'); END");
        assertThrows(SQLiteConstraintException.class, () -> store.adjustBalance(ledgerId, memberId, 11, null));
        assertEquals(100, balance(ledgerId));
        assertEquals(1, store.listTransactions(ledgerId, null, 100).length());
        assertThrows(IllegalArgumentException.class, () -> store.adjustBalance(ledgerId, memberId, -101, null));
        assertEquals(100, balance(ledgerId));
    }

    @Test
    public void concurrentAdjustmentsFormAChainAndPaginateWithoutDuplicates() throws Exception {
        long ledgerId = ledger("月度账本");
        long memberId = store.addMember(ledgerId, "甲", 0);
        ExecutorService threads = Executors.newFixedThreadPool(4);
        try {
            List<Future<Long>> writes = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                writes.add(threads.submit(() -> store.adjustBalance(ledgerId, memberId, 1, null)));
            }
            for (Future<Long> write : writes) write.get();
        } finally {
            threads.shutdownNow();
        }
        assertEquals(20, balance(ledgerId));

        Long beforeId = null;
        int expectedAfter = 20;
        while (expectedAfter >= 0) {
            JSONArray page = store.listTransactions(ledgerId, beforeId, 7);
            for (int i = 0; i < page.length(); i++) {
                JSONObject row = page.getJSONObject(i);
                beforeId = row.getLong("id");
                assertEquals(expectedAfter, row.getLong("balance_after_cents"));
                assertEquals(Math.max(0, expectedAfter - 1), row.getLong("balance_before_cents"));
                expectedAfter--;
            }
            assertTrue(page.length() > 0);
        }
        assertEquals(0, store.listTransactions(ledgerId, beforeId, 7).length());
    }

    @Test
    public void backupRoundTripPreservesDeletedDataAndRejectsInconsistentRestore() throws Exception {
        long activeId = ledger("费用");
        long activeMember = store.addMember(activeId, "甲", 100);
        store.adjustBalance(activeId, activeMember, 11, "=1+1");
        long removedMember = store.addMember(activeId, "乙", 99);
        store.deleteMember(activeId, removedMember, "乙");
        long deletedId = ledger("旧账本");
        store.deleteLedger(deletedId, "旧账本");

        StringWriter output = new StringWriter();
        store.writeTransactionsCsv(activeId, output);
        assertTrue(output.toString().startsWith("\ufeff时间,用户"));
        assertTrue(output.toString().contains("0.11,1.00,1.11,\"'=1+1\""));

        JSONObject snapshot = store.snapshot();
        JSONObject imported = readBackup(snapshot.toString());
        ledger("会被覆盖");
        store.restore(imported);
        assertEquals(1, store.listLedgers().length());
        assertEquals(111, balance(activeId));
        JSONArray transactions = store.listTransactions(activeId, null, 100);
        assertTrue(transactions.getJSONObject(0).isNull("member_id"));
        assertEquals(snapshot.getJSONArray("transactions").toString(), store.snapshot().getJSONArray("transactions").toString());
        assertEquals(snapshot.getJSONArray("ledgers").toString(), store.snapshot().getJSONArray("ledgers").toString());

        JSONObject invalid = readBackup(snapshot.toString());
        invalid.getJSONArray("members").getJSONObject(0).put("balance_cents", 999);
        assertThrows(IllegalArgumentException.class, () -> store.restore(invalid));
        assertEquals(111, balance(activeId));
        assertEquals(3, store.listTransactions(activeId, null, 100).length());

        invalid.getJSONArray("transactions").getJSONObject(0).put("ledger_id", deletedId);
        assertThrows(SQLiteConstraintException.class, () -> store.restore(invalid));
        assertEquals(1, store.listLedgers().length());
        assertEquals(111, balance(activeId));
    }

    @Test
    public void legacyBackupConvertsDecimalTextExactly() throws Exception {
        JSONObject backup = readBackup("""
            {"format":"tennisledger-supabase","version":1,
              "ledgers":[{"id":"1","name":"账本","created_at":"2026-08-12T10:00:00.123456+08:00","deleted_at":null}],
              "members":[{"id":"2","ledger_id":"1","name":"甲","balance":"999999999999.99",
                          "created_at":"2026-08-12T10:00:00.123456+08:00"}],
              "transactions":[{"id":"3","ledger_id":"1","member_id":"2","member_name":"甲",
                               "amount":"999999999999.99","balance_before":"0","balance_after":"999999999999.99",
                               "note":null,"created_at":"2026-08-12T10:00:00.123456+08:00"}]}
            """);
        store.restore(backup);
        assertEquals(LedgerStore.MAX_CENTS, balance(1));
        assertEquals("2026-08-12T02:00:00.123456000Z", store.listLedgers().getJSONObject(0).getString("created_at"));
        JSONObject tx = store.listTransactions(1, null, 10).getJSONObject(0);
        assertEquals(LedgerStore.MAX_CENTS, tx.getLong("amount_cents"));
        assertTrue(tx.isNull("note"));

        backup.getJSONArray("members").getJSONObject(0).put("balance", "1E+200000000");
        assertThrows(IllegalArgumentException.class, () -> store.restore(backup));
        backup.getJSONArray("members").getJSONObject(0).put("balance", "0.001");
        assertThrows(IllegalArgumentException.class, () -> store.restore(backup));
        assertEquals(LedgerStore.MAX_CENTS, balance(1));
    }

    private long ledger(String name) throws Exception {
        return store.createLedger(name).getLong("id");
    }

    private long balance(long ledgerId) throws Exception {
        return store.listMembers(ledgerId).getJSONObject(0).getLong("balance_cents");
    }

    private static JSONObject readBackup(String backup) throws Exception {
        return LedgerBackup.read(new ByteArrayInputStream(backup.getBytes(StandardCharsets.UTF_8)));
    }
}
