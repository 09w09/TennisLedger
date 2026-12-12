package com.tennisledger.local;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class LedgerBackup {
    static final String FORMAT = "tennisledger-local";
    static final String LEGACY_FORMAT = "tennisledger-supabase";
    static final int VERSION = 1;
    static final int MAX_BYTES = 64 * 1024 * 1024;

    private static final Pattern TIMESTAMP = Pattern.compile(
        "([0-9]{4}-[0-9]{2}-[0-9]{2})[T ]([0-9]{2}:[0-9]{2}:[0-9]{2})"
            + "(?:\\.([0-9]{1,9}))?(Z|[+-][0-9]{2}(?::?[0-9]{2})?)"
    );

    private LedgerBackup() {}

    static JSONObject read(InputStream input) throws IOException, JSONException {
        try (JsonReader reader = new JsonReader(new BufferedReader(new InputStreamReader(
            new LimitedInput(input), StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        )))) {
            Object value = readValue(reader, 0);
            if (!(value instanceof JSONObject) || reader.peek() != JsonToken.END_DOCUMENT) {
                throw LedgerStore.invalid("备份文件必须包含一个 JSON 对象。");
            }
            return (JSONObject) value;
        }
    }

    static boolean isLegacy(JSONObject snapshot) throws JSONException {
        String format = requiredText(snapshot, "format");
        long version = integer(snapshot.get("version"), 0, Integer.MAX_VALUE, false);
        if (version != VERSION || !(FORMAT.equals(format) || LEGACY_FORMAT.equals(format))) {
            throw LedgerStore.invalid("备份格式或版本不受支持。");
        }
        return LEGACY_FORMAT.equals(format);
    }

    static long id(JSONObject row, String key, boolean legacy) throws JSONException {
        return integer(row.get(key), 1, LedgerStore.MAX_ID, legacy);
    }

    static long cents(JSONObject row, String key, boolean legacy) throws JSONException {
        long min = key.equals("amount") ? -LedgerStore.MAX_CENTS : 0;
        if (!legacy) return integer(row.get(key + "_cents"), min, LedgerStore.MAX_CENTS, false);
        try {
            long value = decimal(row.get(key), true).movePointRight(2).longValueExact();
            if (value < min || value > LedgerStore.MAX_CENTS) throw new ArithmeticException();
            return value;
        } catch (ArithmeticException | NumberFormatException e) {
            throw LedgerStore.invalid("备份中的金额超出范围或精确度超过分。");
        }
    }

    static long integer(Object value, long min, long max, boolean allowString) {
        try {
            BigDecimal number = decimal(value, allowString);
            if (!allowString && number.scale() > 0) throw new ArithmeticException();
            long integer = number.longValueExact();
            if (integer < min || integer > max) throw new ArithmeticException();
            return integer;
        } catch (ArithmeticException | NumberFormatException e) {
            throw LedgerStore.invalid("整数参数超出范围或格式错误。");
        }
    }

    private static BigDecimal decimal(Object value, boolean allowString) {
        if (value instanceof Number || (allowString && value instanceof String)) {
            String text = value.toString();
            if (text.length() <= 128) {
                BigDecimal number = new BigDecimal(text);
                if (number.scale() >= -128 && number.scale() <= 128) return number;
            }
        }
        throw new NumberFormatException();
    }

    static String requiredText(JSONObject row, String key) throws JSONException {
        Object value = row.get(key);
        if (!(value instanceof String)) throw LedgerStore.invalid("备份中存在无效的文本字段。");
        return (String) value;
    }

    static String optionalText(JSONObject row, String key) throws JSONException {
        return row.get(key) == JSONObject.NULL ? null : requiredText(row, key);
    }

    static String timestamp(JSONObject row, String key, boolean nullable) throws JSONException {
        String value = nullable ? optionalText(row, key) : requiredText(row, key);
        if (value == null) return null;
        Matcher match = TIMESTAMP.matcher(value);
        if (!match.matches()) throw LedgerStore.invalid("备份中存在无效的时间。");

        String zone = match.group(4).replace(":", "");
        if (zone.equals("Z")) zone = "+0000";
        if (zone.length() == 3) zone += "00";
        if (Integer.parseInt(zone.substring(1, 3)) > 23 || Integer.parseInt(zone.substring(3)) > 59) {
            throw LedgerStore.invalid("备份中存在无效的时区。");
        }

        SimpleDateFormat parser = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT);
        parser.setLenient(false);
        SimpleDateFormat utc = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT);
        utc.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            Date wholeSeconds = parser.parse(match.group(1) + "T" + match.group(2) + zone);
            String fraction = match.group(3) == null ? "" : match.group(3);
            return utc.format(wholeSeconds) + "." + (fraction + "000000000").substring(0, 9) + "Z";
        } catch (ParseException e) {
            throw LedgerStore.invalid("备份中存在无效的时间。");
        }
    }

    private static Object readValue(JsonReader reader, int depth) throws IOException, JSONException {
        if (depth > 8) throw LedgerStore.invalid("备份文件结构无效。");
        switch (reader.peek()) {
            case BEGIN_OBJECT:
                JSONObject map = new JSONObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (map.has(name)) throw LedgerStore.invalid("备份文件含有重复字段。");
                    map.put(name, readValue(reader, depth + 1));
                }
                reader.endObject();
                return map;
            case BEGIN_ARRAY:
                JSONArray list = new JSONArray();
                reader.beginArray();
                while (reader.hasNext()) list.put(readValue(reader, depth + 1));
                reader.endArray();
                return list;
            case STRING:
                return reader.nextString();
            case NUMBER:
                return decimal(reader.nextString(), true);
            case BOOLEAN:
                return reader.nextBoolean();
            case NULL:
                reader.nextNull();
                return JSONObject.NULL;
            default:
                throw LedgerStore.invalid("备份文件结构无效。");
        }
    }

    private static final class LimitedInput extends FilterInputStream {
        private long bytes;

        LimitedInput(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value != -1) count(1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) count(read);
            return read;
        }

        private void count(int read) {
            bytes += read;
            if (bytes > MAX_BYTES) throw LedgerStore.invalid("备份文件不能超过 64 MB。");
        }
    }
}
