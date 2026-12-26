package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Appointment;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.FileInfo;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import io.github.alexandertyagunov.lobsterdb.Types.Result;
import io.github.alexandertyagunov.lobsterdb.Types.Stats;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/** Values to JSON and back. */
final class ValuesTest {
    private ValuesTest() {}

    private static String written(Object value) {
        return new String(Values.write(value), StandardCharsets.UTF_8);
    }

    private static Result result(String text) {
        return Answers.result(text.getBytes(StandardCharsets.UTF_8), "");
    }

    private static void refuses(String name, Runnable read) {
        try {
            read.run();
        } catch (Wrong e) {
            return;
        }
        throw new AssertionError("accepted: " + name);
    }

    @Test
    static void write() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("a", null);
        record.put("b", true);
        record.put("c", "\"; drop | $x\n\\\u00fc\ud83e\udd9e");
        record.put("d", Long.MAX_VALUE);
        record.put("e", 0.1);
        record.put("f", new BigDecimal("0.10"));
        record.put("g", LocalDate.of(2026, 1, 31));
        record.put("h", Instant.parse("2026-01-02T02:04:05.678901999Z"));
        record.put("i", new Appointment(LocalDateTime.of(2027, 5, 3, 9, 0), "Europe/Paris"));
        record.put("j", new Json("{\"x\":[1]}"));
        record.put("k", new NewFile("a.txt", "", new byte[] {'h', 'i'}));
        record.put("l", new NewFile("b", "text/plain", new byte[0]));
        record.put("m", new BigDecimal("1E+3"));
        record.put("n", List.of(1, List.of(), Map.of()));
        record.put("o", BigInteger.valueOf(Long.MIN_VALUE));
        equal("JSON", """
                {"a":null,"b":true,"c":"\\"; drop | $x\\u000a\\\\\u00fc\ud83e\udd9e","d":9223372036854775807,"e":0.1,\
                "f":"0.1","g":"2026-01-31","h":"2026-01-02T02:04:05.678901Z","i":"2027-05-03T09:00:00[Europe/Paris]",\
                "j":{"x":[1]},"k":{"name":"a.txt","content":"aGk="},\
                "l":{"name":"b","type":"text/plain","content":""},"m":"1000","n":[1,[],{}],\
                "o":-9223372036854775808}""", written(record));
    }

    @Test
    static void writeRefuses() {
        Map<String, Object> twice = new IdentityHashMap<>();
        twice.put(new String("a"), 1);
        twice.put(new String("a"), 2);
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("NaN", Double.NaN);
        table.put("infinite", Float.POSITIVE_INFINITY);
        table.put("large integer", BigInteger.ONE.shiftLeft(63));
        table.put("bytes", VALUE.getBytes(StandardCharsets.UTF_8));
        table.put("other class", new StringBuilder(VALUE));
        table.put("large year", LocalDate.of(10_000, 1, 1));
        table.put("year 0", Instant.parse("0000-01-01T00:00:00Z"));
        table.put("30 digits", new BigDecimal("1".repeat(30)));
        table.put("10 digits after the point", new BigDecimal("1.0000000001"));
        table.put("very large", new BigDecimal("1E+1000000000"));
        table.put("very small", new BigDecimal("1E-1000000000"));
        table.put("wrong JSON", new Json("{\"a\":" + VALUE));
        table.put("two JSON values", new Json("1 2"));
        table.put("no JSON", new Json(""));
        table.put("name twice in JSON", new Json("[{\"a\":1,\"\\u0061\":2}]"));
        table.put("name twice", twice);
        table.put("name that is no text", Map.of(1, 2));
        table.put("path", new NewFile("../" + VALUE, "", new byte[0]));
        table.put("large file", new NewFile("a", "", new byte[(4 << 20) + 1]));
        table.put("half of a pair", "\ud800");
        table.put("half of a pair in a name", Map.of("\udc00", 1));
        table.put("half of a pair in JSON", new Json("\"\ud800\""));
        table.forEach((name, value) -> fails(LobsterException.Request.class, name, () -> written(value)));
        fails(LobsterException.Request.class, "many levels", () -> written(levels(65)));
        fails(LobsterException.Request.class, "many levels of JSON",
                () -> written(List.of(new Json("[".repeat(64) + "]".repeat(64)))));
        written(levels(64));
        written(List.of(new Json("[".repeat(63) + "]".repeat(63))));

        Client client = new Client("http://127.0.0.1:1", "x");
        for (Change change : List.of(Change.operation("insert", Map.of("op", "purge")), Change.delete("t", 0),
                Change.undo(-1))) {
            fails(LobsterException.Request.class, "change", () -> client.write(List.of(change)));
        }
        client.close();
    }

    private static Object levels(int count) {
        Object value = List.of();
        for (int i = 1; i < count; i++) {
            value = List.of(value);
        }
        return value;
    }

    @Test
    static void readEachType() {
        Result result = result("""
                {"rows":[["9223372036854775807","2",100000000000000000000,"0.123456789","12.50",true,"a\\n\u00fc","b",
                "2026-01-31","2026-01-02T02:04:05.678901Z","2027-05-03T09:00[Europe/Paris]",
                {"name":"a","type":"b","size":3},{"x": 1},[1]],
                [null,null,null,null,null,null,null,null,null,null,null,null,null,null]],
                "columns":["a","b","c","d","e","f","g","h","i","j","k","l","m","n"],
                "types":["int","link x","float","decimal","money EUR","bool","string","choice","date","timestamp",
                "appointment","file","json","new"],
                "stats":{"plan":"p","rows":2,"scanned":5,"truncated":true,"elapsed_us":7,"new":[{}]},"new":1}""");
        equal("values", List.of(Long.MAX_VALUE, 2L, 1e20, new BigDecimal("0.123456789"), new BigDecimal("12.50"), true,
                "a\n\u00fc", "b", LocalDate.of(2026, 1, 31), Instant.parse("2026-01-02T02:04:05.678901Z"),
                new Appointment(LocalDateTime.of(2027, 5, 3, 9, 0), "Europe/Paris"),
                new FileInfo("a", "b", 3, Optional.empty()), new Json("{\"x\": 1}"), new Json("[1]")),
                result.rows().get(0));
        equal("nulls", Collections.nCopies(14, null), result.rows().get(1));
        equal("stats", new Stats("p", 2, 5, true, Duration.ofNanos(7000)), result.stats());
        equal("records", 2L, result.records().get(0).get("b"));

        Result twoNames = result("{\"columns\":[\"a\",\"a\"],\"types\":[\"int\",\"int\"],\"rows\":[],"
                + "\"stats\":{\"rows\":0,\"truncated\":false}}");
        fails(LobsterException.Request.class, "two equal names", twoNames::records);
        equal("a token with a role of the database", new Stats("", 0, 0, false, Duration.ZERO), twoNames.stats());
    }

    private static String oneValue(String type, String rows, String count) {
        return "{\"columns\":[\"a\"],\"types\":[\"" + type + "\"],\"rows\":" + rows
                + ",\"stats\":{\"truncated\":false,\"rows\":" + count + "}}";
    }

    @Test
    static void readRefuses() {
        Map<String, List<String>> table = Map.ofEntries(
                Map.entry("int", List.of("1", "true", "\"1.0\"", "\"1e3\"", "\"9223372036854775808\"", "\"+1\"",
                        "\"\"", "\"-\"", "\" 1\"", "\"\u0661\"")),
                Map.entry("link c", List.of("1")),
                Map.entry("float", List.of("1e999", "\"1\"", "{}", "01", "1.", ".5", "+1", "-", "1e", "NaN")),
                Map.entry("decimal", List.of("1", "\"1e3\"", "\"0.1234567891\"", "\"\u0661\"")),
                Map.entry("money EUR", List.of("1.5", "\"\"")),
                Map.entry("bool", List.of("1", "\"true\"", "tru", "falsey")),
                Map.entry("string", List.of("1", "{}", "[]", "\"\n\"", "\"\\x\"", "\"\\u12\"", "\"\\ud800\"",
                        "\"\\udc00\\ud800\"")),
                Map.entry("date", List.of("\"2026-02-30\"", "1", "\"x\"")),
                Map.entry("timestamp", List.of("\"2026-01-01\"", "1")),
                Map.entry("appointment", List.of("\"x\"", "\"[a]\"", "\"a[]\"")),
                Map.entry("file", List.of("1", "{\"size\":-1}", "{\"size\":\"1\"}")));
        table.forEach((type, values) -> values.forEach(value ->
                refuses(type + " " + value, () -> result(oneValue(type, "[[" + value + "]]", "1")))));
        for (String rows : List.of("[[\"1\",\"2\"]]", "[[]]", "[null]", "[[\"1\"],[\"1\"]]", "[]", "[[\"1\"],]")) {
            refuses(rows, () -> result(oneValue("int", rows, "1")));
        }
    }

    /** Numbers that would need too much memory before the first row is read. */
    @Test
    static void sdk12_WrongNumberOfRows() {
        for (String rows : List.of("-1", "1", "100001", "4611686018427387904", "9223372036854775807", "1e3", "1.0")) {
            refuses(rows, () -> result(oneValue("int", "[]", rows)));
        }
    }

    /** Changes good answers by chance. Each one must be read or refused, without another error. */
    @Test
    static void sdk14_ChangedAnswers() {
        List<String> good = List.of(
                oneValue("file", "[[{\"name\":\"a\",\"type\":\"b\",\"size\":1}]]", "1"),
                oneValue("money EUR", "[[\"-1.5\"]]", "1"),
                oneValue("json", "[[{\"a\":[1e5,\"\\ud83e\\udd9e\"]}]]", "1"),
                oneValue("appointment", "[[\"2027-05-03T09:00[Europe/Paris]\"]]", "1"),
                "{\"types\":{\"a\":{\"b\":\"date\"}},\"records\":[{\"collection\":\"a\",\"id\":\"1\","
                        + "\"before\":\"purged\",\"after\":{\"b\":\"2026-01-31\",\"c\":[{}]}}],"
                        + "\"committed\":false,\"dry_run\":true,\"more\":0,\"added_fields\":[{\"collection\":\"a\","
                        + "\"field\":\"b\",\"filled\":1,\"visible_to_roles\":[\"r\"]}],\"new\":1}",
                "{\"changes\":[{\"change\":1,\"at\":\"2026-01-02T02:04:05Z\",\"before\":null,\"after\":{}}]}");
        // The seed is fixed, so a failure comes back.
        Random random = new Random(7600);
        String bytes = "{}[]\",:\\0019eE+-.ntu \u0000\u00ff";
        int read = 0;
        for (int i = 0; i < 200_000; i++) {
            StringBuilder text = new StringBuilder(good.get(i % good.size()));
            for (int change = random.nextInt(3); change >= 0; change--) {
                int at = random.nextInt(text.length());
                char c = bytes.charAt(random.nextInt(bytes.length()));
                switch (random.nextInt(3)) {
                    case 0 -> text.setCharAt(at, c);
                    case 1 -> text.insert(at, c);
                    default -> text.delete(at, Math.min(text.length() - 1, at + random.nextInt(9)));
                }
            }
            byte[] body = text.toString().getBytes(StandardCharsets.ISO_8859_1);
            Answers.Asked asked = new Answers.Asked(5, 1, true, true);
            for (Runnable reader : List.<Runnable>of(() -> Answers.result(body, ""),
                    () -> Answers.dryRun(body, asked, ""), () -> Answers.history(body, "a", false, ""),
                    () -> Answers.written(body, asked, false, ""), () -> Answers.info(body, ""),
                    () -> Answers.keyLife(body), () -> Notes.recalled(body, ""),
                    () -> Patterns.read(body, new Patterns.PatternRequest("a"), ""))) {
                try {
                    reader.run();
                    read++;
                } catch (Wrong e) {
                    // This is the only permitted error.
                } catch (RuntimeException e) {
                    throw new AssertionError(text.toString(), e);
                }
            }
        }
        isTrue("some answers are still good", read > 1000);
    }

    @Test
    static void sdk14_OnlyPlainData() {
        List<Object> seen = new ArrayList<>();
        for (String type : List.of("json", "java.lang.Runtime", "string\u0000", "")) {
            seen.add(result(oneValue(type.replace("\u0000", "\\u0000"), "[[{\"@class\":\"java.lang.Runtime\"}]]", "1"))
                    .rows().get(0).get(0));
        }
        isTrue("each value is a Json", seen.stream().allMatch(value -> value instanceof Json));
    }
}
