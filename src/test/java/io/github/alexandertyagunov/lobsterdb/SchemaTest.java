package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.ID;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;
import static io.github.alexandertyagunov.lobsterdb.Tests.noMarks;

import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.AddedField;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.RoleAccess;
import io.github.alexandertyagunov.lobsterdb.Types.SecondLink;
import io.github.alexandertyagunov.lobsterdb.Types.ServerInfo;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** New fields in a collection that exists, and what the server tells about itself. */
final class SchemaTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;
    private static final String DRY = "{\"committed\":false,\"dry_run\":true,\"more\":0,\"records\":[]";
    private static final String SAVED = "{\"committed\":true,\"inserted_ids\":[\"1\"]";
    private static final String FIELD = "{\"collection\":\"a\",\"field\":\"b\",\"filled\":2";
    private static final String LINK =
            "{\"collection\":\"a\",\"field\":\"b\",\"target\":\"c\",\"use\":\"has(a.b)\"}";

    private SchemaTest() {}

    private static Change addNote() {
        return Change.addFields("notes", List.of(Map.of("name", "note")));
    }

    /** The members of a change can come in each order, because Map.of has none. */
    private static String sorted(String request) {
        char[] chars = request.toCharArray();
        Arrays.sort(chars);
        return new String(chars);
    }

    @Test
    static void requestsOfAddFields() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> {
            got.set(request.text());
            return write(out, json(FakeServer.SAVED));
        }); Client client = new Client(fake.address(), TOKEN)) {
            String fields = "\"collection\":\"notes\",\"fields\":[{\"name\":\"note\"}]";
            Map<String, Change> good = Map.of(
                    "", addNote(),
                    ",\"fill\":{\"note\":\"a\"}", addNote().filling(Map.of("note", "a")),
                    ",\"roles_can_use\":true", addNote().rolesCanUse(true),
                    ",\"roles_can_use\":false,\"fill\":{\"note\":\"a\"}",
                    addNote().rolesCanUse(false).filling(Map.of("note", "a")));
            for (Map.Entry<String, Change> row : good.entrySet()) {
                client.write(List.of(row.getValue()));
                equal("sent " + got.get(),
                        sorted("{\"changes\":[{\"op\":\"add_fields\"," + fields + row.getKey() + "}]}"),
                        sorted(got.get()));
            }
            // A null deeper in a value of a program is for the server to decide.
            client.write(List.of(addNote().filling(Map.of("note", Collections.singletonMap("a", null)))));
            isTrue("deeper null", got.getAndSet(null).contains("\"fill\":{\"note\":{\"a\":null}}"));

            Map<String, Object> hasNull = Collections.singletonMap("note", null);
            fails(REQUEST, "no fill", () -> addNote().filling(null));
            fails(REQUEST, "empty fill", () -> addNote().filling(Map.of()));
            fails(REQUEST, "null", () -> addNote().filling(hasNull));
            fails(REQUEST, "null as JSON", () -> addNote().filling(Map.of("note", new Json(" null "))));
            for (Object fill : Arrays.asList(null, Map.of(), hasNull, new Json("null"), new Json(" { } "),
                    new Json("{\"a\":1,\"b\": null}"))) {
                Map<String, Object> members = new HashMap<>(Map.of("collection", "a", "fields", List.of()));
                members.put("fill", fill);
                Change change = Change.operation("add_fields", members);
                fails(REQUEST, "operation with " + fill, () -> client.write(List.of(change)));
                fails(REQUEST, "dry run with " + fill, () -> client.dryRun(List.of(change)));
            }
            Change delete = Change.delete("a", 1);
            fails(REQUEST, "fill of a delete", () -> delete.filling(Map.of("a", 1)));
            fails(REQUEST, "roles of a delete", () -> delete.rolesCanUse(true));
            equal("a wrong change was sent", null, got.get());
        }
    }

    /** Looks at the bytes after a dry run, after a refusal and with write keys. */
    @Test
    static void nobodyDecidesForThePerson() throws Exception {
        Queue<String> sent = new ConcurrentLinkedQueue<>();
        AtomicInteger writes = new AtomicInteger();
        FakeServer.Handler handler = (request, out) -> {
            sent.add(request.text());
            if (request.target().equals("/v1/info")) {
                return write(out, json("{\"version\":\"1\",\"idempotency\":{\"seconds\":3600}}"));
            } else if (request.text().contains("dry_run")) {
                return write(out, json(DRY + ",\"added_fields\":[" + FIELD
                        + ",\"visible_to_roles\":true,\"writable_by_roles\":true}]}"));
            } else if (writes.incrementAndGet() == 1) {
                return false;
            }
            return write(out, answer(409, "application/json", "",
                    "{\"error\":{\"code\":\"roles_can_use\",\"message\":\"" + VALUE + "\",\"hint\":\"" + TOKEN
                            + "\",\"position\":1}}"));
        };
        try (FakeServer fake = FakeServer.withInfo(handler);
                Client client = Client.builder(fake.address(), TOKEN).writeKeys(true).build()) {
            List<Change> changes = List.of(addNote());
            isTrue("roles", client.dryRun(changes).addedFields().orElseThrow().get(0).visibleToRoles().any()
                    .orElseThrow());
            fails(UNKNOWN, "after a lost answer", () -> client.write(changes));
            var error = fails(LobsterException.RolesCanUse.class, "refused", () -> client.write(changes));
            // The text of the error is that of the client. The text of the server is only in its own methods.
            equal("the text of the server", List.of(VALUE, TOKEN), List.of(error.serverMessage(), error.serverHint()));
            equal("the error", "write: status 409: roles_can_use: roles of the database would see or write the new "
                    + "field. A person decides if they can", error.getMessage());
            isTrue("it is a request error", LobsterException.Request.class.isInstance(error));
            equal("position", 1, error.position());
            equal("writes", 3, writes.get());
            isTrue("the client decided", sent.stream().noneMatch(text -> text.contains("roles_can_use")));
        }
    }

    @Test
    static void answersAboutNewFields() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(body.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            Map<String, RoleAccess> table = Map.of(
                    "", new RoleAccess(Optional.empty(), Optional.empty()),
                    "true", new RoleAccess(Optional.of(true), Optional.empty()),
                    "false", new RoleAccess(Optional.of(false), Optional.empty()),
                    "[]", new RoleAccess(Optional.of(false), Optional.of(List.of())),
                    "[\"r\",\"s\"]", new RoleAccess(Optional.of(true), Optional.of(List.of("r", "s"))));
            for (Map.Entry<String, RoleAccess> row : table.entrySet()) {
                body.set(DRY + ",\"added_fields\":[" + FIELD
                        + (row.getKey().isEmpty() ? "" : ",\"visible_to_roles\":" + row.getKey()) + "}]}");
                equal("roles " + row.getKey(),
                        List.of(new AddedField("a", "b", 2, row.getValue(), RoleAccess.NOT_TOLD)),
                        client.dryRun(INSERT).addedFields().orElseThrow());
            }
            isTrue("not told", RoleAccess.NOT_TOLD.toString().contains("not told"));
            body.set(DRY + ",\"second_links\":[" + LINK + "]}");
            equal("second links", Optional.of(List.of(new SecondLink("a", "b", "c", "has(a.b)"))),
                    client.dryRun(INSERT).secondLinks());
            for (String wrong : List.of("\"added_fields\":null", "\"added_fields\":{}", "\"added_fields\":[null]",
                    "\"added_fields\":[{}]", "\"added_fields\":[{\"collection\":\"a\",\"field\":\"b\"}]",
                    "\"added_fields\":[{\"collection\":\"a\",\"field\":\"b\",\"filled\":-1}]",
                    "\"added_fields\":[{\"collection\":\"a\",\"field\":\"b\",\"filled\":\"1\"}]",
                    "\"added_fields\":[{\"field\":\"b\",\"filled\":1}]",
                    "\"added_fields\":[" + FIELD + ",\"visible_to_roles\":null}]",
                    "\"added_fields\":[" + FIELD + ",\"visible_to_roles\":\"r\"}]",
                    "\"added_fields\":[" + FIELD + ",\"visible_to_roles\":[1]}]",
                    "\"added_fields\":[" + FIELD + ",\"writable_by_roles\":0}]",
                    "\"second_links\":null", "\"second_links\":[1]",
                    "\"second_links\":[{\"collection\":\"a\",\"field\":\"b\",\"target\":\"c\"}]")) {
                for (List<Change> changes : List.of(INSERT, List.of(addNote()))) {
                    body.set(DRY + "," + wrong + "}");
                    fails(PROTOCOL, wrong, () -> client.dryRun(changes));
                    body.set(SAVED + "," + wrong + "}");
                    fails(UNKNOWN, wrong, () -> client.write(changes));
                }
            }
        }
    }

    /** One request, and the number of new fields and of second links in its result. -1 is for "not told". */
    private record Row(String name, List<Change> changes, String members, int fields, int links) {}

    private static int size(Optional<? extends List<?>> list) {
        return list.isPresent() ? list.get().size() : -1;
    }

    /** After an add_fields, an answer without added_fields tells nothing about the new fields. */
    @Test
    static void listsThatAreNotTold() throws Exception {
        String added = ",\"added_fields\":[" + FIELD + "}]";
        String warned = ",\"second_links\":[" + LINK + "]";
        List<Change> note = List.of(addNote());
        List<Change> raw = List.of(Change.operation("add_fields", Map.of("collection", "a", "fields", List.of())));
        List<Row> rows = List.of(
                new Row("insert", INSERT, "", 0, 0),
                new Row("insert, both lists", INSERT, added + warned, 1, 1),
                new Row("add_fields", note, "", -1, -1),
                new Row("raw add_fields", raw, "", -1, -1),
                new Row("add_fields after another change", List.of(INSERT.get(0), addNote()), "", -1, -1),
                new Row("add_fields, only a second link", note, warned, -1, -1),
                new Row("add_fields, no second link", note, added, 1, 0),
                new Row("add_fields, both lists", note, added + warned, 1, 1));
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = FakeServer.withKeys((request, out) -> write(out, next.get()));
                Client client = fake.clientWithKeys()) {
            for (Row row : rows) {
                List<Integer> want = List.of(row.fields, row.links);
                next.set(json(DRY + row.members + "}"));
                var dry = client.dryRun(row.changes);
                equal("dry run, " + row.name, want, List.of(size(dry.addedFields()), size(dry.secondLinks())));
                for (boolean isRepeated : new boolean[] {false, true}) {
                    next.set(answer(200, "application/json", isRepeated ? "Lobster-Replayed: yes\r\n" : "",
                            SAVED + row.members + "}"));
                    var saved = client.write(row.changes);
                    equal("write, " + row.name + ", repeated: " + isRepeated, want,
                            List.of(size(saved.addedFields()), size(saved.secondLinks())));
                    equal("replayed", isRepeated, saved.replayed());
                }
            }
        }
    }

    /** Members of a later server. */
    @Test
    static void otherMembers() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(body.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            String all = "\"types\":{},\"triggers\":[],\"added_fields\":[],\"second_links\":[],"
                    + "\"new\":{\"a\":[1.50,null]},\"n\\u0065w2\":\"" + VALUE + "\",\"new3\":null}";
            Map<String, Json> want = Map.of("new", new Json("{\"a\":[1.50,null]}"),
                    "new2", new Json("\"" + VALUE + "\""), "new3", new Json("null"));
            body.set("{\"committed\":true,\"inserted_ids\":[\"1\"],\"change\":1,\"defaults\":[],"
                    + "\"defaults_complete\":true," + all);
            var saved = client.write(INSERT);
            isTrue("write", want.equals(saved.other()));
            noMarks("write", saved);
            isTrue("the map shows a value", !saved.other().toString().contains(VALUE));
            body.set(DRY + "," + all);
            var dry = client.dryRun(INSERT);
            isTrue("dry run", want.equals(dry.other()));
            noMarks("dry run", dry);
            body.set(FakeServer.SAVED);
            equal("without others", Map.of(), client.write(INSERT).other());
        }
    }

    /** Fields of a type that this version does not know, with each form of JSON. */
    @Test
    static void unknownTypes() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(body.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            for (String value : List.of("1.50", "1e400", "\"a\\u0041\"", "true", "[1, {\"a\":null}]",
                    "{\"b\": 1, \"a\":[ ]}", "null")) {
                Object want = value.equals("null") ? null : new Json(value);
                body.set("{\"columns\":[\"a\"],\"types\":[\"planet x\"],\"rows\":[[" + value
                        + "]],\"stats\":{\"rows\":1,\"truncated\":false}}");
                equal("query " + value, want, client.query("a").rows().get(0).get(0));
                body.set("{\"committed\":false,\"dry_run\":true,\"more\":0,\"types\":{\"t\":{\"a\":\"planet x\"}},"
                        + "\"records\":[{\"collection\":\"t\",\"id\":\"1\",\"before\":null,\"after\":{\"a\":" + value
                        + "}}]}");
                equal("dry run " + value, want,
                        client.dryRun(INSERT).records().get(0).after().record().get("a"));
            }
        }
    }

    /** Without a clear word that it was a dry run, nothing shows that the changes were not saved. */
    @Test
    static void answersOfADryRun() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        String start = "{\"committed\":false,\"dry_run\":true,";
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(body.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            for (String unclear : List.of("", VALUE, "{", DRY, DRY + "}}", "[]", "null", "{}",
                    "{\"committed\":true,\"dry_run\":true,\"more\":0,\"records\":[]}", "{\"dry_run\":false}",
                    FakeServer.SAVED, "{\"committed\":\"false\",\"dry_run\":true}", "{\"committed\":false}",
                    "{\"committed\":false,\"dry_run\":\"true\"}", start + "\"dry_run\":true,\"records\":[]}",
                    start + "\"more\":1.5,\"records\":[]}", start + "\"more\":\"1\",\"records\":[]}",
                    start + "\"records\":" + "[".repeat(200) + "]".repeat(200) + "}")) {
                body.set(unclear);
                int before = fake.requests.get();
                var error = fails(UNKNOWN, unclear, () -> client.dryRun(INSERT));
                isTrue("the advice is wrong: " + error.getMessage(), !error.getMessage().contains("Ask for fewer"));
                equal("sent one time", before + 1, fake.requests.get());
            }
            for (String wrong : List.of("\"more\":0}", "\"records\":{}}", "\"records\":[1]}",
                    "\"records\":[],\"types\":[]}", "\"records\":[],\"more\":-1}",
                    "\"records\":[],\"triggers\":{\"a\":1,\"a\":2}}",
                    "\"records\":[],\"types\":{\"a\":{},\"a\":{}}}")) {
                body.set(start + wrong);
                fails(PROTOCOL, wrong, () -> client.dryRun(INSERT));
            }
        }
        try (FakeServer fake = new FakeServer((request, out) -> false);
                Client client = new Client(fake.address(), TOKEN)) {
            fails(LobsterException.Connection.class, "lost answer", () -> client.dryRun(INSERT));
            equal("sent one time", 1, fake.requests.get());
        }
    }

    /** "Nothing was saved" is certain only for a code that this version knows. */
    @Test
    static void sdk13_UnknownCodeAfterAWrite() throws Exception {
        String advice = "Look at what is saved before you send the write again";
        for (int status : new int[] {400, 403, 408, 409, 429, 503, 507}) {
            for (String code : List.of("some_later_code", "invalid_value")) {
                String answer = answer(status, "application/json", "Lobster-Request-Id: " + ID + "\r\n",
                        "{\"error\":{\"code\":\"" + code + "\"}}");
                boolean isNew = !code.equals("invalid_value");
                try (FakeServer fake = FakeServer.sending(answer); Client client = new Client(fake.address(), TOKEN)) {
                    try {
                        client.write(INSERT);
                        throw new AssertionError("no error");
                    } catch (LobsterException e) {
                        isTrue(status + ": " + e.getMessage(), e.getMessage().endsWith(advice) == isNew);
                        equal("code, request ID", List.of(code, ID), List.of(e.code(), e.requestId()));
                        equal("unknown outcome", isNew, e instanceof LobsterException.UnknownOutcome);
                        equal("a request error", !isNew && (status == 400 || status == 409), e.getClass() == REQUEST);
                    }
                    try {
                        client.dryRun(INSERT);
                        throw new AssertionError("no error");
                    } catch (LobsterException e) {
                        isTrue("a dry run: " + e.getMessage(), !e.getMessage().contains(advice)
                                && !(e instanceof LobsterException.UnknownOutcome));
                    }
                    equal("requests", 2, fake.requests.get());
                }
            }
        }
    }

    @Test
    static void info() throws Exception {
        AtomicReference<String> next = new AtomicReference<>();
        Queue<String> targets = new ConcurrentLinkedQueue<>();
        FakeServer.Handler handler = (request, out) -> {
            targets.add(request.target());
            return write(out, next.get());
        };
        try (FakeServer fake = FakeServer.withInfo(handler);
                Client client = Client.builder(fake.address(), TOKEN).reuseConnections(false).writeKeys(false)
                        .build()) {
            Map<String, ServerInfo> good = Map.of(
                    "{\"version\":\"0.2.0\"}", new ServerInfo("0.2.0", List.of(), Duration.ZERO, false, 0, 0, ID),
                    "{\"version\":\"0.3.0\",\"idempotency\":null,\"schema_changes\":[],\"memory\":true,"
                            + "\"limits\":{\"request_bytes\":4194304,\"load_bytes\":268435456,\"new\":1},"
                            + "\"new\":{\"a\":1}}",
                    new ServerInfo("0.3.0", List.of(), Duration.ZERO, true, 4 << 20, 256 << 20, ID),
                    "{\"version\":\"1\",\"idempotency\":{\"seconds\":3600,\"new\":1},"
                            + "\"schema_changes\":[\"add_fields\",\"new\"]}",
                    new ServerInfo("1", List.of("add_fields", "new"), Duration.ofHours(1), false, 0, 0, ID));
            for (Map.Entry<String, ServerInfo> row : good.entrySet()) {
                next.set(json(ID, row.getKey()));
                equal(row.getKey(), row.getValue(), client.info());
            }
            for (String wrong : List.of("{}", "[]", "{\"version\":1}", "{\"version\":\"\"}",
                    "{\"version\":\"1\",\"schema_changes\":null}", "{\"version\":\"1\",\"schema_changes\":\"a\"}",
                    "{\"version\":\"1\",\"schema_changes\":[1]}", "{\"version\":\"1\",\"schema_changes\":[\"\"]}",
                    "{\"version\":\"1\",\"idempotency\":1}", "{\"version\":\"1\",\"version\":\"2\"}",
                    "{\"version\":\"1\",\"limits\":[]}", "{\"version\":\"1\",\"limits\":{\"load_bytes\":-1}}")) {
                next.set(json(wrong));
                fails(PROTOCOL, wrong, client::info);
            }
            next.set(answer(403, "application/json", "", "{\"error\":{\"code\":\"forbidden\"}}"));
            equal("code", "forbidden", fails(LobsterException.Auth.class, "not permitted", client::info).code());

            // The client asks nothing before it adds a field.
            targets.clear();
            next.set(json(FakeServer.SAVED));
            client.write(List.of(addNote()));
            equal("requests", List.of("/v1/write"), List.copyOf(targets));
        }
    }

    @Test
    static void server_AddFields() throws Exception {
        try (RealServer server = new RealServer(true, List.of("role", "sales", "write products"));
                Client admin = server.client("admin"); Client writer = server.client("write");
                Client sales = server.client("sales")) {
            Change change = Change.addFields("products", List.of(Map.of("name", "country", "type", "string")))
                    .filling(Map.of("country", "DE"));
            var dry = admin.dryRun(List.of(change));
            equal("names", Optional.of(List.of("sales")),
                    dry.addedFields().orElseThrow().get(0).visibleToRoles().names());
            equal("others", Map.of(), dry.other());
            RoleAccess access = writer.dryRun(List.of(change)).addedFields().orElseThrow().get(0).writableByRoles();
            equal("only yes", new RoleAccess(Optional.of(true), Optional.empty()), access);
            fails(LobsterException.RolesCanUse.class, "no decision", () -> writer.write(List.of(change)));
            var saved = writer.write(List.of(change.rolesCanUse(true)));
            equal("filled", admin.query("products | agg count()").rows().get(0).get(0),
                    saved.addedFields().orElseThrow().get(0).filled());
            Change link = Change.addFields("items", List.of(Map.of("name", "gift", "type", "link products")))
                    .rolesCanUse(true);
            SecondLink warning = writer.write(List.of(link)).secondLinks().orElseThrow().get(0);
            isTrue("second link", warning.target().equals("products") && !warning.use().isEmpty());
            ServerInfo info = writer.info();
            isTrue("info", info.schemaChanges().contains("add_fields") && !info.version().isEmpty()
                    && info.requestId().length() == 32);
            equal("a role", "not_allowed",
                    fails(LobsterException.Auth.class, "a role", () -> sales.write(List.of(link))).code());
        }
    }
}
