package com.tennisledger.local;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class LedgerStore extends SQLiteOpenHelper {
    static final long MAX_CENTS = 99_999_999_999_999L;
    static final long MAX_ID = 9_007_199_254_740_991L;
    static final int MAX_PAGE_SIZE = 201;

    private static final int DATABASE_VERSION = 2;
    // Leave room for future writes when upgrading a database with retained source IDs.
    private static final long ID_COMPACTION_THRESHOLD = MAX_ID - 1_000_000;

    private static final String LEDGER_COLUMNS = "id,name,created_at,deleted_at";
    private static final String MEMBER_COLUMNS = "id,ledger_id,name,balance_cents,created_at";
    private static final String TRANSACTION_COLUMNS =
        "id,ledger_id,member_id,member_name,amount_cents,balance_before_cents,balance_after_cents,note,created_at";

    LedgerStore(Context context) {
        this(context, "tennis-ledger.db");
    }

    LedgerStore(Context context, String databaseName) {
        super(context, databaseName, null, DATABASE_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE ledgers ("
            + idColumn() + ", name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 60),"
            + " name_key TEXT NOT NULL, created_at TEXT NOT NULL, deleted_at TEXT)");
        db.execSQL("CREATE UNIQUE INDEX ledgers_active_name ON ledgers(name_key) WHERE deleted_at IS NULL");

        db.execSQL("CREATE TABLE members ("
            + idColumn() + ", ledger_id INTEGER NOT NULL REFERENCES ledgers(id),"
            + " name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 60),"
            + centsColumn("balance_cents", 0) + ", created_at TEXT NOT NULL,"
            + " UNIQUE(ledger_id,name), UNIQUE(id,ledger_id))");

        db.execSQL("CREATE TABLE transactions ("
            + idColumn() + ", ledger_id INTEGER NOT NULL REFERENCES ledgers(id), member_id INTEGER,"
            + " member_name TEXT NOT NULL CHECK (length(member_name) BETWEEN 1 AND 60),"
            + centsColumn("amount_cents", -MAX_CENTS) + ","
            + centsColumn("balance_before_cents", 0) + ","
            + centsColumn("balance_after_cents", 0) + ","
            + " note TEXT CHECK (length(note) <= 200), created_at TEXT NOT NULL,"
            + " CHECK (balance_after_cents = balance_before_cents + amount_cents),"
            + " FOREIGN KEY(member_id,ledger_id) REFERENCES members(id,ledger_id))");
        db.execSQL("CREATE INDEX transactions_ledger_page ON transactions(ledger_id,id DESC)");
        db.execSQL("CREATE INDEX transactions_member ON transactions(member_id)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion == 1 && newVersion == 2) {
            repairIdSpace(db);
            return;
        }
        throw new SQLiteException("不支持的账本数据库升级。");
    }

    JSONArray listLedgers() throws JSONException {
        try (Cursor cursor = getReadableDatabase().rawQuery(
            "SELECT " + LEDGER_COLUMNS + " FROM ledgers WHERE deleted_at IS NULL ORDER BY created_at,id", null
        )) {
            return collect(cursor);
        }
    }

    JSONArray listMembers(long ledgerId) throws JSONException {
        return inTransaction(db -> {
            requireLedger(db, ledgerId);
            try (Cursor cursor = db.rawQuery(
                "SELECT " + MEMBER_COLUMNS + " FROM members WHERE ledger_id = ?"
                    + " ORDER BY balance_cents DESC,created_at,id", args(ledgerId)
            )) {
                return collect(cursor);
            }
        });
    }

    JSONArray listTransactions(long ledgerId, Long beforeId, int limit) throws JSONException {
        return inTransaction(db -> {
            requireLedger(db, ledgerId);
            String before = beforeId == null ? "" : " AND id < ?";
            String[] selection = beforeId == null ? args(ledgerId, limit) : args(ledgerId, beforeId, limit);
            try (Cursor cursor = db.rawQuery(
                "SELECT " + TRANSACTION_COLUMNS + " FROM transactions WHERE ledger_id = ?" + before
                    + " ORDER BY id DESC LIMIT ?", selection
            )) {
                return collect(cursor);
            }
        });
    }

    JSONObject createLedger(String name) throws JSONException {
        String validName = validName(name, "账本名称");
        String now = now();
        return inTransaction(db -> {
            long id;
            try {
                id = db.insertOrThrow("ledgers", null, ledgerValues(validName, now));
            } catch (SQLiteConstraintException e) {
                throw invalid("已经存在同名账本。");
            }
            return requireLedger(db, id);
        });
    }

    JSONObject renameLedger(long ledgerId, String name) throws JSONException {
        String validName = validName(name, "账本名称");
        return inTransaction(db -> {
            JSONObject ledger = requireLedger(db, ledgerId);
            ContentValues values = new ContentValues();
            values.put("name", validName);
            values.put("name_key", ledgerNameKey(validName));
            try {
                db.update("ledgers", values, "id = ?", args(ledgerId));
            } catch (SQLiteConstraintException e) {
                throw invalid("已经存在同名账本。");
            }
            return ledger.put("name", validName);
        });
    }

    void deleteLedger(long ledgerId, String name) throws JSONException {
        inTransaction(db -> {
            JSONObject ledger = requireLedger(db, ledgerId);
            if (!ledger.getString("name").equals(name)) {
                throw invalid("请输入完整且完全一致的账本名称。");
            }
            ContentValues values = new ContentValues();
            values.put("deleted_at", now());
            db.update("ledgers", values, "id = ?", args(ledgerId));
            return null;
        });
    }

    long addMember(long ledgerId, String name, long initialCents) throws JSONException {
        String validName = validName(name, "用户姓名");
        if (initialCents < 0) throw invalid("初始余额不能小于 0。");
        if (initialCents > MAX_CENTS) throw invalid("初始余额超出可记账的金额范围。");
        String now = now();
        return inTransaction(db -> {
            requireLedger(db, ledgerId);
            long memberId;
            try {
                memberId = db.insertOrThrow("members", null, memberValues(ledgerId, validName, initialCents, now));
            } catch (SQLiteConstraintException e) {
                throw invalid("这个账本里已经存在同名用户。");
            }
            db.insertOrThrow("transactions", null,
                transactionValues(ledgerId, memberId, validName, initialCents, 0, initialCents, "初始余额", now));
            return memberId;
        });
    }

    long adjustBalance(long ledgerId, long memberId, long amountCents, String note) throws JSONException {
        if (amountCents == 0) throw invalid("金额必须大于 0。");
        if (amountCents < -MAX_CENTS || amountCents > MAX_CENTS) throw invalid("金额超出可记账的金额范围。");

        String trimmed = note == null ? "" : note.trim();
        String validNote = trimmed.isEmpty() ? null : checkedNote(trimmed);
        return inTransaction(db -> {
            requireLedger(db, ledgerId);
            JSONObject member = requireMember(db, ledgerId, memberId);
            long before = member.getLong("balance_cents");
            long after = before + amountCents;
            if (after < 0) throw invalid("余额不能小于 0，扣减金额不能超过当前余额。");
            if (after > MAX_CENTS) throw invalid("调整后余额超出可记账的金额范围。");

            ContentValues values = new ContentValues();
            values.put("balance_cents", after);
            db.update("members", values, "id = ?", args(memberId));
            db.insertOrThrow("transactions", null, transactionValues(ledgerId, memberId,
                member.getString("name"), amountCents, before, after, validNote, now()));
            return after;
        });
    }

    void deleteMember(long ledgerId, long memberId, String name) throws JSONException {
        inTransaction(db -> {
            requireLedger(db, ledgerId);
            JSONObject member = requireMember(db, ledgerId, memberId);
            if (!member.getString("name").equals(name)) throw invalid("请输入完整且完全一致的用户姓名。");
            ContentValues values = new ContentValues();
            values.putNull("member_id");
            db.update("transactions", values, "member_id = ?", args(memberId));
            db.delete("members", "id = ?", args(memberId));
            return null;
        });
    }

    JSONObject snapshot() throws JSONException {
        return inTransaction(db -> new JSONObject()
            .put("format", LedgerBackup.FORMAT)
            .put("version", LedgerBackup.VERSION)
            .put("exported_at", now())
            .put("ledgers", allRows(db, "ledgers", LEDGER_COLUMNS))
            .put("members", allRows(db, "members", MEMBER_COLUMNS))
            .put("transactions", allRows(db, "transactions", TRANSACTION_COLUMNS)));
    }

    JSONObject restore(JSONObject snapshot) throws JSONException {
        boolean legacy = LedgerBackup.isLegacy(snapshot);
        JSONArray ledgers = snapshot.getJSONArray("ledgers");
        JSONArray members = snapshot.getJSONArray("members");
        JSONArray transactions = snapshot.getJSONArray("transactions");
        return inTransaction(db -> {
            assertImportNamesAvailable(db, ledgers);
            Map<Long, Long> ledgerIds = appendLedgers(db, ledgers, legacy);
            Map<Long, Long> memberIds = appendMembers(db, members, legacy, ledgerIds);
            appendTransactions(db, transactions, legacy, ledgerIds, memberIds);
            if (!memberIds.isEmpty()) {
                // Generated IDs put the newly imported members after all existing members.
                checkImportedBalances(db, Collections.min(memberIds.values()));
            }
            return importCounts(snapshot);
        });
    }

    void assertImportNamesAvailable(JSONObject snapshot) throws JSONException {
        assertImportNamesAvailable(getReadableDatabase(), snapshot.getJSONArray("ledgers"));
    }

    static JSONObject importCounts(JSONObject snapshot) throws JSONException {
        JSONArray ledgers = snapshot.getJSONArray("ledgers");
        int deletedLedgers = 0;
        for (int i = 0; i < ledgers.length(); i++) {
            if (ledgers.getJSONObject(i).get("deleted_at") != JSONObject.NULL) deletedLedgers++;
        }
        return new JSONObject()
            .put("ledgers", ledgers.length())
            .put("activeLedgers", ledgers.length() - deletedLedgers)
            .put("deletedLedgers", deletedLedgers)
            .put("members", snapshot.getJSONArray("members").length())
            .put("transactions", snapshot.getJSONArray("transactions").length());
    }

    void writeTransactionsCsv(long ledgerId, Writer out) throws IOException, JSONException {
        SQLiteDatabase db = getReadableDatabase();
        db.beginTransaction();
        try {
            requireLedger(db, ledgerId);
            try (Cursor cursor = db.rawQuery(
                "SELECT created_at,member_name,amount_cents,balance_before_cents,balance_after_cents,note"
                    + " FROM transactions WHERE ledger_id = ? ORDER BY id DESC", args(ledgerId)
            )) {
                out.write("\ufeff时间,用户,变动金额（元）,变动前余额（元）,变动后余额（元）,备注\r\n");
                while (cursor.moveToNext()) {
                    writeCsvText(out, cursor.getString(0));
                    out.write(",");
                    writeCsvText(out, cursor.getString(1));
                    out.write(",");
                    out.write(decimalText(cursor.getLong(2)));
                    out.write(",");
                    out.write(decimalText(cursor.getLong(3)));
                    out.write(",");
                    out.write(decimalText(cursor.getLong(4)));
                    out.write(",");
                    writeCsvText(out, cursor.getString(5));
                    out.write("\r\n");
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static String idColumn() {
        return "id INTEGER PRIMARY KEY AUTOINCREMENT CHECK (id BETWEEN 1 AND " + MAX_ID + ")";
    }

    private static String centsColumn(String name, long minimum) {
        return " " + name + " INTEGER NOT NULL CHECK (typeof(" + name + ") = 'integer' AND "
            + name + " BETWEEN " + minimum + " AND " + MAX_CENTS + ")";
    }

    private static void deleteAllRows(SQLiteDatabase db) {
        db.delete("transactions", null, null);
        db.delete("members", null, null);
        db.delete("ledgers", null, null);
    }

    private static void repairIdSpace(SQLiteDatabase db) {
        boolean compactLedgers = hasHighIds(db, "ledgers");
        boolean compactMembers = hasHighIds(db, "members");
        boolean compactTransactions = hasHighIds(db, "transactions");
        if (compactLedgers || compactMembers || compactTransactions) {
            compactIds(db, compactLedgers, compactMembers, compactTransactions);
        }

        // Version 1 could retain a high-water mark even after restoring a lower-ID backup.
        for (String table : new String[]{"ledgers", "members", "transactions"}) {
            db.execSQL("UPDATE sqlite_sequence SET seq = (SELECT coalesce(max(id),0) FROM " + table + ")"
                + " WHERE name = ? AND seq >= ?", new Object[]{table, ID_COMPACTION_THRESHOLD});
        }
    }

    private static boolean hasHighIds(SQLiteDatabase db, String table) {
        try (Cursor cursor = db.rawQuery("SELECT id FROM " + table + " WHERE id >= ? LIMIT 1",
            args(ID_COMPACTION_THRESHOLD))) {
            return cursor.moveToFirst();
        }
    }

    private static void createIdMap(SQLiteDatabase db, String table, boolean compact) {
        String map = "repair_" + table + "_ids";
        db.execSQL("CREATE TEMP TABLE " + map + " (new_id INTEGER PRIMARY KEY,old_id INTEGER NOT NULL UNIQUE)");
        if (compact) {
            db.execSQL("INSERT INTO " + map + " (old_id) SELECT id FROM " + table + " ORDER BY id");
        } else {
            db.execSQL("INSERT INTO " + map + " (new_id,old_id) SELECT id,id FROM " + table);
        }
    }

    private static void compactIds(SQLiteDatabase db, boolean ledgers, boolean members, boolean transactions) {
        createIdMap(db, "ledgers", ledgers);
        createIdMap(db, "members", members);
        createIdMap(db, "transactions", transactions);
        db.execSQL("""
            CREATE TEMP TABLE repair_ledgers AS
            SELECT ids.new_id AS id,ledger.name,ledger.name_key,ledger.created_at,ledger.deleted_at
            FROM ledgers AS ledger JOIN repair_ledgers_ids AS ids ON ids.old_id = ledger.id
            """);
        db.execSQL("""
            CREATE TEMP TABLE repair_members AS
            SELECT ids.new_id AS id,ledgers.new_id AS ledger_id,member.name,member.balance_cents,member.created_at
            FROM members AS member
            JOIN repair_members_ids AS ids ON ids.old_id = member.id
            JOIN repair_ledgers_ids AS ledgers ON ledgers.old_id = member.ledger_id
            """);
        db.execSQL("""
            CREATE TEMP TABLE repair_transactions AS
            SELECT ids.new_id AS id,ledgers.new_id AS ledger_id,members.new_id AS member_id,
                   entry.member_name,entry.amount_cents,entry.balance_before_cents,
                   entry.balance_after_cents,entry.note,entry.created_at
            FROM transactions AS entry
            JOIN repair_transactions_ids AS ids ON ids.old_id = entry.id
            JOIN repair_ledgers_ids AS ledgers ON ledgers.old_id = entry.ledger_id
            LEFT JOIN repair_members_ids AS members ON members.old_id = entry.member_id
            """);

        deleteAllRows(db);
        copyCompactedRows(db, "ledgers", LEDGER_COLUMNS + ",name_key");
        copyCompactedRows(db, "members", MEMBER_COLUMNS);
        copyCompactedRows(db, "transactions", TRANSACTION_COLUMNS);
    }

    private static void copyCompactedRows(SQLiteDatabase db, String table, String columns) {
        String copy = "repair_" + table;
        db.execSQL("INSERT INTO " + table + " (" + columns + ") SELECT " + columns + " FROM " + copy);
        db.execSQL("DROP TABLE " + copy);
        db.execSQL("DROP TABLE " + copy + "_ids");
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(SQLiteDatabase db) throws JSONException;
    }

    private <T> T inTransaction(Work<T> work) throws JSONException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            T result = work.run(db);
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    private static JSONObject requireLedger(SQLiteDatabase db, long ledgerId) throws JSONException {
        try (Cursor cursor = db.rawQuery(
            "SELECT " + LEDGER_COLUMNS + " FROM ledgers WHERE id = ? AND deleted_at IS NULL", args(ledgerId)
        )) {
            if (!cursor.moveToFirst()) throw invalid("账本不存在或已经被删除。");
            return row(cursor);
        }
    }

    private static JSONObject requireMember(SQLiteDatabase db, long ledgerId, long memberId) throws JSONException {
        try (Cursor cursor = db.rawQuery(
            "SELECT " + MEMBER_COLUMNS + " FROM members WHERE ledger_id = ? AND id = ?", args(ledgerId, memberId)
        )) {
            if (!cursor.moveToFirst()) throw invalid("用户不存在或已经被删除。");
            return row(cursor);
        }
    }

    private static ContentValues ledgerValues(String name, String createdAt) {
        ContentValues values = new ContentValues();
        values.put("name", name);
        values.put("name_key", ledgerNameKey(name));
        values.put("created_at", createdAt);
        return values;
    }

    private static String ledgerNameKey(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private static ContentValues memberValues(long ledgerId, String name, long balance, String createdAt) {
        ContentValues values = new ContentValues();
        values.put("ledger_id", ledgerId);
        values.put("name", name);
        values.put("balance_cents", balance);
        values.put("created_at", createdAt);
        return values;
    }

    private static ContentValues transactionValues(long ledgerId, Long memberId, String memberName,
        long amount, long before, long after, String note, String createdAt) {
        ContentValues values = new ContentValues();
        values.put("ledger_id", ledgerId);
        values.put("member_id", memberId);
        values.put("member_name", memberName);
        values.put("amount_cents", amount);
        values.put("balance_before_cents", before);
        values.put("balance_after_cents", after);
        values.put("note", note);
        values.put("created_at", createdAt);
        return values;
    }

    private static JSONObject row(Cursor cursor) throws JSONException {
        JSONObject result = new JSONObject();
        for (int i = 0; i < cursor.getColumnCount(); i++) {
            String name = cursor.getColumnName(i);
            if (cursor.isNull(i)) {
                result.put(name, JSONObject.NULL);
            } else if (cursor.getType(i) == Cursor.FIELD_TYPE_INTEGER) {
                result.put(name, cursor.getLong(i));
            } else {
                result.put(name, cursor.getString(i));
            }
        }
        return result;
    }

    private static JSONArray collect(Cursor cursor) throws JSONException {
        JSONArray rows = new JSONArray();
        while (cursor.moveToNext()) rows.put(row(cursor));
        return rows;
    }

    private static JSONArray allRows(SQLiteDatabase db, String table, String columns) throws JSONException {
        try (Cursor cursor = db.rawQuery("SELECT " + columns + " FROM " + table + " ORDER BY id", null)) {
            return collect(cursor);
        }
    }

    private static String[] args(long... values) {
        String[] args = new String[values.length];
        for (int i = 0; i < values.length; i++) args[i] = Long.toString(values[i]);
        return args;
    }

    private static String validName(String input, String field) {
        String value = input.trim();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > 60 || value.indexOf(0) >= 0) {
            throw invalid(field + "必须是 1 到 60 个字符。");
        }
        return value;
    }

    private static String checkedNote(String note) {
        if (note != null && (note.codePointCount(0, note.length()) > 200 || note.indexOf(0) >= 0)) {
            throw invalid("备注最多 200 个字符。");
        }
        return note;
    }

    static String now() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'000000Z'", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    private static void assertImportNamesAvailable(SQLiteDatabase db, JSONArray ledgers) throws JSONException {
        if (ledgers.length() == 0) return;
        Map<String, String> incomingNames = new HashMap<>();
        for (int i = 0; i < ledgers.length(); i++) {
            String name = importedLedgerName(ledgers.getJSONObject(i));
            incomingNames.put(ledgerNameKey(name), name);
        }
        try (Cursor cursor = db.rawQuery("SELECT name_key FROM ledgers", null)) {
            while (cursor.moveToNext()) {
                String name = incomingNames.get(cursor.getString(0));
                if (name != null) throw invalid("本机已存在同名账本“" + name + "”，无法导入。");
            }
        }
    }

    private static String importedLedgerName(JSONObject row) throws JSONException {
        return validName(LedgerBackup.requiredText(row, "name"), "账本名称");
    }

    private static Map<Long, JSONObject> rowsById(JSONArray rows, boolean legacy) throws JSONException {
        // Inserting in source ID order preserves transaction order and list sort tie-breakers.
        Map<Long, JSONObject> sorted = new TreeMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (sorted.put(LedgerBackup.id(row, "id", legacy), row) != null) {
                throw invalid("备份中存在重复的数据编号。");
            }
        }
        return sorted;
    }

    private static long importedId(Map<Long, Long> ids, JSONObject row, String key, boolean legacy) throws JSONException {
        Long id = ids.get(LedgerBackup.id(row, key, legacy));
        if (id == null) throw invalid("备份中的账本或用户关联不存在。");
        return id;
    }

    private static Map<Long, Long> appendLedgers(SQLiteDatabase db, JSONArray ledgers, boolean legacy) throws JSONException {
        Map<Long, Long> ids = new HashMap<>();
        for (Map.Entry<Long, JSONObject> entry : rowsById(ledgers, legacy).entrySet()) {
            JSONObject row = entry.getValue();
            ContentValues values = ledgerValues(importedLedgerName(row), LedgerBackup.timestamp(row, "created_at", false));
            values.put("deleted_at", LedgerBackup.timestamp(row, "deleted_at", true));
            ids.put(entry.getKey(), db.insertOrThrow("ledgers", null, values));
        }
        return ids;
    }

    private static Map<Long, Long> appendMembers(SQLiteDatabase db, JSONArray members, boolean legacy,
        Map<Long, Long> ledgerIds) throws JSONException {
        Map<Long, Long> ids = new HashMap<>();
        for (Map.Entry<Long, JSONObject> entry : rowsById(members, legacy).entrySet()) {
            JSONObject row = entry.getValue();
            ContentValues values = memberValues(importedId(ledgerIds, row, "ledger_id", legacy),
                validName(LedgerBackup.requiredText(row, "name"), "用户姓名"),
                LedgerBackup.cents(row, "balance", legacy), LedgerBackup.timestamp(row, "created_at", false));
            ids.put(entry.getKey(), db.insertOrThrow("members", null, values));
        }
        return ids;
    }

    private static void appendTransactions(SQLiteDatabase db, JSONArray transactions, boolean legacy,
        Map<Long, Long> ledgerIds, Map<Long, Long> memberIds) throws JSONException {
        for (JSONObject row : rowsById(transactions, legacy).values()) {
            Long memberId = row.get("member_id") == JSONObject.NULL
                ? null : importedId(memberIds, row, "member_id", legacy);
            ContentValues values = transactionValues(importedId(ledgerIds, row, "ledger_id", legacy), memberId,
                validName(LedgerBackup.requiredText(row, "member_name"), "用户姓名"),
                LedgerBackup.cents(row, "amount", legacy), LedgerBackup.cents(row, "balance_before", legacy),
                LedgerBackup.cents(row, "balance_after", legacy), checkedNote(LedgerBackup.optionalText(row, "note")),
                LedgerBackup.timestamp(row, "created_at", false));
            db.insertOrThrow("transactions", null, values);
        }
    }

    private static void checkImportedBalances(SQLiteDatabase db, long firstImportedMemberId) {
        String query = """
            SELECT m.id,m.name,m.balance_cents,t.member_name,t.balance_before_cents,t.balance_after_cents
            FROM members AS m LEFT JOIN transactions AS t ON t.member_id = m.id
            WHERE m.id >= ?
            ORDER BY m.id,t.id
            """;
        try (Cursor cursor = db.rawQuery(query, args(firstImportedMemberId))) {
            long memberId = 0;
            long balance = 0;
            long after = 0;
            while (cursor.moveToNext()) {
                if (cursor.getLong(0) != memberId) {
                    if (after != balance) throw invalid("备份中的用户余额与流水不一致。");
                    memberId = cursor.getLong(0);
                    balance = cursor.getLong(2);
                    after = 0;
                }
                if (cursor.isNull(3) || !cursor.getString(1).equals(cursor.getString(3)) || cursor.getLong(4) != after) {
                    throw invalid("备份中的用户流水不连续或不完整。");
                }
                after = cursor.getLong(5);
            }
            if (after != balance) throw invalid("备份中的用户余额与流水不一致。");
        }
    }

    private static String decimalText(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    private static void writeCsvText(Writer out, String text) throws IOException {
        out.write("\"");
        if (text != null) {
            String trimmed = text.trim();
            if (!trimmed.isEmpty() && "=+-@".indexOf(trimmed.charAt(0)) >= 0) out.write("'");
            out.write(text.replace("\"", "\"\""));
        }
        out.write("\"");
    }
}
