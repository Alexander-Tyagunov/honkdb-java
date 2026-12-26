package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.LobsterException.RecordChanged;
import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Appointment;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.Query;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/** Client.edit and expected values with the real server. */
final class EditServerTest {
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;

    private EditServerTest() {}

    /** Makes a collection. The kinds have a name and a type for each field. */
    static Change collection(String name, String... kinds) {
        List<Map<String, String>> fields = new ArrayList<>();
        for (int i = 0; i < kinds.length; i += 2) {
            fields.add(Map.of("name", kinds[i], "type", kinds[i + 1]));
        }
        return Change.operation("create_collection", Map.of("collection", name, "fields", fields));
    }

    static Object one(Client client, String query) {
        return client.query(query).rows().get(0).get(0);
    }

    private static Map<String, ?> addOne(RecordView record) {
        return Map.of("n", record.getLong("n") + 1);
    }

    /** Runs a task in several threads, and throws the first error. */
    private static void together(int count, Tests.Action task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        List<Future<?>> all = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            all.add(pool.submit(() -> {
                task.run();
                return null;
            }));
        }
        try {
            for (Future<?> result : all) {
                result.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** Several clients start from the same value. In each round, exactly one of them can save. */
    @Test
    static void server_ExpectingInARace() throws Exception {
        try (RealServer server = new RealServer(); Client first = server.client("write");
                Client second = new Client("http://127.0.0.1:" + server.port, server.token("second", "write"))) {
            first.write(List.of(collection("counters", "n", "int"), Change.insert("counters", Map.of("n", 0))));
            for (int round = 0; round < 50; round++) {
                int old = round;
                AtomicInteger number = new AtomicInteger();
                AtomicInteger saved = new AtomicInteger();
                AtomicInteger changed = new AtomicInteger();
                CountDownLatch start = new CountDownLatch(4);
                together(4, () -> {
                    int own = number.getAndIncrement();
                    Change change = Change.update("counters", 1, Map.of("n", (old + 1) * 100 + own))
                            .expecting(Map.of("n", old));
                    start.countDown();
                    start.await();
                    try {
                        (own % 2 == 0 ? first : second).write(List.of(change));
                        saved.incrementAndGet();
                    } catch (RecordChanged e) {
                        changed.incrementAndGet();
                    }
                });
                equal("saved and changed", List.of(1, 3), List.of(saved.get(), changed.get()));
                first.write(List.of(Change.update("counters", 1, Map.of("n", old + 1))));
            }
        }
    }

    /** Calls edit again after RecordChanged, as a program does for a busy record. */
    private static void editUntilSaved(Client client) {
        while (true) {
            try {
                client.edit("counters", 1, List.of("n"), EditServerTest::addOne);
                return;
            } catch (RecordChanged e) {
                // Another thread was faster 5 times.
            }
        }
    }

    @Test
    static void server_EditInARace() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            client.write(List.of(collection("counters", "n", "int"), Change.insert("counters", Map.of("n", 0))));
            together(6, () -> {
                for (int i = 0; i < 25; i++) {
                    editUntilSaved(client);
                }
            });
            equal("total", 150L, one(client, "counters | select n"));
        }
    }

    /** Sends a request to the server, and returns the bytes of the answer. */
    static byte[] pass(int port, FakeServer.Request request) throws Exception {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        Map<String, String> headers = new HashMap<>(request.headers());
        headers.put("host", "127.0.0.1:" + port);
        headers.put("connection", "close");
        StringBuilder head = new StringBuilder(request.method() + " " + request.target() + " HTTP/1.1\r\n");
        headers.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
        all.writeBytes(head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        all.writeBytes(request.body());
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.getOutputStream().write(all.toByteArray());
            return socket.getInputStream().readAllBytes();
        }
    }

    /**
     * A proxy passes each write on, and loses some of the answers. Then the total is not less than the sure edits, and
     * not more than the sure and the unclear ones.
     */
    @Test
    static void server_sdk13_EditWithLostAnswers() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger sure = new AtomicInteger();
        AtomicInteger unclear = new AtomicInteger();
        try (RealServer server = new RealServer()) {
            String token = server.token("write");
            FakeServer.Handler handler = (request, out) -> {
                byte[] answer;
                try {
                    answer = pass(server.port, request);
                } catch (Exception e) {
                    return false;
                }
                if (!request.target().equals("/v1/write") || writes.incrementAndGet() % 4 != 0) {
                    OutputStream raw = FakeServer.raw(out);
                    raw.write(answer);
                    raw.flush();
                }
                return false;
            };
            try (FakeServer proxy = new FakeServer(handler); Client client = new Client(proxy.address(), token);
                    Client direct = new Client("http://127.0.0.1:" + server.port, token)) {
                direct.write(List.of(collection("counters", "n", "int"), Change.insert("counters", Map.of("n", 0))));
                together(4, () -> {
                    for (int i = 0; i < 20; i++) {
                        try {
                            editUntilSaved(client);
                            sure.incrementAndGet();
                        } catch (LobsterException.UnknownOutcome e) {
                            unclear.incrementAndGet();
                        }
                    }
                });
                long total = (Long) one(direct, "counters | select n");
                isTrue(total + " with " + sure + " sure and " + unclear + " unclear edits", total >= sure.get()
                        && total <= sure.get() + unclear.get() && sure.get() > 0 && unclear.get() > 0);
            }
        }
    }

    /** Each value goes back to the server as it came, and the server finds that it is the same. */
    @Test
    static void server_EditExactValues() throws Exception {
        List<Map<String, Object>> records = new ArrayList<>(List.of(Map.of()));
        for (double f : new double[] {0, -0.0, 0.1, 0.1 + 0.2, 1e21, 1e-7, 1e308, -1.5, 123456789012345680.0,
            9007199254740993.0, 0.9452706955539223, 0.19688968915087834, 1.7e308, Double.MAX_VALUE, -Double.MAX_VALUE,
            Double.MIN_VALUE, Double.MIN_NORMAL, 2.225073858507201e-308,
            // An earlier server changed the last digit of these.
            -1.275675301505122e+203, 6.357092755222453e+265, -3.624293268689899e+41, 6.204982911627782e+40,
            -7.482199990601611e+257, 2.0360972453020873e+228}) {
            records.add(Map.of("f", f));
        }
        for (String d : List.of("0", "-0.000000001", "99999999999999999999999999999.999999999", "24.50")) {
            records.add(Map.of("d", new BigDecimal(d)));
        }
        for (String m : List.of("0", "24.5", "-1234567890123.45")) {
            records.add(Map.of("m", new BigDecimal(m)));
        }
        for (String s : List.of("", " ", "a\"b\\c/<&>", "\u2028\u2029\u200b\u0000\u001f\u007f", "\u00e9", "e\u0301",
                "\ud83e\udd9e", "null", "0")) {
            records.add(Map.of("s", s));
        }
        records.add(Map.of("i", Long.MIN_VALUE, "b", false, "day", LocalDate.of(1, 1, 1), "at",
                Instant.parse("2026-12-24T04:33:42.123456Z"), "meet",
                new Appointment(LocalDateTime.of(2027, 10, 31, 2, 30), "Europe/Paris"), "who", 1));
        records.add(Map.of("i", Long.MAX_VALUE, "b", true, "day", LocalDate.of(9999, 12, 31), "at",
                Instant.parse("1900-01-01T00:00:00Z"), "meet",
                new Appointment(LocalDateTime.of(2027, 5, 3, 9, 0), "Asia/Kolkata")));
        List<String> fields = List.of("n", "i", "f", "d", "m", "b", "s", "day", "at", "meet", "who");
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            client.write(List.of(collection("people", "name", "string"), Change.insert("people", Map.of("name", "Ada")),
                    collection("all", "n", "int", "i", "int", "f", "float", "d", "decimal", "m", "money EUR",
                            "b", "bool", "s", "string", "day", "date", "at", "timestamp", "meet", "appointment",
                            "who", "link people")));
            for (Map<String, Object> values : records) {
                Map<String, Object> record = new HashMap<>(values);
                record.put("n", 0);
                long id = client.write(List.of(Change.insert("all", record))).insertedIds().get(0).orElseThrow();
                if (values.get("f") instanceof Double f) {
                    // equals of Double also compares the sign of 0.
                    equal("float", f, client.query("all | where id = $id | select f", Map.of("id", id))
                            .rows().get(0).get(0));
                }
                AtomicInteger runs = new AtomicInteger();
                client.edit("all", id, fields, old -> {
                    runs.incrementAndGet();
                    return addOne(old);
                });
                equal("runs for " + values, 1, runs.get());
            }
            equal("changed records", (long) records.size(), one(client, "all | agg sum(n)"));
        }
    }

    /**
     * Returns true when the server read the text as one name, and false when it refused a character of it. For a field
     * that does not exist, its error has the place of the name. A character that ends the name early gives another one.
     */
    private static boolean isOneName(Client client, String name) throws Exception {
        Query query = Edit.query("things", 1, List.of(name));
        while (true) {
            try {
                client.query(query);
            } catch (LobsterException.Busy e) {
                Thread.sleep(100);
                continue;
            } catch (LobsterException.Request e) {
                int start = query.text().length() - name.length();
                if (e.code().equals("unknown_name") && e.start() == start && e.end() == query.text().length()) {
                    return true;
                }
                isTrue(name + " is at " + e.start() + " to " + e.end() + ": " + e.serverMessage(),
                        e.serverMessage().startsWith("unexpected character") && e.start() >= start);
                return false;
            }
            throw new AssertionError(name + " was found");
        }
    }

    @Test
    static void server_sdk10_EditNames() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            client.write(List.of(collection("things", "n", "int"), Change.insert("things", Map.of("n", 1))));
            // Java knows these letters. The names are long, so there are not too many queries.
            StringBuilder name = new StringBuilder("a");
            int letters = 0;
            int others = 0;
            for (int c = 0x80; c <= Character.MAX_CODE_POINT; c++) {
                int type = Character.getType(c);
                if (Character.isLetter(c)) {
                    letters++;
                    name.appendCodePoint(c);
                    if (name.toString().getBytes(StandardCharsets.UTF_8).length + 4 > 100) {
                        isTrue(name + " is refused", isOneName(client, name.toString()));
                        name = new StringBuilder("a");
                    }
                } else if (Edit.isFieldName(Character.toString(c))
                        && (type != Character.UNASSIGNED && type != Character.PRIVATE_USE || c % 997 == 0)) {
                    // Marks, signs and characters that nobody sees, and some that Java does not know.
                    others++;
                    isOneName(client, "a" + Character.toString(c) + "b");
                    if (c % 10 == 0) {
                        isOneName(client, Character.toString(c));
                    }
                }
            }
            isTrue(letters + " letters and " + others + " others", letters > 100_000 && others > 5000);
            for (String lookAlike : List.of("n\uff0cid", "n\uff5ctake", "\uff04id", "n\u200b", "\u200bn", "\ufeffn",
                    "n\u202e", "n\u037e", "\u0578", "\uff4e", "\u043f")) {
                fails(REQUEST, lookAlike,
                        () -> client.edit("things", 1, List.of(lookAlike), EditServerTest::addOne));
            }
        }
    }

    private static final String WORDS = """
            id where select sort take skip group agg as of change changes and or not in contains starts_with true false
            null desc asc from limit top head first offset order orderby filter having project map fields aggregate
            summarize stats join count sum avg min max today now me old new on when every at is like between exists has
            lower upper round date year quarter month week weekday workdays add_months history insert update delete by
            with total position""";

    /**
     * Each word of the language is tried as a field and as a collection, if the server can have it. An accepted name
     * must read its own value, and a refused one must have a reason.
     */
    @Test
    static void server_sdk10_EditWordsAsNames() throws Exception {
        int accepted = 0;
        int refused = 0;
        int number = 0;
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            for (String word : WORDS.split("\\s+")) {
                String upper = word.toUpperCase(Locale.ROOT);
                for (String form : List.of(word, upper, upper.charAt(0) + word.substring(1))) {
                    for (List<String> names : List.of(List.of("c" + number++, form), List.of(form, "own"))) {
                        String name = names.get(0);
                        String field = names.get(1);
                        try {
                            client.write(List.of(collection(name, "a", "int", field, "int", "z", "int"),
                                    Change.insert(name, Map.of("a", 1, field, 2, "z", 3)),
                                    Change.insert(name, Map.of("a", 4, field, 5, "z", 6))));
                        } catch (LobsterException.Request e) {
                            continue;
                        }
                        if (Edit.isCollectionName(name) && Edit.isFieldName(field)) {
                            accepted++;
                            editWord(client, name, field);
                        } else {
                            refused++;
                            isTrue(names + " is refused without need", !works(client, name, field));
                        }
                    }
                }
            }
            // A server that does not accept the names that the client refuses leaves none to refuse.
            isTrue(accepted + " accepted", accepted > 300);
            System.out.println("words as names of an edit: " + accepted + " accepted, " + refused + " refused");
            // Names keep upper and lower case.
            client.write(List.of(collection("Things", "Total", "int", "total", "int"),
                    Change.insert("Things", Map.of("Total", 1, "total", 2))));
            client.edit("Things", 1, List.of("total", "Total"),
                    old -> Map.of("Total", old.getLong("Total") * 10 + old.getLong("total")));
            equal("Total", 12L, one(client, "Things | select Total"));
        }
    }

    private static void editWord(Client client, String name, String field) {
        client.edit(name, 2, List.of(field, "z"), old -> {
            equal(field + " of " + name, List.of(5L, 6L), List.of(old.getLong(field), old.getLong("z")));
            return Map.of(field, 15);
        });
        equal(field + " of " + name, List.of(List.of(1L, 1L, 2L, 3L), List.of(2L, 4L, 15L, 6L)),
                client.query(name).rows());
    }

    /** Sends the query that an edit would send, and tells if it finds the values of the second record. */
    private static boolean works(Client client, String name, String field) {
        try {
            var result = client.query(name + " | where id = $id | select id, " + field + ", z", Map.of("id", 2));
            return result.rows().equals(List.of(List.of(2L, 5L, 6L)))
                    && result.columns().equals(List.of("id", field, "z"));
        } catch (LobsterException.Request e) {
            return false;
        }
    }

    @Test
    static void server_EditRefusals() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            client.write(List.of(collection("counters", "n", "int", "scan", "file", "more", "json"),
                    Change.insert("counters", Map.of("n", 5)), Change.insert("counters", Map.of()),
                    Change.operation("set_computed", Map.of("collection", "counters", "computed",
                            List.of(Map.of("name", "double", "expression", "n * 2"))))));
            AtomicInteger runs = new AtomicInteger();
            interface Editor {
                void edit(String name, String code, long id, String... fields);
            }
            Editor editor = (name, code, id, fields) -> equal(name, code, fails(REQUEST, name,
                    () -> client.edit("counters", id, List.of(fields), old -> {
                        runs.incrementAndGet();
                        return addOne(old);
                    })).code());
            editor.edit("a missing record", "record_not_found", 9, "n");
            editor.edit("a missing field", "unknown_name", 1, "n", "nome");
            editor.edit("a file", "", 1, "n", "scan");
            editor.edit("json", "", 1, "n", "more");
            equal("runs", 0, runs.get());
            editor.edit("a computed field", "invalid_value", 1, "n", "double");
            editor.edit("null", "", 2, "n");
            equal("runs and total", List.of(2, 5L), List.of(runs.get(), one(client, "counters | agg sum(n)")));
            fails(RecordChanged.class, "delete",
                    () -> client.write(List.of(Change.delete("counters", 1).expecting(Map.of("n", 6)))));
            client.write(List.of(Change.delete("counters", 1).expecting(Map.of("n", 5))));
        }
    }

    /**
     * A program can give expected to an operation itself. An empty one would save without a comparison, so the client
     * refuses it.
     */
    @Test
    static void server_ExpectedOfAnOperation() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            client.write(List.of(collection("counters", "n", "int", "note", "string"),
                    Change.insert("counters", Map.of("n", 5))));
            Map<String, Object> members = new HashMap<>(
                    Map.of("collection", "counters", "id", 1, "record", Map.of("n", 6)));
            List<Change> none = List.of(Change.operation("update", members));
            for (Object expected : EditTest.noExpectedValues()) {
                members.put("expected", expected);
                List<Change> changes = List.of(Change.operation("update", members));
                fails(REQUEST, "expected " + expected, () -> client.write(changes));
                equal("saved with expected " + expected, 5L, one(client, "counters | agg sum(n)"));
            }
            members.put("expected", Map.of("n", 4));
            List<Change> other = List.of(Change.operation("update", members));
            fails(RecordChanged.class, "another value", () -> client.write(other));
            members.put("expected", new Json("{\"n\": null}"));
            List<Change> empty = List.of(Change.operation("update", members));
            fails(RecordChanged.class, "null for a value", () -> client.write(empty));
            Map<String, Object> note = new HashMap<>();
            note.put("note", null);
            members.put("expected", note);
            client.write(List.of(Change.operation("update", members)));
            members.put("expected", new Json("{\"note\": null}"));
            client.write(List.of(Change.operation("update", members)));
            client.write(none);
            equal("saved", 6L, one(client, "counters | agg sum(n)"));
        }
    }
}
