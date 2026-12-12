package com.tennisledger.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
    private static final String SAMPLE_TIME = "2026-08-12T10:00:00.000000000Z";
    private static final long MAX_ID = LedgerStore.MAX_ID;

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
        JSONObject counts = store.restore(imported);
        assertEquals(2, counts.getInt("ledgers"));
        assertEquals(1, counts.getInt("activeLedgers"));
        assertEquals(1, counts.getInt("deletedLedgers"));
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

    @Test
    public void versionOneUpgradeKeepsNormalDataAndSequences() throws Exception {
        long ledgerId = ledger("普通账本");
        long memberId = store.addMember(ledgerId, "甲", 100);
        store.adjustBalance(ledgerId, memberId, 15, "余额变更");
        long removedId = store.addMember(ledgerId, "乙", 90);
        store.deleteMember(ledgerId, removedId, "乙");
        long archivedId = ledger("归档账本");
        store.deleteLedger(archivedId, "归档账本");
        JSONObject before = store.snapshot();

        reopenVersionOneDatabase();

        assertSnapshotContents(before, store.snapshot());
        assertEquals(archivedId + 1, ledger("新增账本"));
        assertEquals(removedId + 1, store.addMember(ledgerId, "丙", 0));
        assertEquals(3, store.listTransactions(ledgerId, 4L, 100).length());
        assertEquals(116, store.adjustBalance(ledgerId, memberId, 1, null));
    }

    @Test
    public void versionOneUpgradeRecoversPoisonedSequencesAfterOrdinaryBackupRestore() throws Exception {
        long ledgerId = ledger("普通账本");
        long memberId = store.addMember(ledgerId, "甲", 100);
        store.adjustBalance(ledgerId, memberId, 15, "余额变更");
        JSONObject before = store.snapshot();
        store.getWritableDatabase().execSQL("UPDATE sqlite_sequence SET seq = ?", new Object[]{MAX_ID});

        reopenVersionOneDatabase();

        assertSnapshotContents(before, store.snapshot());
        assertEquals(ledgerId + 1, ledger("新增账本"));
        assertEquals(memberId + 1, store.addMember(ledgerId, "乙", 99));
        assertEquals(120, store.adjustBalance(ledgerId, memberId, 5, "修复后记账"));
        assertEquals(4, store.listTransactions(ledgerId, null, 100).getJSONObject(0).getLong("id"));
    }

    @Test
    public void versionOneUpgradeCompactsHighExistingIdsWithForeignKeysAndOrphanHistory() throws Exception {
        SQLiteDatabase db = store.getWritableDatabase();
        db.execSQL("INSERT INTO ledgers (id,name,name_key,created_at,deleted_at) VALUES (42,'归档账本','归档账本',?,?)",
            new Object[]{SAMPLE_TIME, SAMPLE_TIME});
        db.execSQL("INSERT INTO ledgers (id,name,name_key,created_at) VALUES (?,'活动账本','活动账本',?)",
            new Object[]{MAX_ID, SAMPLE_TIME});
        db.execSQL("INSERT INTO members (id,ledger_id,name,balance_cents,created_at) VALUES (?,?,'多行' || char(10) || '名字',115,?)",
            new Object[]{MAX_ID - 1, MAX_ID, SAMPLE_TIME});
        db.execSQL("""
            INSERT INTO transactions
              (id,ledger_id,member_id,member_name,amount_cents,balance_before_cents,balance_after_cents,note,created_at)
            VALUES (41,?,?,'多行' || char(10) || '名字',100,0,100,'初始余额',?),
                   (75,42,null,'已删除用户',98,0,98,'保留的备注',?),
                   (?,?,?,'多行' || char(10) || '名字',15,100,115,'追加的备注',?)
            """, new Object[]{MAX_ID, MAX_ID - 1, SAMPLE_TIME, SAMPLE_TIME, MAX_ID, MAX_ID, MAX_ID - 1, SAMPLE_TIME});

        reopenVersionOneDatabase();

        assertHighIdDataRecovered();
    }

    @Test
    public void restoreCompactsHighIdsAndCanRestoreOrdinaryBackupAfterward() throws Exception {
        JSONObject counts = store.restore(highIdBackup());
        assertEquals(2, counts.getInt("ledgers"));
        assertEquals(1, counts.getInt("activeLedgers"));
        assertEquals(1, counts.getInt("deletedLedgers"));
        assertHighIdDataRecovered();

        counts = store.restore(readBackup("""
            {"format":"tennisledger-local","version":1,
              "ledgers":[{"id":40,"name":"普通备份","created_at":"2026-08-12T10:00:00Z","deleted_at":null}],
              "members":[],"transactions":[]}
            """));
        assertEquals(1, counts.getInt("activeLedgers"));
        assertEquals(0, counts.getInt("deletedLedgers"));
        assertEquals(41, ledger("从普通备份继续新建"));
        assertEquals(1, store.addMember(40, "从普通备份继续记账", 100));
        assertEquals(105, store.adjustBalance(40, 1, 5, "普通备份记账"));
    }

    @Test
    public void failedIdCompactionRollsBackReplaceAndItsSequences() throws Exception {
        long ledgerId = ledger("原有账本");
        long memberId = store.addMember(ledgerId, "测试用户", 100);
        JSONObject before = store.snapshot();
        SQLiteDatabase db = store.getWritableDatabase();
        db.execSQL("""
            CREATE TRIGGER reject_compacted_row BEFORE INSERT ON ledgers
            WHEN NEW.name = '活动账本' AND NEW.id < 1000
            BEGIN SELECT RAISE(ABORT,'forced compaction failure'); END
            """);

        assertThrows(SQLiteConstraintException.class, () -> store.restore(highIdBackup()));
        assertSnapshotContents(before, store.snapshot());
        assertEquals(ledgerId + 1, ledger("故障后新建"));
        assertEquals(memberId + 1, store.addMember(ledgerId, "故障后新增用户", 100));
        assertEquals(105, store.adjustBalance(ledgerId, memberId, 5, "故障后记账"));
        try (Cursor cursor = db.rawQuery("SELECT count(*) FROM sqlite_temp_master WHERE name LIKE 'repair_%'", null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals(0, cursor.getInt(0));
        }

        db.execSQL("DROP TRIGGER reject_compacted_row");
        store.restore(highIdBackup());
        assertHighIdDataRecovered();
    }

    private void reopenVersionOneDatabase() {
        store.getWritableDatabase().setVersion(1);
        store.close();
        store = new LedgerStore(context, databaseName);
        assertEquals(2, store.getWritableDatabase().getVersion());
    }

    private static void assertSnapshotContents(JSONObject before, JSONObject after) throws Exception {
        for (String table : new String[]{"ledgers", "members", "transactions"}) {
            assertEquals(before.getJSONArray(table).toString(), after.getJSONArray(table).toString());
        }
    }

    private void assertHighIdDataRecovered() throws Exception {
        JSONObject snapshot = store.snapshot();
        JSONArray ledgers = snapshot.getJSONArray("ledgers");
        assertEquals("归档账本", ledgers.getJSONObject(0).getString("name"));
        assertEquals(SAMPLE_TIME, ledgers.getJSONObject(0).getString("deleted_at"));
        long archivedId = ledgers.getJSONObject(0).getLong("id");
        long activeId = ledgers.getJSONObject(1).getLong("id");
        assertEquals("活动账本", store.listLedgers().getJSONObject(0).getString("name"));
        JSONObject member = store.listMembers(activeId).getJSONObject(0);
        assertEquals("多行\n名字", member.getString("name"));
        long memberId = member.getLong("id");
        assertEquals(115, member.getLong("balance_cents"));

        JSONArray transactions = snapshot.getJSONArray("transactions");
        assertEquals(3, transactions.length());
        assertEquals("初始余额", transactions.getJSONObject(0).getString("note"));
        assertEquals(memberId, transactions.getJSONObject(0).getLong("member_id"));
        assertEquals("保留的备注", transactions.getJSONObject(1).getString("note"));
        assertTrue(transactions.getJSONObject(1).isNull("member_id"));
        assertEquals(archivedId, transactions.getJSONObject(1).getLong("ledger_id"));
        assertEquals("追加的备注", transactions.getJSONObject(2).getString("note"));
        assertEquals(activeId, transactions.getJSONObject(2).getLong("ledger_id"));
        assertEquals(memberId, transactions.getJSONObject(2).getLong("member_id"));
        assertEquals(2, store.listTransactions(activeId, null, 100).length());

        assertTrue(ledger("继续新建账本") > activeId);
        assertTrue(store.addMember(activeId, "新增用户", 1) > memberId);
        assertEquals(120, store.adjustBalance(activeId, memberId, 5, "继续记账"));
        assertEquals(4, store.listTransactions(activeId, null, 100).length());
    }

    private static JSONObject highIdBackup() throws Exception {
        return readBackup(String.format(Locale.ROOT, """
            {"format":"tennisledger-local","version":1,
              "ledgers":[{"id":42,"name":"归档账本","created_at":"%1$s","deleted_at":"%1$s"},
                         {"id":%2$d,"name":"活动账本","created_at":"%1$s","deleted_at":null}],
              "members":[{"id":%3$d,"ledger_id":%2$d,"name":"多行\\n名字","balance_cents":115,"created_at":"%1$s"}],
              "transactions":[
                 {"id":41,"ledger_id":%2$d,"member_id":%3$d,"member_name":"多行\\n名字",
                  "amount_cents":100,"balance_before_cents":0,"balance_after_cents":100,"note":"初始余额","created_at":"%1$s"},
                 {"id":75,"ledger_id":42,"member_id":null,"member_name":"已删除用户",
                  "amount_cents":98,"balance_before_cents":0,"balance_after_cents":98,"note":"保留的备注","created_at":"%1$s"},
                 {"id":%2$d,"ledger_id":%2$d,"member_id":%3$d,"member_name":"多行\\n名字",
                  "amount_cents":15,"balance_before_cents":100,"balance_after_cents":115,"note":"追加的备注","created_at":"%1$s"}]}
            """, SAMPLE_TIME, MAX_ID, MAX_ID - 1));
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
