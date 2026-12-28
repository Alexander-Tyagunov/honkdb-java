package io.github.alexandertyagunov.honkdb;

import static io.github.alexandertyagunov.honkdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.honkdb.FakeServer.answer;
import static io.github.alexandertyagunov.honkdb.FakeServer.json;
import static io.github.alexandertyagunov.honkdb.FakeServer.write;
import static io.github.alexandertyagunov.honkdb.Tests.TOKEN;
import static io.github.alexandertyagunov.honkdb.Tests.VALUE;
import static io.github.alexandertyagunov.honkdb.Tests.equal;
import static io.github.alexandertyagunov.honkdb.Tests.fails;
import static io.github.alexandertyagunov.honkdb.Tests.isTrue;

import io.github.alexandertyagunov.honkdb.KeysServerTest.LosingProxy;
import io.github.alexandertyagunov.honkdb.KeysTest.KeyServer;
import io.github.alexandertyagunov.honkdb.Memory.NewNote;
import io.github.alexandertyagunov.honkdb.Memory.Note;
import io.github.alexandertyagunov.honkdb.Memory.RecallRequest;
import io.github.alexandertyagunov.honkdb.Memory.RecallStep;
import io.github.alexandertyagunov.honkdb.Memory.SavedNote;
import io.github.alexandertyagunov.honkdb.Memory.Vector;
import io.github.alexandertyagunov.honkdb.ServerTest.RealServer;
import io.github.alexandertyagunov.honkdb.Tests.Test;
import io.github.alexandertyagunov.honkdb.Types.Change;
import io.github.alexandertyagunov.honkdb.Types.Json;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

/** Notes that agents and people save for each other. */
final class MemoryTest {
    private static final Class<HonkException.Auth> AUTH = HonkException.Auth.class;
    private static final Class<HonkException.NoteExists> EXISTS = HonkException.NoteExists.class;
    private static final Class<HonkException.Protocol> PROTOCOL = HonkException.Protocol.class;
    private static final Class<HonkException.RecordChanged> CHANGED = HonkException.RecordChanged.class;
    private static final Class<HonkException.Request> REQUEST = HonkException.Request.class;
    private static final Class<HonkException.UnknownOutcome> UNKNOWN = HonkException.UnknownOutcome.class;
    private static final NewNote NOTE = new NewNote("a", "b");
    private static final Change REMEMBER = Change.remember(NOTE);
    private static final String ONE = "{\"id\":\"9007199254740993\",\"topic\":\"a\",\"text\":\"" + VALUE
            + "\",\"by\":\"b\",\"role\":\"write\",\"version\":2,\"created\":\"2026-12-25T18:00:00Z\","
            + "\"updated\":\"2026-12-25T18:00:01.5Z\"}";

    private MemoryTest() {}

    @Test
    static void requests() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> {
            got.set(request.target() + " " + request.text());
            String notes = request.text().contains("remember")
                    ? ",\"notes\":[{\"id\":\"1\",\"version\":1,\"changed\":true}]" : "";
            return write(out, json(request.target().equals("/v1/recall")
                    ? "{\"notes\":[],\"more\":0,\"from_others\":0}"
                    : "{\"committed\":true,\"inserted_ids\":[]" + notes + "}"));
        }); Client client = new Client(fake.address(), TOKEN)) {
            equal("the result", new SavedNote(OptionalLong.of(1), 1, true), client.remember(NOTE));
            isSent("remember", got, "/v1/write", "\"changes\":[{", "\"op\":\"remember\"", "\"topic\":\"a\"",
                    "\"text\":\"b\"");
            client.remember(NOTE.also("c").about("d").space("e").source("f").pinned(false)
                    .until(Instant.parse("2027-01-02T03:04:05Z")).replaces(3).links(4, 5).record(6).cites("orders/17")
                    .vector(new Vector("m", new float[] {0.1f, -2})), "g");
            isSent("all parts", got, "/v1/write", "\"changes\":[{", "\"op\":\"remember\"", "\"topic\":\"a\"",
                    "\"text\":\"b\"", "\"also\":\"c\"", "\"about\":\"d\"", "\"space\":\"e\"", "\"source\":\"f\"",
                    "\"pinned\":false", "\"until\":\"2027-01-02T03:04:05Z\"", "\"replaces\":3", "\"links\":[4,5]",
                    "\"record\":6", "\"cites\":[\"orders/17\"]",
                    "\"vector\":{", "\"model\":\"m\"", "\"values\":[0.1, -2.0]", "\"reason\":\"g\"");
            client.remember(NOTE.links());
            isTrue("no links", got.getAndSet(null).contains("\"links\":[]"));
            client.forget(7, 2, "g");
            isSent("forget", got, "/v1/write", "\"changes\":[{", "\"op\":\"forget\"", "\"id\":7", "\"version\":2",
                    "\"reason\":\"g\"");
            client.recall(new RecallRequest());
            equal("recall", "/v1/recall {}", got.getAndSet(null));
            client.recall(new RecallRequest().text("a").topic("b").about("c").space("d").pinned().fromOthers()
                    .limit(60).maxBytes(0).vector(new Vector("m", new float[] {1})).record(7).ids(1, 2).steps());
            isSent("all filters", got, "/v1/recall", "\"text\":\"a\"", "\"topic\":\"b\"", "\"about\":\"c\"",
                    "\"space\":\"d\"", "\"pinned\":true", "\"from_others\":true", "\"limit\":60", "\"max_bytes\":0",
                    "\"record\":7", "\"ids\":[1,2]", "\"steps\":true",
                    "\"vector\":{", "\"model\":\"m\"", "\"values\":[1.0]");

            // What a program has lost is refused, and not left out.
            RecallRequest recall = new RecallRequest();
            for (String text : Arrays.asList(null, "", " \t\n")) {
                for (Tests.Action action : List.<Tests.Action>of(() -> new NewNote(text, "b"),
                        () -> new NewNote("a", text), () -> NOTE.also(text), () -> NOTE.about(text),
                        () -> NOTE.space(text), () -> NOTE.source(text), () -> recall.text(text),
                        () -> recall.topic(text), () -> recall.about(text), () -> recall.space(text))) {
                    fails(REQUEST, "the text " + text, action);
                }
            }
            for (float[] values : Arrays.asList(null, new float[0], new float[] {Float.NaN},
                    new float[] {1, Float.NEGATIVE_INFINITY})) {
                fails(REQUEST, "a vector with " + Arrays.toString(values), () -> new Vector("m", values));
            }
            fails(REQUEST, "a model", () -> new Vector(" ", new float[] {1}));
            fails(REQUEST, "a model", () -> new Vector(null, new float[] {1}));
            fails(REQUEST, "vector", () -> NOTE.vector(null));
            fails(REQUEST, "vector", () -> recall.vector(null));
            fails(REQUEST, "links", () -> NOTE.links((long[]) null));
            fails(REQUEST, "links", () -> NOTE.links(4, 0));
            for (long id : new long[] {0, -1}) {
                fails(REQUEST, "record", () -> NOTE.record(id));
                fails(REQUEST, "record", () -> recall.record(id));
                fails(REQUEST, "ids", () -> recall.ids(1, id));
            }
            fails(REQUEST, "ids", () -> recall.ids());
            fails(REQUEST, "ids", () -> recall.ids((long[]) null));
            fails(REQUEST, "cites", () -> NOTE.cites((String[]) null));
            fails(REQUEST, "cites", () -> NOTE.cites("orders/17", " "));
            fails(REQUEST, "cites", () -> NOTE.cites("orders/17", null));
            fails(REQUEST, "until", () -> NOTE.until(null));
            fails(REQUEST, "limit", () -> recall.limit(-1));
            fails(REQUEST, "maxBytes", () -> recall.maxBytes(-1));
            fails(REQUEST, "forget", () -> client.forget(7, 0));
            for (long version : new long[] {0, -1}) {
                fails(REQUEST, "replaces", () -> NOTE.replaces(version));
                isRefused(client, Change.forget(7, version));
            }
            isRefused(client, Change.forget(0, 1));
            isRefused(client, Change.operation("forget", Map.of("id", 7)));
            for (Object version : Arrays.asList(null, "", "3", 0, true, 1.0, new Json("null"), new Json(" \"3\" "))) {
                isRefused(client, with("forget", Map.of("id", 7), "version", version));
                isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), "replaces", version));
            }
            for (String name : List.of("also", "about", "space", "source", "until")) {
                for (Object value : Arrays.asList(null, "", " ", new Json("null"), new Json(" \"\\u0020\" "))) {
                    isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), name, value));
                }
            }
            for (Object value : Arrays.asList(null, "", 0, -1, "01", "orders/17", true, 1.0, List.of(1), Map.of(),
                    new Json("null"))) {
                isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), "record", value));
            }
            for (Object value : Arrays.asList(null, "orders/17", List.of(1), Arrays.asList("a/1", null), List.of(" "),
                    Map.of(), new Json("null"), new Json("[\"\"]"))) {
                isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), "cites", value));
            }
            for (Object value : Arrays.asList(null, 4, "4", Arrays.asList(4, null), List.of(true), new Json("null"),
                    new Json("[4, 0]"))) {
                isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), "links", value));
            }
            for (Object value : Arrays.asList(null, "m", List.of(1), Map.of("model", "m"), Map.of("values", List.of(1)),
                    Map.of("model", "m", "values", List.of()), Map.of("model", "m", "values", List.of(Double.NaN)),
                    Map.of("model", "m", "values", List.of(BigDecimal.ONE)), new Json("null"),
                    new Json("{\"model\":\"m\",\"values\":[\"1\"]}"), new Json("{\"model\":\"m\"}"))) {
                isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), "vector", value));
            }
            for (Object value : Arrays.asList(null, new Json(" null "))) {
                isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), "pinned", value));
            }
            isRefused(client, with("remember", Map.of("topic", "a", "text", "b"), "reason", "c"));
            equal("a wrong request was sent", null, got.get());
        }
    }

    private static Change with(String operation, Map<String, Object> members, String name, Object value) {
        Map<String, Object> all = new HashMap<>(members);
        all.put(name, value);
        return Change.operation(operation, all);
    }

    private static void isRefused(Client client, Change change) {
        fails(REQUEST, "write with " + change.members, () -> client.write(List.of(change)));
        fails(REQUEST, "dry run with " + change.members, () -> client.dryRun(List.of(change)));
    }

    /** Looks for each part in the only request. With the brackets, the parts are the complete request. */
    private static void isSent(String name, AtomicReference<String> got, String target, String... parts) {
        String text = got.getAndSet(null);
        isTrue(name + ": " + text, text.startsWith(target + " {"));
        int length = 0;
        for (String part : parts) {
            isTrue(name + " has no " + part + ": " + text, text.contains(part));
            length += part.length();
        }
        String rest = text.substring(target.length() + 1).replaceAll("[{}\\[\\],]", "");
        equal(name + ", its length: " + text, String.join("", parts).replaceAll("[{}\\[\\],]", "").length(),
                rest.length());
        isTrue(name, length > 0);
    }

    @Test
    static void answers() throws Exception {
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(next.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            String full = ONE.substring(0, ONE.length() - 1) + ",\"also\":\"c\",\"about\":\"d\",\"space\":\"e\","
                    + "\"source\":\"f\",\"pinned\":true,\"until\":\"2027-01-01T00:00:00Z\","
                    + "\"links\":[\"5\",\"6\"],\"record\":\"8\",\"cites\":[\"orders/17\"],\"new\":[1]}";
            next.set("{\"notes\":[" + ONE + "," + full + "],\"more\":3,\"from_others\":4,\"new\":1}");
            var got = client.recall(new RecallRequest());
            Instant created = Instant.parse("2026-12-25T18:00:00Z");
            Instant updated = Instant.parse("2026-12-25T18:00:01.5Z");
            isTrue("the first note", got.notes().get(0).equals(new Note(9007199254740993L, "a", VALUE,
                    Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), false, Optional.empty(),
                    List.of(), OptionalLong.empty(), List.of(), "b", "write", 2, created, updated)));
            isTrue("the second note", got.notes().get(1).equals(new Note(9007199254740993L, "a", VALUE,
                    Optional.of("c"), Optional.of("d"), Optional.of("e"), Optional.of("f"), true,
                    Optional.of(Instant.parse("2027-01-01T00:00:00Z")), List.of(5L, 6L), OptionalLong.of(8),
                    List.of("orders/17"), "b", "write", 2,
                    created, updated)));
            equal("numbers", List.of(2, 3L, 4L), List.of(got.notes().size(), got.more(), got.fromOthers()));

            List<String> wrong = new ArrayList<>(List.of("{}", "{\"notes\":null,\"more\":0,\"from_others\":0}",
                    "{\"notes\":[],\"from_others\":0}", "{\"notes\":[],\"more\":0}",
                    "{\"notes\":[],\"more\":-1,\"from_others\":0}", "{\"notes\":[1],\"more\":0,\"from_others\":0}"));
            for (String[] part : new String[][] {{"\"9007199254740993\"", "\"0\""}, {"\"9007199254740993\"", "null"},
                    {"\"by\":\"b\",", ""}, {"\"by\":\"b\"", "\"by\":\"\""}, {"\"role\":\"write\",", ""},
                    {"\"version\":2,", ""}, {"\"version\":2", "\"version\":0"}, {"\"version\":2", "\"version\":\"2\""},
                    {"\"text\":\"" + VALUE + "\",", ""}, {"\"topic\":\"a\",", ""},
                    {"\"created\":\"2026-12-25T18:00:00Z\",", ""}, {"2026-12-25T18:00:00Z", "today"},
                    {"\"by\":\"b\"", "\"by\":\"b\",\"by\":\"c\""}, {"\"by\":\"b\"", "\"By\":\"b\""},
                    {"\"by\"", "\"links\":[\"0\"],\"by\""}, {"\"by\"", "\"links\":null,\"by\""},
                    {"\"by\"", "\"Links\":[],\"by\""},
                    {"\"by\"", "\"record\":\"0\",\"by\""}, {"\"by\"", "\"record\":7,\"by\""},
                    {"\"by\"", "\"record\":null,\"by\""}, {"\"by\"", "\"record\":\"orders/7\",\"by\""},
                    {"\"by\"", "\"cites\":null,\"by\""}, {"\"by\"", "\"cites\":\"a/1\",\"by\""},
                    {"\"by\"", "\"cites\":[1],\"by\""}}) {
                wrong.add("{\"notes\":[" + ONE.replace(part[0], part[1]) + "],\"more\":0,\"from_others\":0}");
            }
            for (int i = 0; i < wrong.size(); i++) {
                next.set(wrong.get(i));
                fails(PROTOCOL, "answer " + i, () -> client.recall(new RecallRequest()));
            }
        }
    }

    @Test
    static void steps() throws Exception {
        String start = "{\"record\":\"orders/17\",\"by\":\"start\"}";
        AtomicReference<String> next = new AtomicReference<>(start
                + ",{\"record\":\"customers/3\",\"by\":\"data\",\"from\":0}"
                + ",{\"note\":\"9007199254740993\",\"by\":\"words\",\"from\":1,\"score\":4.21}"
                + ",{\"note\":\"5\",\"by\":\"a later way\",\"score\":0,\"new\":1}");
        RecallRequest request = new RecallRequest().steps();
        try (FakeServer fake = new FakeServer((got, out) -> write(out, json(
                "{\"notes\":[],\"more\":0,\"from_others\":0" + next.get().transform(
                        steps -> steps.isEmpty() ? "" : ",\"steps\":[" + steps + "]") + "}")));
                Client client = new Client(fake.address(), TOKEN)) {
            OptionalInt nowhere = OptionalInt.empty();
            OptionalDouble noScore = OptionalDouble.empty();
            equal("steps", List.of(
                    new RecallStep(OptionalLong.empty(), Optional.of("orders/17"), "start", nowhere, noScore),
                    new RecallStep(OptionalLong.empty(), Optional.of("customers/3"), "data", OptionalInt.of(0),
                            noScore),
                    new RecallStep(OptionalLong.of(9007199254740993L), Optional.empty(), "words", OptionalInt.of(1),
                            OptionalDouble.of(4.21)),
                    new RecallStep(OptionalLong.of(5), Optional.empty(), "a later way", nowhere,
                            OptionalDouble.of(0))), client.recall(request).steps());
            // The server leaves out an empty list.
            next.set("");
            equal("no steps", List.of(), client.recall(request).steps());
            for (String step : List.of("null", "1", "{'by':'start'}", "{'record':'a/1'}",
                    "{'record':'a/1','note':'1','by':'x'}", "{'record':1,'by':'x'}", "{'record':'','by':'x'}",
                    "{'note':1,'by':'x'}", "{'note':'0','by':'x'}", "{'record':'a/1','by':null}",
                    "{'record':'a/1','by':'x','score':'1'}", "{'record':'a/1','by':'x','score':null}",
                    "{'record':'a/1','by':'x','score':1e999}",
                    // A program follows the steps back, so this must come to an end.
                    "{'record':'a/1','by':'x','from':1}", "{'record':'a/1','by':'x','from':2}",
                    "{'record':'a/1','by':'x','from':-1}", "{'record':'a/1','by':'x','from':'0'}",
                    "{'record':'a/1','by':'x','from':null}", "{'record':'a/1','by':'x','from':0.0}")) {
                next.set(start + "," + step.replace('\'', '"'));
                fails(PROTOCOL, step, () -> client.recall(request));
            }
        }
    }

    @Test
    static void server_NotesAboutARecord() throws Exception {
        try (RealServer server = new RealServer(true); Client admin = server.client("admin");
                Client writer = server.client("write")) {
            admin.write(List.of(Change.operation("create_memory", Map.of())));
            List<Object> row = writer.query("orders | sort id | take 1 | select id, customer").rows().get(0);
            long order = (Long) row.get(0);
            long customer = (Long) row.get(1);
            String place = "orders/" + order;
            long habit = writer.remember(new NewNote("habit", "Pays late.").about("customers").record(customer)
                    .cites(place)).id().orElseThrow();
            long general = writer.remember(new NewNote("habit", "Most pay on time.").about("customers"))
                    .id().orElseThrow();
            var found = writer.recall(new RecallRequest().about("orders").record(order).steps());
            Note note = found.notes().get(0);
            equal("the note", List.of(habit, OptionalLong.of(customer), List.of(place)),
                    List.of(note.id(), note.record(), note.cites()));
            var steps = found.steps();
            equal("the steps", List.of(place, OptionalInt.empty(), "customers/" + customer, OptionalInt.of(0),
                            OptionalLong.of(habit), OptionalInt.of(1)),
                    List.of(steps.get(0).record().orElseThrow(), steps.get(0).from(),
                            steps.get(1).record().orElseThrow(), steps.get(1).from(), steps.get(2).note(),
                            steps.get(2).from()));
            equal("ids", List.of(general), writer.recall(new RecallRequest().ids(general, 999)).notes().stream()
                    .map(Note::id).toList());
            equal("a record without a collection", "invalid_value", fails(REQUEST, "record",
                    () -> writer.recall(new RecallRequest().record(order))).code());
            equal("a missing record", "record_not_found", fails(REQUEST, "cites",
                    () -> writer.remember(NOTE.cites("orders/999999"))).code());
        }
    }

    /**
     * One write and the notes of its answer.
     *
     * @param saved the number of notes in the result, -1 for "not told" and -2 for an error
     * @param dry the same for a dry run
     */
    private record Row(String name, List<Change> changes, String notes, boolean isRepeated, int saved, int dry) {}

    @Test
    static void notesOfAWrite() throws Exception {
        String one = "{\"id\":\"5\",\"version\":2,\"changed\":false}";
        Change raw = Change.operation("remember", Map.of("topic", "a", "text", "b"));
        List<Change> note = List.of(REMEMBER);
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = FakeServer.withKeys((request, out) -> write(out, next.get()));
                Client client = fake.clientWithKeys()) {
            for (Row row : List.of(
                    new Row("insert", INSERT, "", false, 0, 0), new Row("insert, repeated", INSERT, "", true, 0, 0),
                    new Row("two", List.of(REMEMBER, INSERT.get(0), REMEMBER), one + "," + one, false, 2, 2),
                    new Row("repeated", note, "", true, -1, -2), new Row("raw", List.of(raw), "", true, -1, -2),
                    new Row("none", note, "", false, -2, -2),
                    new Row("one of two", List.of(REMEMBER, raw), one, false, -2, -2),
                    new Row("too many", note, one + "," + one, false, -2, -2),
                    new Row("without a note", INSERT, one, false, -2, -2),
                    new Row("the id 0", note, one.replace("5", "0"), false, -2, -2),
                    new Row("no id", note, one.replace("\"5\"", "null"), false, -2, 1),
                    new Row("no version", note, one.replace("\"version\":2,", ""), false, -2, -2),
                    new Row("no word about a change", note, one.replace(",\"changed\":false", ""), false, -2, -2))) {
                String notes = row.notes.isEmpty() ? "" : ",\"notes\":[" + row.notes + "]";
                next.set(answer(200, "application/json", row.isRepeated ? "Honk-Replayed: yes\r\n" : "",
                        "{\"committed\":true,\"inserted_ids\":[]" + notes + "}"));
                if (row.saved == -2) {
                    fails(UNKNOWN, row.name, () -> client.write(row.changes));
                } else {
                    equal(row.name, row.saved, client.write(row.changes).notes().map(List::size).orElse(-1));
                }
                next.set(json("{\"committed\":false,\"dry_run\":true,\"more\":0,\"records\":[]" + notes + "}"));
                if (row.dry == -2) {
                    fails(PROTOCOL, "dry run, " + row.name, () -> client.dryRun(row.changes));
                } else {
                    equal("dry run, " + row.name, row.dry,
                            client.dryRun(row.changes).notes().map(List::size).orElse(-1));
                }
            }
            // A note has no key, so its answer is never a repeated one.
            next.set(answer(200, "application/json", "Honk-Replayed: yes\r\n",
                    "{\"committed\":true,\"inserted_ids\":[]}"));
            fails(UNKNOWN, "an answer that says it is repeated", () -> client.remember(NOTE));
            next.set(answer(409, "application/json", "",
                    "{\"error\":{\"code\":\"note_exists\",\"message\":\"" + VALUE + "\"}}"));
            var exists = fails(EXISTS, "another text", () -> client.remember(new NewNote(VALUE, VALUE).about(VALUE)));
            isTrue(exists.getMessage(), exists.getMessage().contains("Read it with recall"));
        }
    }

    /** A note is sent one time and without a key. A forget is a normal write. */
    @Test
    static void sdk13_Keys() throws Exception {
        for (String step : List.of("lost", "not saved", "cut")) {
            try (KeyServer server = new KeyServer(KeysTest.WITH_KEYS, step); Client client = server.client()) {
                KeysTest.isOpen(step, () -> client.remember(NOTE));
                server.want(step, 0, 1, step.equals("not saved") ? 0 : 1);
                equal("the key of a note", "", server.writes.get(0).key());
            }
        }
        // The connection of an earlier call breaks.
        try (KeyServer server = new KeyServer(KeysTest.WITH_KEYS, "", "lost"); Client client = server.client()) {
            client.write(INSERT);
            KeysTest.isOpen("a connection that is used again", () -> client.remember(NOTE));
            server.want("a connection that is used again", 1, 2, 2);
        }
        try (KeyServer server = new KeyServer(KeysTest.WITH_KEYS, "lost"); Client client = server.client()) {
            client.forget(7, 2);
            server.want("forget", 2, 2, 1);
        }
    }

    private static List<Note> topic(Client client, String topic) {
        return client.recall(new RecallRequest().topic(topic)).notes();
    }

    @Test
    static void server_Memory() throws Exception {
        try (RealServer server = new RealServer(true, List.of("role", "worker", "read products"));
                Client admin = server.client("admin"); Client reader = server.client("read")) {
            String token = server.token("write");
            isTrue("info", reader.info().hasMemory());
            try (Client writer = new Client("http://127.0.0.1:" + server.port, token)) {
                equal("without a memory", "not_allowed", fails(AUTH, "without a memory",
                        () -> writer.remember(NOTE)).code());
                admin.write(List.of(Change.operation("create_memory", Map.of())));
                linksAndVectors(writer, reader);
                forgetVersions(writer, reader);
                losesAnswers(server, token, writer, reader);

                var dry = writer.dryRun(List.of(Change.remember(new NewNote("new", "text"))));
                equal("dry run", List.of(1, true, Map.of()), List.of(dry.notes().orElseThrow().size(),
                        dry.notes().orElseThrow().get(0).id().isEmpty(), dry.other()));
            }
            others(server, admin);
        }
    }

    private static void linksAndVectors(Client writer, Client reader) {
        long cats = writer.remember(new NewNote("cats", "They sleep.").vector(meaning(0.9f, 0.1f))).id().orElseThrow();
        writer.remember(new NewNote("cars", "They drive.").vector(meaning(0.1f, 0.9f)).links(cats));
        for (var question : Map.of("cats", meaning(1, 0), "cars", meaning(0, 1)).entrySet()) {
            List<Note> notes = reader.recall(new RecallRequest().vector(question.getValue())).notes();
            equal("the vector of " + question.getKey(), question.getKey(), notes.get(0).topic());
            equal("notes with a vector", 2, notes.size());
        }
        equal("links", List.of(cats), reader.recall(new RecallRequest().topic("cars")).notes().get(0).links());
        equal("a link to a missing note", "record_not_found",
                fails(REQUEST, "links", () -> writer.remember(NOTE.links(999))).code());
        equal("a vector without a direction", "invalid_value",
                fails(REQUEST, "vector", () -> reader.recall(new RecallRequest().vector(meaning(0, 0)))).code());
    }

    private static Vector meaning(float... values) {
        return new Vector("m", values);
    }

    private static void forgetVersions(Client writer, Client reader) {
        NewNote note = new NewNote("Refund_Rule", "14 days").about("products").space("user:42").also("money back")
                .source("Anna").pinned(true).until(Instant.now().plusSeconds(3600));
        SavedNote first = writer.remember(note);
        equal("the first note", List.of(1L, true), List.of(first.version(), first.changed()));
        equal("the same note", new SavedNote(first.id(), 1, false), writer.remember(note));
        NewNote other = new NewNote("refund rule", "30 days").about("products").space("user:42");
        equal("another text", "note_exists", fails(EXISTS, "another text", () -> writer.remember(other)).code());
        var got = reader.recall(
                new RecallRequest().text("Can I get my money back?").about("products").space("user:42"));
        Note read = got.notes().get(0);
        equal("the note", List.of(1, first.id().orElseThrow(), "refund rule", "14 days", "products", "user:42",
                        "money back", "Anna", true, true, false, "write", 1L),
                List.of(got.notes().size(), read.id(), read.topic(), read.text(), read.about().orElseThrow(),
                        read.space().orElseThrow(), read.also().orElseThrow(), read.source().orElseThrow(),
                        read.pinned(), read.until().isPresent(), read.by().isEmpty(), read.role(), read.version()));
        equal("a note of a space without its space", 0, topic(reader, "refund rule").size());
        equal("replace", 2L, writer.remember(other.replaces(read.version())).version());
        fails(CHANGED, "an old version", () -> writer.remember(
                new NewNote("refund rule", "60 days").about("products").space("user:42").replaces(1)));
        fails(CHANGED, "forget an old version", () -> writer.forget(read.id(), 1));
        writer.forget(read.id(), 2);
        equal("forget again", "record_not_found", fails(REQUEST, "forget again",
                () -> writer.forget(read.id(), 2)).code());
    }

    private static void losesAnswers(RealServer server, String token, Client writer, Client reader)
            throws Exception {
        try (LosingProxy proxy = new LosingProxy(server, n -> n > 1 ? 0 : -1);
                Client client = proxy.client(token, true)) {
            fails(UNKNOWN, "a lost answer", () -> client.remember(new NewNote("tone", "be polite")));
            equal("a lost answer: notes, writes", List.of(1, 1),
                    List.of(topic(reader, "tone").size(), proxy.writes.get()));
        }
        // In a write with a key, the answer is repeated without the notes.
        try (LosingProxy proxy = new LosingProxy(server, n -> n > 1 ? 0 : -1);
                Client client = proxy.client(token, true)) {
            var saved = client.write(List.of(Change.remember(new NewNote("vat", "19%")),
                    Change.remember(new NewNote("vat", "7%").space("books"))));
            equal("a repeated write", List.of(true, 2, true),
                    List.of(saved.replayed(), proxy.writes.get(), saved.notes().isEmpty()));
        }
        SavedNote old = writer.remember(new NewNote("old", "text"));
        try (LosingProxy proxy = new LosingProxy(server, n -> n > 1 ? 0 : -1);
                Client client = proxy.client(token, true)) {
            client.forget(old.id().orElseThrow(), old.version());
            equal("forget after a lost answer", List.of(2, 0),
                    List.of(proxy.writes.get(), topic(reader, "old").size()));
        }
    }

    /** A client with a role of the database. */
    private static void others(RealServer server, Client admin) throws Exception {
        try (Client worker = server.client("worker")) {
            equal("a role without the memory", "not_allowed",
                    fails(AUTH, "a role without the memory", () -> worker.remember(NOTE)).code());
            server.setRole("worker", "read products; write memories");
            worker.remember(new NewNote("vat for me", "0%"));
        }
        RecallRequest vat = new RecallRequest().text("vat");
        var own = admin.recall(vat);
        var all = admin.recall(vat.fromOthers());
        equal("notes and others", List.of(1, 1L, 2, 0L),
                List.of(own.notes().size(), own.fromOthers(), all.notes().size(), all.fromOthers()));
    }
}
