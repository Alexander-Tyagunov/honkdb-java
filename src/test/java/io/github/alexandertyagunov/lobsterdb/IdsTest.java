package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryRequest;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.Param;
import io.github.alexandertyagunov.lobsterdb.Types.WriteResult;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

/** The ids of records, answers with many levels, and long numbers. */
final class IdsTest {
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;
    private static final String REPLAYED = "Lobster-Replayed: yes\r\n";

    private IdsTest() {}

    /** Only a repeated answer to a write can have the id 0. */
    @Test
    static void idsOfAnAnswer() throws Exception {
        AtomicReference<String> next = new AtomicReference<>("");
        try (FakeServer fake = FakeServer.withKeys((request, out) -> write(out, next.get()));
                Client client = fake.clientWithKeys()) {
            List<Change> two = List.of(INSERT.get(0), INSERT.get(0));
            interface Writer {
                WriteResult write(String headers, String ids, String more);
            }
            Writer writer = (headers, ids, more) -> {
                next.set(answer(200, "application/json", headers,
                        "{\"committed\":true,\"inserted_ids\":" + ids + more + "}"));
                return client.write(two);
            };
            OptionalLong none = OptionalLong.empty();
            OptionalLong six = OptionalLong.of(6);
            Map<String, List<OptionalLong>> good = Map.of("[\"0\",\"6\"]", List.of(none, six),
                    "[\"6\",\"0\"]", List.of(six, none), "[\"0\",\"0\"]", List.of(none, none),
                    "[\"6\",\"9223372036854775807\"]", List.of(six, OptionalLong.of(Long.MAX_VALUE)));
            good.forEach((ids, want) -> {
                WriteResult saved = writer.write(REPLAYED, ids, ",\"defaults_complete\":false");
                equal(ids, want, saved.insertedIds());
                equal("defaults of " + ids, List.of(), saved.defaults());
            });
            for (String header : List.of("", "Lobster-Replayed: no\r\n", "Lobster-Replayed: \r\n",
                    "Lobster-Replayed: Yes\r\n", REPLAYED + REPLAYED)) {
                fails(UNKNOWN, "0 with the header " + header, () -> writer.write(header, "[\"0\",\"6\"]", ""));
            }
            for (String id : List.of("\"00\"", "\"-0\"", "\"-1\"", "\"+1\"", "\"01\"", "\"9223372036854775808\"",
                    "\"\"", "\" 1\"", "\"1.0\"", "\"\u0661\"", "0", "1", "null")) {
                String ids = "[\"6\"," + id.replace("\u0661", "\\u0661") + "]";
                fails(UNKNOWN, "id " + id, () -> writer.write("", ids, ""));
                fails(UNKNOWN, "repeated id " + id, () -> writer.write(REPLAYED, ids, ""));
            }
            String defaults = ",\"types\":{\"t\":{\"l\":\"link t\"}},"
                    + "\"defaults\":[{\"collection\":\"t\",\"id\":\"%s\",\"record\":{\"l\":\"%s\"}}]";
            equal("defaults", 1, writer.write("", "[\"6\"]", defaults.formatted("6", "5")).defaults().size());
            for (String[] wrong : new String[][] {{"0", "5"}, {"6", "0"}, {"6", "05"}, {"06", "5"}}) {
                fails(UNKNOWN, "defaults " + Arrays.toString(wrong),
                        () -> writer.write("", "[\"6\"]", defaults.formatted((Object[]) wrong)));
            }
            fails(UNKNOWN, "defaults in a repeated answer",
                    () -> writer.write(REPLAYED, "[\"6\"]", defaults.formatted("6", "5")));
        }
    }

    private static Client withKeys(FakeServer proxy, String token) {
        return Client.builder(proxy.address(), token).writeKeys(true).build();
    }

    /** Gets the id 0 from the real server. A proxy gives each write the same key. */
    @Test
    static void server_RepeatedAnswers() throws Exception {
        AtomicReference<String> last = new AtomicReference<>("");
        try (RealServer server = new RealServer(); Client admin = server.client("admin")) {
            admin.write(List.of(EditServerTest.collection("notes", "owner", "string", "text", "string"),
                    Change.operation("set_roles", Map.of("roles",
                            List.of(Map.of("name", "own", "rule", "write notes where owner = me()"))))));
            FakeServer.Handler handler = (request, out) -> {
                if (request.target().equals("/v1/write")) {
                    // Each token has its own keys.
                    request.headers().put("idempotency-key", "test-of-repeated-answers");
                }
                byte[] answer;
                try {
                    answer = EditServerTest.pass(server.port, request);
                } catch (Exception e) {
                    return false;
                }
                last.set(new String(answer, StandardCharsets.ISO_8859_1));
                OutputStream raw = FakeServer.raw(out);
                raw.write(answer);
                raw.flush();
                return false;
            };
            try (FakeServer proxy = FakeServer.withInfo(handler);
                    Client all = withKeys(proxy, server.token("all", "write"));
                    Client anna = withKeys(proxy, server.token("anna", "own"))) {
                List<OptionalLong> first = twoNotes(all);
                List<OptionalLong> own = twoNotes(anna);
                isTrue("a first answer", !last.get().toLowerCase(Locale.ROOT).contains("lobster-replayed"));
                OptionalLong none = OptionalLong.empty();
                interface Check {
                    void run(String name, Client client, OptionalLong... want);
                }
                Check check = (name, client, want) -> {
                    equal(name, List.of(want), twoNotes(client));
                    isTrue(name + ": it is repeated",
                            last.get().toLowerCase(Locale.ROOT).contains("\r\nlobster-replayed: yes\r\n"));
                };
                check.run("nothing changed", all, first.get(0), first.get(1));
                check.run("nothing changed for a role", anna, own.get(0), own.get(1));
                admin.write(List.of(purge(first.get(0))));
                check.run("purged", all, none, first.get(1));
                admin.write(List.of(Change.update("notes", own.get(1).orElseThrow(), Map.of("owner", "bob"))));
                check.run("hidden from the role", anna, own.get(0), none);
                admin.write(List.of(purge(own.get(0))));
                check.run("purged and hidden", anna, none, none);
                equal("notes", 2L, EditServerTest.one(admin, "notes | agg count()"));
            }
        }
    }

    /** Saves two notes the first time, and gets the answer again each other time. */
    private static List<OptionalLong> twoNotes(Client client) {
        Change note = Change.insert("notes", Map.of("owner", "anna"));
        return client.write(List.of(note, note)).insertedIds();
    }

    private static Change purge(OptionalLong id) {
        return Change.operation("purge", Map.of("collection", "notes", "id", id.orElseThrow()));
    }

    private static byte[] result(String types, String row) {
        String columns = "\"id\"" + ",\"id\"".repeat(types.split(",").length - 1);
        return ("{\"columns\":[" + columns + "],\"types\":[" + types + "],\"rows\":[[" + row
                + "]],\"stats\":{\"rows\":1,\"truncated\":false}}").getBytes(StandardCharsets.UTF_8);
    }

    private static void isWrong(String name, Runnable read) {
        try {
            read.run();
        } catch (Wrong e) {
            return;
        }
        throw new AssertionError(name + " was accepted");
    }

    /** The caller can ask for a parameter of its own, and a column gets each name from the query. */
    @Test
    static void linksOfAnAnswer() {
        List<Object> row = Answers.result(
                result("\"int\",\"link t\",\"link t\"", "\"0\",\"0\",null"), "").rows().get(0);
        equal("row", Arrays.asList(0L, 0L, null), row);
        for (String type : List.of("\"int\"", "\"link t\"")) {
            for (String id : List.of("01", "-0", "00", "+1")) {
                isWrong(type + " " + id, () -> Answers.result(result(type, "\"" + id + "\""), ""));
            }
        }
        isWrong("link -1", () -> Answers.result(result("\"link t\"", "\"-1\""), ""));
        for (String link : List.of("\"5\"", "null", "\"0\"", "\"05\"", "\"-5\"")) {
            byte[] body = ("{\"types\":{\"t\":{\"l\":\"link t\"}},\"more\":0,\"records\":[{\"collection\":\"t\","
                    + "\"id\":\"1\",\"before\":null,\"after\":{\"l\":" + link + "}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            if (link.equals("\"5\"") || link.equals("null")) {
                Answers.dryRun(body, Answers.Asked.by(List.of()), "");
            } else {
                isWrong("a record with the link " + link, () -> Answers.dryRun(body, Answers.Asked.by(List.of()), ""));
            }
        }
    }

    private static List<Change> changes(Object id) {
        return List.of(Change.operation("purge", Map.of("collection", "t", "id", id)),
                Change.operation("undo", Map.of("change", id)), Change.insert("t", Map.of("id", id)));
    }

    @Test
    static void idsOfARequest() throws Exception {
        try (FakeServer fake = FakeServer.sending(FakeServer.json("{\"committed\":true,\"inserted_ids\":[]}"));
                Client client = new Client(fake.address(), TOKEN)) {
            for (Object id : List.of(1, 7L, (short) 7, (byte) 7, BigInteger.TEN, "7", "9223372036854775807",
                    new Json("7"), new Json("\"7\""))) {
                for (Change change : changes(id)) {
                    client.write(List.of(change));
                }
            }
            int sent = fake.requests.get();
            for (Object id : List.of(0, -1, 0L, BigInteger.ONE.shiftLeft(63), "0", "07", "00", "+7", "-7", " 7", "7 ",
                    "", "7.0", "9223372036854775808", "\u0667", 7.0, true, new Json("0"), new Json("\"07\""),
                    new Json("7.0"), new Json("-7"), new Json("\""), List.of(7))) {
                for (Change change : changes(id)) {
                    fails(REQUEST, "id " + id, () -> client.write(List.of(change)));
                }
            }
            for (long id : new long[] {0, -1}) {
                fails(REQUEST, "update", () -> client.write(List.of(Change.update("t", id, Map.of()))));
                fails(REQUEST, "link", () -> client.query("t | where l = $l", Map.of("l", Param.link("t", id))));
            }
            equal("requests", sent, fake.requests.get());
        }
    }

    private static byte[] nested(String type, int levels, String inside) {
        return result("\"" + type + "\"", "[".repeat(levels) + inside + "]".repeat(levels));
    }

    private static long leastTime(int levels, String inside) {
        byte[] body = nested("new", levels, inside);
        long least = Long.MAX_VALUE;
        for (int i = 0; i < 7; i++) {
            long start = System.nanoTime();
            Answers.result(body, "");
            least = Math.min(least, System.nanoTime() - start);
        }
        return least;
    }

    @Test
    static void sdk12_LevelsOfAnAnswer() {
        for (String type : List.of("json", "new")) {
            Answers.result(nested(type, JsonReader.MAX_ANSWER_DEPTH - 3, "1"), "");
            isWrong("one level more",
                    () -> Answers.result(nested(type, JsonReader.MAX_ANSWER_DEPTH - 2, "1"), ""));
        }
        // The time must not grow with the levels.
        String text = "\"" + "x".repeat(8 << 20) + "\"";
        long one = leastTime(1, text);
        long many = leastTime(120, text);
        isTrue("one level needs " + one + " ns, and 120 levels need " + many + " ns", many < 5 * one);
    }

    /** Numbers of 1,000 digits, with those of the exponent, and one that is a little longer. */
    private static final List<String> LONG_NUMBERS = List.of(
            "-0." + "9".repeat(999) + "E-0400", "-0." + "9".repeat(996) + "E-400", "9".repeat(1000),
            "-" + "7".repeat(1000), "1." + "7".repeat(996) + "e+308", "1e-" + "0".repeat(996) + "400", "1e400",
            "1E+0400", "0e400", "1e-400", "1.50", "-0", "18446744073709551617");
    private static final List<String> WRONG_NUMBERS = List.of(
            "9".repeat(1011), "0." + "9".repeat(1009), "1e-" + "0".repeat(1008), "1e401", "1E+401", "-1.5e-401",
            "0e401", "1e-999999999", "0e9999999999999999999999", "1e4294967297", "1e18446744073709551616",
            "1e-" + "0".repeat(900) + "401");

    /** A value alone, in a list, and deep in a json value. */
    private static List<String> around(String number) {
        return List.of(number, "[1," + number + "]",
                "{\"a\":[{\"b\":" + number + ",\"" + number + "\":[" + number + "]}]}");
    }

    @Test
    static void sdk12_LongNumbers() throws Exception {
        for (String number : LONG_NUMBERS) {
            for (String value : around(number)) {
                for (String type : List.of("json", "new")) {
                    Object read = Answers.result(result("\"" + type + "\"", value), "").rows().get(0).get(0);
                    equal(type, value, ((Json) read).text());
                }
                byte[] dry = ("{\"types\":{\"t\":{\"j\":\"json\"}},\"more\":0,\"records\":[{\"collection\":\"t\","
                        + "\"id\":\"1\",\"before\":null,\"after\":{\"j\":" + value + ",\"new\":" + value + "}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                equal("record", Map.of("j", new Json(value), "new", new Json(value)),
                        Answers.dryRun(dry, Answers.Asked.by(List.of()), "").records().get(0).after().record());
                equal("sent", value, new String(Values.write(new Json(value)), StandardCharsets.UTF_8));
            }
            // A program can calculate with each number that the client gives it.
            BigDecimal exact = new BigDecimal(number);
            isTrue("digits", exact.toPlainString().length() < 1500 && exact.toBigInteger().bitLength() < 5000);
            // The nearest float. It is infinite for a number that is too large.
            isTrue("double", Double.parseDouble(number) == exact.doubleValue());
        }
        String small = LONG_NUMBERS.get(0);
        equal("float", Double.parseDouble(small),
                Answers.result(result("\"float\"", small), "").rows().get(0).get(0));
    }

    @Test
    static void sdk12_NumbersThatAreTooLong() throws Exception {
        for (String number : WRONG_NUMBERS) {
            for (String value : around(number)) {
                for (String type : List.of("json", "new")) {
                    isWrong(type, () -> Answers.result(result("\"" + type + "\"", value), ""));
                }
                fails(REQUEST, "sent", () -> Values.write(new Json(value)));
            }
            isWrong("float", () -> Answers.result(result("\"float\"", number), ""));
        }
        String answer = new String(result("\"json\"", "[1e401]"), StandardCharsets.UTF_8);
        try (FakeServer fake = FakeServer.sending(FakeServer.json(answer));
                Client client = new Client(fake.address(), TOKEN)) {
            fails(LobsterException.Protocol.class, "query", () -> client.query("a"));
        }
        // The largest answer. The time is for a busy computer.
        byte[] large = result("\"json\"", "9".repeat(16 << 20));
        long start = System.nanoTime();
        isWrong("16 MiB", () -> Answers.result(large, ""));
        long took = System.nanoTime() - start;
        isTrue("it needs " + took + " ns", took < 2_000_000_000L);
    }

    /** An older server rounds the numbers, and a newer one keeps their text. The client reads both. */
    @Test
    static void server_NumbersOfJson() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("admin")) {
            Map<String, Object> field = Map.of("name", "more", "type", "json");
            client.write(List.of(Change.operation("create_collection",
                    Map.of("collection", "things", "fields", List.of(field)))));
            String all = "[1.50,-0." + "9".repeat(996) + "E-400,[{\"a\":" + "7".repeat(300) + "}],1e-400]";
            client.write(List.of(Change.insert("things", Map.of("more", new Json(all)))));
            String got = ((Json) client.query("things | select more").rows().get(0).get(0)).text();
            isTrue("value", got.startsWith("[1.5,") || got.equals(all));
        }
    }

    /**
     * Imports a value with more levels than one in a request can have, because the levels of the request count there.
     * sdk12_LevelsOfAnAnswer has the deeper values of records from an earlier version.
     */
    @Test
    static void server_LevelsOfJson() throws Exception {
        // The import refuses a value with more levels.
        String value = "[".repeat(64) + "1" + "]".repeat(64);
        Path file = Files.createTempFile("deep", ".json");
        Files.writeString(file, "[{\"n\":1,\"more\":" + value + "},{\"n\":2,\"more\":{\"a\":1}}]");
        try (RealServer server = new RealServer(false, List.of("import", file.toString(), "--into", "things"));
                Client client = server.client("admin")) {
            List<Object> got = new ArrayList<>();
            got.add(client.query("things | sort n | select more").rows().get(0).get(0));
            got.add(client.dryRun(List.of(Change.delete("things", 1))).records().get(0).before().record().get("more"));
            got.add(client.history(HistoryRequest.ofRecord("things", 1)).changes().get(0).after().record().get("more"));
            for (Object one : got) {
                equal("value", value, ((Json) one).text());
            }
        }
    }
}
