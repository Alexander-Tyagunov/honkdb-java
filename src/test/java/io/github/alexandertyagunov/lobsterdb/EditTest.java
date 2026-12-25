package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.LobsterException.RecordChanged;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Appointment;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.EditFunction;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/** Client.edit with a server that answers as a test needs it. */
final class EditTest {
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final String CHANGED = "{\"error\":{\"code\":\"record_changed\",\"message\":\"" + VALUE
            + "\",\"hint\":\"" + VALUE + "\",\"position\":1}}";

    private EditTest() {}

    /** Answers each read with one record, and each write with the next of its answers. The last one stays. */
    private static final class EditServer implements AutoCloseable {
        final List<String> reads = Collections.synchronizedList(new ArrayList<>());
        final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        private final List<String> writes;
        private final String result;
        private final FakeServer fake = new FakeServer(this::answers);

        EditServer(String columns, String types, String rows, String... writes) throws IOException {
            this.writes = List.of(writes);
            int count = rows.isEmpty() ? 0 : rows.split("],\\[", -1).length;
            result = json("{\"columns\":[" + columns + "],\"types\":[" + types + "],\"rows\":[" + rows
                    + "],\"stats\":{\"rows\":" + count + ",\"truncated\":false}}");
        }

        static EditServer stock(String... writes) throws IOException {
            return new EditServer("\"id\",\"stock\"", "\"int\",\"int\"", "[\"7\",\"5\"]", writes);
        }

        private boolean answers(FakeServer.Request request, OutputStream out) throws IOException {
            if (request.target().equals("/v1/query")) {
                reads.add(request.text());
                return write(out, result);
            }
            String step = writes.get(Math.min(bodies.size(), writes.size() - 1));
            bodies.add(request.text());
            String check = FakeServer.CHECK + ": " + request.header("lobster-request-check") + "\r\n";
            return switch (step) {
                case "saved" -> write(out, json("{\"committed\":true,\"inserted_ids\":[],\"change\":7}"));
                case "changed" -> write(out, answer(409, "application/json", "", CHANGED));
                case "changed without a version" -> write(out,
                        answer(409, "application/json", "", CHANGED).replace("Lobster-Api-Version: 1\r\n", ""));
                case "changed with a wrong check" -> write(FakeServer.raw(out),
                        answer(409, "application/json", CheckTest.other(check.substring(check.indexOf(' ') + 1)),
                                CHANGED));
                case "changed and cut" -> !write(out, answer(409, "application/json", "", CHANGED + " ".repeat(99))
                        .stripTrailing());
                case "failed" -> write(out, answer(500, "application/json", "", "{\"error\":{\"code\":\"internal\"}}"));
                case "later code" -> write(out,
                        answer(409, "application/json", "", "{\"error\":{\"code\":\"some_later_code\"}}"));
                default -> false;
            };
        }

        Client client() {
            return new Client(fake.address(), TOKEN);
        }

        @Override
        public void close() throws IOException {
            fake.close();
        }
    }

    /** The function of the guide. It counts how often it runs. */
    private static EditFunction<RuntimeException> sell(AtomicInteger runs) {
        return product -> {
            runs.incrementAndGet();
            return Map.of("stock", product.getLong("stock") - 1);
        };
    }

    private static void isChanged(RecordChanged error) {
        equal("record_changed", List.of("record_changed", 409, 1, "", ""), List.of(
                error.code(), error.status(), error.position(), error.serverMessage(), error.serverHint()));
    }

    @Test
    static void runs() throws Exception {
        for (int count = 0; count < 6; count++) {
            List<String> answers = new ArrayList<>(Collections.nCopies(count, "changed"));
            answers.add("saved");
            AtomicInteger runs = new AtomicInteger();
            try (EditServer server = EditServer.stock(answers.toArray(String[]::new));
                    Client client = server.client()) {
                if (count < 5) {
                    equal("change", 7L,
                            client.edit("products", 7, List.of("stock"), sell(runs), "sold").get().change());
                } else {
                    isChanged(fails(RecordChanged.class, "5 changes",
                            () -> client.edit("products", 7, List.of("stock"), sell(runs), "sold")));
                }
                int want = Math.min(count + 1, 5);
                equal("runs, reads and writes", List.of(want, want, want),
                        List.of(runs.get(), server.reads.size(), server.bodies.size()));
                equal("read", "{\"query\":\"products | where id = $id | select id, stock\",\"params\":{\"id\":7}}",
                        server.reads.get(0));
                for (String part : List.of("\"op\":\"update\"", "\"collection\":\"products\"", "\"id\":7",
                        "\"record\":{\"stock\":4}", "\"expected\":{\"stock\":\"5\"}", "\"reason\":\"sold\"")) {
                    isTrue(part + " in " + server.bodies.get(0), server.bodies.get(0).contains(part));
                }
            }
        }
    }

    @Test
    static void expecting() throws Exception {
        Map<String, Object> old = new HashMap<>();
        old.put("stock", 5);
        old.put("note", null);
        Change first = Change.update("products", 7, Map.of("stock", 4));
        try (EditServer server = EditServer.stock("changed"); Client client = server.client()) {
            for (Change change : List.of(first.expecting(old), Change.delete("products", 7).expecting(old))) {
                isChanged(fails(RecordChanged.class, "write", () -> client.write(List.of(change))));
                isChanged(fails(RecordChanged.class, "dry run", () -> client.dryRun(List.of(change))));
            }
            for (String body : server.bodies) {
                isTrue(body, body.contains("\"stock\":5") && body.contains("\"note\":null"));
            }
            fails(RecordChanged.class, "without", () -> client.write(List.of(first)));
            isTrue("the first change is different", !server.bodies.get(4).contains("expected"));
            fails(REQUEST, "no values", () -> first.expecting(Map.of()));
            fails(REQUEST, "insert", () -> Change.insert("products", old).expecting(old));
            fails(REQUEST, "undo", () -> Change.undo(3).expecting(old));
            equal("writes", 5, server.bodies.size());
        }
    }

    /** Values of expected that compare nothing. */
    static List<Object> noExpectedValues() {
        List<Object> all = new ArrayList<>(List.of(Map.of(), new HashMap<>(), new Json("null"), new Json(" null\n"),
                new Json("{}"), new Json(" {\t} ")));
        all.add(null);
        return all;
    }

    @Test
    static void expectedOfAnOperation() throws Exception {
        try (EditServer server = EditServer.stock("saved"); Client client = server.client()) {
            for (String operation : List.of("update", "delete")) {
                for (Object expected : noExpectedValues()) {
                    Map<String, Object> members = new HashMap<>(Map.of("collection", "products", "id", 7));
                    members.put("expected", expected);
                    List<Change> changes = List.of(Change.operation(operation, members));
                    String name = operation + " " + expected;
                    LobsterException error = fails(REQUEST, name, () -> client.write(changes));
                    isTrue(name + ": " + error, error.getMessage().contains("expected needs at least one value"));
                    fails(REQUEST, name, () -> client.dryRun(changes));
                }
            }
            fails(REQUEST, "null", () -> Change.delete("products", 7).expecting(null));
            equal("writes", 0, server.bodies.size());
        }
    }

    /** Without a clear answer to a write, the function never runs again, also when a later one would be clear. */
    @Test
    static void sdk13_UnclearAnswers() throws Exception {
        for (String step : List.of("lost", "failed", "later code", "changed without a version",
                "changed with a wrong check", "changed and cut")) {
            for (int before : new int[] {0, 1, 4}) {
                List<String> answers = new ArrayList<>(Collections.nCopies(before, "changed"));
                answers.addAll(List.of(step, "changed", "saved"));
                AtomicInteger runs = new AtomicInteger();
                try (EditServer server = EditServer.stock(answers.toArray(String[]::new));
                        Client client = server.client()) {
                    var error = fails(LobsterException.UnknownOutcome.class, step,
                            () -> client.edit("products", 7, List.of("stock"), sell(runs)));
                    isTrue(error.getMessage(), !error.getMessage().contains("nothing was saved"));
                    equal(step + ": runs and writes", List.of(before + 1, before + 1),
                            List.of(runs.get(), server.bodies.size()));
                }
            }
        }
    }

    /** The bytes of each old value go back as they came. Some forms are valid JSON that no writer makes. */
    @Test
    static void exactValues() throws Exception {
        String[][] values = {{"decimal", "\"24.500\""}, {"decimal", "\"-0.00\""}, {"float", "1.50"}, {"float", "-0"},
            {"float", "1E+2"}, {"float", "0.1000000000000000055"}, {"float", "5e-324"},
            {"int", "\"-9223372036854775808\""}, {"link customers", "\"981\""},
            {"string", "\"a<b>&\\u00e9\\/\\u003c\\u2028\u2028\u00e9\ud83e\udd9e\""}, {"string", "\"\""},
            {"choice", "\"open\""}, {"bool", "false"}, {"date", "\"2026-12-24\""},
            {"timestamp", "\"2026-12-24T04:33:42.123456Z\""},
            {"appointment", "\"2027-05-03T09:00:00[Europe/Paris]\""}, {"string", "null"}, {"float", "null"},
            {"money EUR", "null"}, {"int", "null"}, {"money EUR", "\"24.50\""}};
        List<String> names = new ArrayList<>();
        StringBuilder columns = new StringBuilder("\"id\"");
        StringBuilder types = new StringBuilder("\"int\"");
        for (int i = 0; i < values.length; i++) {
            names.add("f" + i);
            columns.append(",\"f").append(i).append('"');
            types.append(",\"").append(values[i][0]).append('"');
        }
        for (String space : List.of("", " ", "\n\t")) {
            StringBuilder row = new StringBuilder("[\"1\"");
            for (String[] value : values) {
                row.append(space).append(',').append(space).append(value[1]);
            }
            // A char of an answer is one byte.
            String bytes = new String(row.append(space).append(']').toString().getBytes(StandardCharsets.UTF_8),
                    StandardCharsets.ISO_8859_1);
            try (EditServer server = new EditServer(columns.toString(), types.toString(), bytes, "saved");
                    Client client = server.client()) {
                client.edit("all", 1, names, record -> Map.of("f0", BigDecimal.ZERO));
                StringBuilder want = new StringBuilder("\"expected\":{");
                for (int i = 0; i < values.length; i++) {
                    want.append(i == 0 ? "" : ",").append("\"f").append(i).append("\":").append(values[i][1]);
                }
                isTrue(server.bodies.get(0), server.bodies.get(0).contains(want.append('}')));
            }
        }
    }

    @Test
    static void errorsOfTheFunction() throws Exception {
        RecordChanged inner = new RecordChanged(LobsterException.Facts.of("write"), "");
        try (EditServer server = EditServer.stock("saved"); Client client = server.client()) {
            for (Throwable own : List.of(new IOException("mine"), new IllegalStateException("mine"), inner,
                    new AssertionError("mine"))) {
                AtomicInteger runs = new AtomicInteger();
                try {
                    client.edit("products", 7, List.of("stock"), record -> {
                        runs.incrementAndGet();
                        if (own instanceof Error error) {
                            throw error;
                        }
                        throw (Exception) own;
                    });
                    throw new IllegalArgumentException("there was no error");
                } catch (Throwable e) {
                    isTrue("the same error, not " + e, e == own && runs.get() == 1);
                }
            }
            for (String name : List.of("other", "id", "Stock", "")) {
                fails(REQUEST, "the name " + name,
                        () -> client.edit("products", 7, List.of("stock"), record -> Map.of(name, 1)));
            }
            // The types of Java cannot refuse this earlier. The client does not wait for it, and sends nothing.
            fails(REQUEST, "a result that comes later", () -> client.edit("products", 7, List.of("stock"),
                    record -> Map.of("stock", CompletableFuture.completedFuture(1))));
            equal("empty", Optional.empty(), client.edit("products", 7, List.of("stock"), record -> Map.of()));
            equal("null", Optional.empty(), client.edit("products", 7, List.of("stock"), record -> null));
            equal("writes", 0, server.bodies.size());
        }
    }

    @Test
    static void sdk10_NamesOfAnEdit() throws Exception {
        List<String> attacks = List.of("", " ", "a b", "a,b", "a, id", "a.b", "a|b", "stock | take 1", "a;", "a#b",
                "a\nb", "a\u0000", "$id", "a$", "a-b", "-a", "count()", "a(b)", "a=b", "a = b", "1a", "9", "'a'",
                "\"a\"", "a\"", "a\\", "a\u00a0b", "a\u2028", "\u3000a", "a\u0085", "\ud83e", "a\udd9e", "a--",
                "/*a*/", "a//", "a\tb", "\u007f", "customer.name", "a".repeat(101), "\u00e9".repeat(51));
        EditFunction<RuntimeException> never = record -> {
            throw new AssertionError("the function ran");
        };
        try (EditServer server = EditServer.stock("saved"); Client client = server.client()) {
            for (String name : attacks) {
                fails(REQUEST, "collection " + name, () -> client.edit(name, 1, List.of("stock"), never));
                fails(REQUEST, "field " + name, () -> client.edit("products", 1, List.of(name), never));
                fails(REQUEST, "second " + name, () -> client.edit("products", 1, List.of("stock", name), never));
            }
            for (String name : List.of("select", "From", "SELECT")) {
                fails(REQUEST, name, () -> client.edit(name, 1, List.of("stock"), never));
            }
            for (String name : List.of("id", "true", "True", "FALSE", "Null", "nOt", "NOT")) {
                fails(REQUEST, name, () -> client.edit("products", 1, List.of(name), never));
            }
            fails(REQUEST, "no field", () -> client.edit("products", 1, List.of(), never));
            fails(REQUEST, "twice", () -> client.edit("products", 1, List.of("a", "b", "a"), never));
            fails(REQUEST, "id 0", () -> client.edit("products", 0, List.of("a"), never));
            fails(REQUEST, "id -1", () -> client.edit("products", -1, List.of("a"), never));
            fails(REQUEST, "no collection", () -> client.edit(null, 1, List.of("a"), never));
            fails(REQUEST, "no function", () -> client.edit("products", 1, List.of("a"), null));
            equal("requests", 0, server.reads.size() + server.bodies.size());
        }
        for (String name : List.of("stock", "_", "_1", "from", "ID", "And", "In", "desc", "gr\u00f6\u00dfe",
                "\u540d\u524d", "a\u00b2", "\u2167", "trueish", "fal\u017fe", "a".repeat(100))) {
            isTrue(name + " is refused", Edit.isFieldName(name));
        }
    }

    @Test
    static void answersThatDoNotFit() throws Exception {
        String names = "\"id\",\"stock\",\"name\"";
        String types = "\"int\",\"int\",\"string\"";
        String row = "[\"7\",\"1\",\"a\"]";
        record Case(String name, String columns, String types, String rows, Class<? extends LobsterException> kind,
                String code) {}
        for (Case one : List.of(new Case("another id", names, types, "[\"8\",\"1\",\"a\"]", PROTOCOL, ""),
                new Case("no id", names, types, "[null,\"1\",\"a\"]", PROTOCOL, ""),
                new Case("no record", names, types, "", REQUEST, "record_not_found"),
                new Case("two records", names, types, row + "," + row, PROTOCOL, ""),
                new Case("other columns", names.replace("name", "nome"), types, row, PROTOCOL, ""),
                new Case("other order", "\"id\",\"name\",\"stock\"", types, row, PROTOCOL, ""),
                new Case("a column less", "\"id\",\"stock\"", "\"int\",\"int\"", "[\"7\",\"1\"]", PROTOCOL, ""),
                new Case("a link to 0", names, "\"int\",\"link people\",\"string\"", "[\"7\",\"0\",\"a\"]",
                        PROTOCOL, ""),
                new Case("a file", names, "\"int\",\"int\",\"file\"", "[\"7\",\"1\",null]", REQUEST, ""),
                new Case("json", names, "\"int\",\"int\",\"json\"", row, REQUEST, ""),
                new Case("an unknown type", names, "\"int\",\"int\",\"vector 3\"", "[\"7\",\"1\",[1]]", REQUEST, ""),
                new Case("no type", names, "\"int\",\"int\",\"\"", "[\"7\",\"1\",null]", REQUEST, ""))) {
            try (EditServer server = new EditServer(one.columns, one.types, one.rows, "saved");
                    Client client = server.client()) {
                AtomicInteger runs = new AtomicInteger();
                var error = fails(one.kind, one.name,
                        () -> client.edit("products", 7, List.of("stock", "name"), sell(runs)));
                equal(one.name, one.code + " 0 0 0", error.code() + " " + error.status() + " " + runs.get() + " "
                        + server.bodies.size());
            }
        }
    }

    @Test
    static void sizeOfAnEdit() throws Exception {
        String large = "[\"1\",\"" + "a".repeat(4 << 20) + "\",\"1\"]";
        try (EditServer server = new EditServer("\"id\",\"a\",\"b\"", "\"int\",\"string\",\"int\"", large, "saved");
                Client client = server.client()) {
            fails(REQUEST, "a large old value",
                    () -> client.edit("notes", 1, List.of("a", "b"), record -> Map.of("b", 2)));
            equal("writes", 0, server.bodies.size());
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    static void sdk12_TimeOfAnEdit() throws Exception {
        BiFunction<String, LobsterException, Boolean> isTold = (name, error) -> {
            isTrue(name + ": " + error.getMessage(), error.getMessage().contains("nothing was saved"));
            return true;
        };
        // The limit is for all runs.
        try (EditServer server = EditServer.stock("changed", "saved"); Client client =
                Client.builder(server.fake.address(), TOKEN).timeout(Duration.ofMillis(600)).build()) {
            AtomicInteger runs = new AtomicInteger();
            isTold.apply("slow", fails(LobsterException.Timeout.class, "slow",
                    () -> client.edit("products", 7, List.of("stock"), record -> {
                        if (runs.incrementAndGet() == 2) {
                            sleep(700);
                        }
                        return Map.of("stock", 1);
                    })));
            equal("runs and writes", List.of(2, 1), List.of(runs.get(), server.bodies.size()));
        }
        try (EditServer server = EditServer.stock("saved"); Client client = server.client()) {
            for (boolean isBefore : new boolean[] {false, true}) {
                if (isBefore) {
                    Thread.currentThread().interrupt();
                }
                isTold.apply("interrupted", fails(LobsterException.Timeout.class, "interrupted",
                        () -> client.edit("products", 7, List.of("stock"), record -> {
                            Thread.currentThread().interrupt();
                            return Map.of("stock", 1);
                        })));
                isTrue("the thread stays interrupted", Thread.interrupted());
            }
            equal("writes", 0, server.bodies.size());
        }
        // The time ends after record_changed, before there is a second write. No answer comes to the second read.
        try (EditServer server = EditServer.stock("changed", "saved");
                FakeServer held = new FakeServer((request, out) -> {
                    if (request.target().equals("/v1/query") && server.reads.size() == 1) {
                        sleep(1500);
                        return false;
                    }
                    return server.answers(request, out);
                });
                Client client = Client.builder(held.address(), TOKEN).timeout(Duration.ofMillis(600)).build()) {
            AtomicInteger runs = new AtomicInteger();
            isTold.apply("the time ends after a change", fails(LobsterException.Timeout.class, "after a change",
                    () -> client.edit("products", 7, List.of("stock"), sell(runs))));
            equal("runs and writes", List.of(1, 1), List.of(runs.get(), server.bodies.size()));
        }
        try (FakeServer fake = new FakeServer((request, out) -> false);
                Client client = new Client(fake.address(), TOKEN)) {
            isTold.apply("a lost read", fails(LobsterException.Connection.class, "a lost read",
                    () -> client.edit("products", 7, List.of("stock"), sell(new AtomicInteger()))));
        }
    }

    @Test
    static void recordView() {
        Map<String, Object> values = Map.of("int", 1L, "link", 2L, "float", 1.5, "decimal", BigDecimal.ONE, "money",
                BigDecimal.TEN, "bool", true, "string", "a", "choice", "b", "date", LocalDate.MIN);
        Map<String, Object> all = new HashMap<>(values);
        all.put("timestamp", Instant.EPOCH);
        all.put("appointment", new Appointment(LocalDateTime.MIN, "x"));
        Map<String, BiFunction<RecordView, String, Object>> getters = Map.of("int", RecordView::getLong,
                "link", RecordView::getLink, "float", RecordView::getDouble, "decimal", RecordView::getDecimal,
                "bool", RecordView::getBoolean, "string", RecordView::getString, "date", RecordView::getDate,
                "timestamp", RecordView::getInstant, "appointment", RecordView::getAppointment);
        Map<String, String> same = Map.of("money", "decimal", "choice", "string");
        all.forEach((kind, value) -> {
            RecordView view = new RecordView(Map.of("a", new RecordView.Value(kind, value)));
            RecordView empty = new RecordView(Map.of("a", new RecordView.Value(kind, null)));
            isTrue("null of " + kind, empty.isNull("a") && !view.isNull("a"));
            getters.forEach((name, get) -> {
                if (name.equals(same.getOrDefault(kind, kind))) {
                    equal(name, value, get.apply(view, "a"));
                } else {
                    fails(REQUEST, name + " of " + kind, () -> get.apply(view, "a"));
                }
                fails(REQUEST, "null", () -> get.apply(empty, "a"));
                fails(REQUEST, "another name", () -> get.apply(view, "b"));
            });
            fails(REQUEST, "another name", () -> view.isNull("b"));
        });
    }
}
