package com.tennisledger.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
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
    public void restoreAppendsWithNewIdsAndPreservesBothHistories() throws Exception {
        long localLedger = ledger("本机账本");
        long localMember = store.addMember(localLedger, "甲", 200);
        store.adjustBalance(localLedger, localMember, -50, "本机扣款");
        JSONObject before = store.snapshot();
        JSONObject backup = readBackup("""
            {"format":"tennisledger-local","version":1,
              "ledgers":[{"id":1,"name":"导入账本","created_at":"2026-08-12T10:00:00Z","deleted_at":null}],
              "members":[{"id":1,"ledger_id":1,"name":"乙","balance_cents":125,"created_at":"2026-08-12T10:00:00Z"}],
              "transactions":[
                {"id":2,"ledger_id":1,"member_id":1,"member_name":"乙","amount_cents":25,
                 "balance_before_cents":100,"balance_after_cents":125,"note":"导入充值","created_at":"2026-08-12T10:00:00Z"},
                {"id":1,"ledger_id":1,"member_id":1,"member_name":"乙","amount_cents":100,
                 "balance_before_cents":0,"balance_after_cents":100,"note":"导入初始余额","created_at":"2026-08-12T10:00:00Z"},
                {"id":3,"ledger_id":1,"member_id":null,"member_name":"已删除用户","amount_cents":50,
                 "balance_before_cents":0,"balance_after_cents":50,"note":"历史备注","created_at":"2026-08-12T10:00:00Z"}]}
            """);

        JSONObject counts = store.restore(backup);

        assertEquals(1, counts.getInt("ledgers"));
        JSONArray ledgers = store.listLedgers();
        assertEquals(2, ledgers.length());
        long importedLedger = ledgerRow(ledgers, "导入账本").getLong("id");
        assertTrue(importedLedger > localLedger);
        assertEquals(localLedger, ledgerRow(ledgers, "本机账本").getLong("id"));
        JSONObject importedMember = store.listMembers(importedLedger).getJSONObject(0);
        long importedMemberId = importedMember.getLong("id");
        assertTrue(importedMemberId > localMember);
        assertEquals(125, importedMember.getLong("balance_cents"));
        JSONArray history = store.listTransactions(importedLedger, null, 10);
        assertEquals(3, history.length());
        assertTrue(history.getJSONObject(0).isNull("member_id"));
        assertEquals("历史备注", history.getJSONObject(0).getString("note"));
        assertEquals(importedMemberId, history.getJSONObject(1).getLong("member_id"));
        assertEquals(125, history.getJSONObject(1).getLong("balance_after_cents"));
        assertEquals(importedMemberId, history.getJSONObject(2).getLong("member_id"));
        assertTrue(history.getJSONObject(2).getLong("id") > 2);

        JSONObject after = store.snapshot();
        for (String table : new String[]{"ledgers", "members", "transactions"}) {
            JSONArray original = before.getJSONArray(table);
            for (int i = 0; i < original.length(); i++) {
                assertEquals(original.getJSONObject(i).toString(), after.getJSONArray(table).getJSONObject(i).toString());
            }
        }
    }

    @Test
    public void restoreRejectsAnEntireBatchWhenAnActiveNameMatches() throws Exception {
        long localLedger = ledger("Court Fees");
        store.addMember(localLedger, "甲", 200);
        JSONObject before = store.snapshot();
        JSONObject backup = readBackup("""
            {"format":"tennisledger-local","version":1,
              "ledgers":[{"id":1,"name":"新账本","created_at":"2026-08-12T10:00:00Z","deleted_at":null},
                         {"id":2,"name":"  court FEES  ","created_at":"2026-08-12T10:00:00Z","deleted_at":null}],
              "members":[],"transactions":[]}
            """);

        IllegalArgumentException conflict = assertThrows(IllegalArgumentException.class, () -> store.restore(backup));
        assertTrue(conflict.getMessage().contains("court FEES"));

        assertSnapshotContents(before, store.snapshot());
        assertEquals(localLedger + 1, ledger("冲突后新建"));
    }

    @Test
    public void restoreRejectsANameUsedByAnArchivedLedger() throws Exception {
        long archivedLedger = ledger("Archived Court");
        store.addMember(archivedLedger, "甲", 200);
        store.deleteLedger(archivedLedger, "Archived Court");
        JSONObject before = store.snapshot();
        JSONObject backup = readBackup("""
            {"format":"tennisledger-local","version":1,
              "ledgers":[{"id":1,"name":"archived court","created_at":"2026-08-12T10:00:00Z","deleted_at":null}],
              "members":[],"transactions":[]}
            """);

        assertThrows(IllegalArgumentException.class, () -> store.restore(backup));

        assertSnapshotContents(before, store.snapshot());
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
        store.close();
        context.deleteDatabase(databaseName);
        store = new LedgerStore(context, databaseName);
        JSONObject counts = store.restore(imported);
        assertEquals(2, counts.getInt("ledgers"));
        assertEquals(1, counts.getInt("activeLedgers"));
        assertEquals(1, counts.getInt("deletedLedgers"));
        JSONArray active = store.listLedgers();
        assertEquals(1, active.length());
        long restoredActiveId = ledgerRow(active, "费用").getLong("id");
        assertEquals(111, balance(restoredActiveId));
        JSONArray transactions = store.listTransactions(restoredActiveId, null, 100);
        assertEquals(3, transactions.length());
        assertTrue(transactions.getJSONObject(0).isNull("member_id"));
        assertEquals("乙", transactions.getJSONObject(0).getString("member_name"));
        assertEquals("=1+1", transactions.getJSONObject(1).getString("note"));
        JSONObject restored = store.snapshot();
        JSONObject restoredArchive = ledgerRow(restored.getJSONArray("ledgers"), "旧账本");
        assertEquals(snapshot.getJSONArray("ledgers").getJSONObject(1).getString("deleted_at"),
            restoredArchive.getString("deleted_at"));

        JSONObject invalid = readBackup(snapshot.toString());
        invalid.getJSONArray("ledgers").getJSONObject(0).put("name", "无效账本");
        invalid.getJSONArray("ledgers").getJSONObject(1).put("name", "无效账本的归档");
        invalid.getJSONArray("members").getJSONObject(0).put("balance_cents", 999);
        assertThrows(IllegalArgumentException.class, () -> store.restore(invalid));
        assertSnapshotContents(restored, store.snapshot());

        invalid.getJSONArray("transactions").getJSONObject(0).put("ledger_id", deletedId);
        assertThrows(SQLiteConstraintException.class, () -> store.restore(invalid));
        assertSnapshotContents(restored, store.snapshot());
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
        JSONObject imported = ledgerRow(store.listLedgers(), "账本");
        long ledgerId = imported.getLong("id");
        assertEquals(LedgerStore.MAX_CENTS, balance(ledgerId));
        assertEquals("2026-08-12T02:00:00.123456000Z", imported.getString("created_at"));
        JSONObject tx = store.listTransactions(ledgerId, null, 10).getJSONObject(0);
        assertEquals(LedgerStore.MAX_CENTS, tx.getLong("amount_cents"));
        assertTrue(tx.isNull("note"));

        JSONObject before = store.snapshot();
        backup.getJSONArray("ledgers").getJSONObject(0).put("name", "金额无效的备份");
        backup.getJSONArray("members").getJSONObject(0).put("balance", "1E+200000000");
        assertThrows(IllegalArgumentException.class, () -> store.restore(backup));
        backup.getJSONArray("members").getJSONObject(0).put("balance", "0.001");
        assertThrows(IllegalArgumentException.class, () -> store.restore(backup));
        assertSnapshotContents(before, store.snapshot());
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
    public void versionOneUpgradeRecoversPoisonedSequences() throws Exception {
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
    public void restoreRemapsHighIdsAndCanAppendAnOrdinaryBackupAfterward() throws Exception {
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
        JSONArray ledgers = store.listLedgers();
        assertEquals(3, ledgers.length());
        long ordinaryId = ledgerRow(ledgers, "普通备份").getLong("id");
        assertTrue(ledger("从普通备份继续新建") > ordinaryId);
        long memberId = store.addMember(ordinaryId, "从普通备份继续记账", 100);
        assertEquals(105, store.adjustBalance(ordinaryId, memberId, 5, "普通备份记账"));
    }

    @Test
    public void failedRestoreRollsBackAppendedRowsAndTheirSequences() throws Exception {
        long ledgerId = ledger("原有账本");
        long memberId = store.addMember(ledgerId, "测试用户", 100);
        JSONObject before = store.snapshot();
        SQLiteDatabase db = store.getWritableDatabase();
        db.execSQL("""
            CREATE TRIGGER reject_imported_history BEFORE INSERT ON transactions
            WHEN NEW.note = '追加的备注'
            BEGIN SELECT RAISE(ABORT,'forced history failure'); END
            """);

        assertThrows(SQLiteConstraintException.class, () -> store.restore(highIdBackup()));
        assertSnapshotContents(before, store.snapshot());
        assertEquals(ledgerId + 1, ledger("故障后新建"));
        assertEquals(memberId + 1, store.addMember(ledgerId, "故障后新增用户", 100));
        assertEquals(105, store.adjustBalance(ledgerId, memberId, 5, "故障后记账"));
        assertEquals(3, store.listTransactions(ledgerId, null, 10).getJSONObject(0).getLong("id"));

        db.execSQL("DROP TRIGGER reject_imported_history");
        store.restore(highIdBackup());
        assertHighIdDataRecovered();
        assertEquals(105, store.listTransactions(ledgerId, null, 10).getJSONObject(0).getLong("balance_after_cents"));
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
        JSONObject archived = ledgerRow(ledgers, "归档账本");
        assertEquals(SAMPLE_TIME, archived.getString("deleted_at"));
        long archivedId = archived.getLong("id");
        long activeId = ledgerRow(store.listLedgers(), "活动账本").getLong("id");
        JSONObject member = store.listMembers(activeId).getJSONObject(0);
        assertEquals("多行\n名字", member.getString("name"));
        long memberId = member.getLong("id");
        assertEquals(115, member.getLong("balance_cents"));

        JSONArray transactions = new JSONArray();
        JSONArray allTransactions = snapshot.getJSONArray("transactions");
        for (int i = 0; i < allTransactions.length(); i++) {
            JSONObject tx = allTransactions.getJSONObject(i);
            long ledgerId = tx.getLong("ledger_id");
            if (ledgerId == activeId || ledgerId == archivedId) transactions.put(tx);
        }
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

    private static JSONObject ledgerRow(JSONArray ledgers, String name) throws Exception {
        for (int i = 0; i < ledgers.length(); i++) {
            JSONObject row = ledgers.getJSONObject(i);
            if (row.getString("name").equals(name)) return row;
        }
        throw new AssertionError("Missing ledger: " + name);
    }

    private long balance(long ledgerId) throws Exception {
        return store.listMembers(ledgerId).getJSONObject(0).getLong("balance_cents");
    }

    private static JSONObject readBackup(String backup) throws Exception {
        return LedgerBackup.read(new ByteArrayInputStream(backup.getBytes(StandardCharsets.UTF_8)));
    }
}
