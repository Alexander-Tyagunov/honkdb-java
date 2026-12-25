package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.EditServerTest.collection;
import static io.github.alexandertyagunov.lobsterdb.EditServerTest.one;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.KeysServerTest.LosingProxy;
import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryRequest;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.Renamed;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** New names for fields and collections. */
final class RenameTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;
    private static final Class<LobsterException.SavedAnswerUnavailable> SAVED =
            LobsterException.SavedAnswerUnavailable.class;
    private static final List<Change> RENAMES =
            List.of(Change.renameField("a", "b", "c"), Change.renameCollection("a", "d"));
    private static final String LINE =
            "{\"collection\":\"a\",\"field\":\"b\",\"to\":\"c\",\"rules_changed\":2,\"links_changed\":1";
    private static final String NAMED = ",\"renamed\":[" + LINE
            + ",\"rules\":[\"r\",\"s\"],\"roles_not_changed\":[\"q\"]},"
            + "{\"collection\":\"a\",\"field\":null,\"to\":\"d\",\"rules_changed\":0,\"links_changed\":0}]";

    private RenameTest() {}

    private static String dryRun(String members) {
        return json("{\"committed\":false,\"dry_run\":true,\"more\":0,\"records\":[]" + members + "}");
    }

    private static String written(boolean isRepeated, String members) {
        return answer(200, "application/json", isRepeated ? "Lobster-Replayed: yes\r\n" : "",
                "{\"committed\":true,\"inserted_ids\":[\"1\"]" + members + "}");
    }

    @Test
    static void requests() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> {
            got.set(request.text());
            return write(out, json(FakeServer.SAVED));
        }); Client client = new Client(fake.address(), TOKEN)) {
            Map<Change, Map<String, String>> good = Map.of(
                    RENAMES.get(0), Map.of("op", "\"rename_field\"", "collection", "\"a\"", "field", "\"b\"",
                            "to", "\"c\""),
                    RENAMES.get(0).reuseNames(List.of("c", "d")), Map.of("op", "\"rename_field\"",
                            "collection", "\"a\"", "field", "\"b\"", "to", "\"c\"", "reuse_names", "[\"c\",\"d\"]"),
                    RENAMES.get(1), Map.of("op", "\"rename_collection\"", "collection", "\"a\"", "to", "\"d\""),
                    Change.addFields("a", List.of()).reuseNames(List.of("b")), Map.of("op", "\"add_fields\"",
                            "collection", "\"a\"", "fields", "[]", "reuse_names", "[\"b\"]"),
                    Change.operation("create_collection", Map.of("reuse_names", new Json("[ \"b\" ]"))),
                    Map.of("op", "\"create_collection\"", "reuse_names", "[ \"b\" ]"));
            for (Map.Entry<Change, Map<String, String>> row : good.entrySet()) {
                client.write(List.of(row.getKey()));
                equal("sent", row.getValue(), members(got.getAndSet(null)));
            }
            for (List<String> names : Arrays.asList(null, List.<String>of(), List.of(""), List.of("b", " "),
                    Arrays.asList("b", null))) {
                fails(REQUEST, "names " + names, () -> RENAMES.get(0).reuseNames(names));
            }
            for (Object names : Arrays.asList(null, List.of(), "b", List.of(""), List.of("b", " "),
                    Arrays.asList("b", null), List.of(1), Map.of(), true, new Json("null"), new Json(" [ ] "),
                    new Json("\"b\""), new Json("[\"b\",null]"), new Json("[\"b\""))) {
                Map<String, Object> members = new HashMap<>(Map.of("collection", "a", "to", "c"));
                members.put("reuse_names", names);
                List<Change> changes = List.of(Change.operation("rename_collection", members));
                fails(REQUEST, "write with " + names, () -> client.write(changes));
                fails(REQUEST, "dry run with " + names, () -> client.dryRun(changes));
            }
            equal("a wrong change was sent", null, got.get());
        }
    }

    /** The members of the only change of a request, with the text of each value. */
    private static Map<String, String> members(String request) {
        Map<String, String> all = new HashMap<>();
        String start = "{\"changes\":[";
        isTrue(request, request.startsWith(start) && request.endsWith("]}"));
        byte[] change = request.substring(start.length(), request.length() - 2).getBytes(
                StandardCharsets.UTF_8);
        JsonReader.read(change, 10, in -> {
            in.object(name -> all.put(name, in.json().text()));
            return null;
        });
        return all;
    }

    @Test
    static void answers() throws Exception {
        List<Renamed> want = List.of(
                new Renamed("a", Optional.of("b"), "c", 2, 1, Optional.of(List.of("r", "s")),
                        Optional.of(List.of("q"))),
                new Renamed("a", Optional.empty(), "d", 0, 0, Optional.empty(), Optional.empty()));
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, next.get()));
                Client client = new Client(fake.address(), TOKEN)) {
            next.set(dryRun(NAMED + ",\"outside\":\"1\",\"older_versions\":\"2\",\"reuse_risk\":\"3\","
                    + "\"roles_changed\":[\"r\"],\"schema_kept\":true"));
            var dry = client.dryRun(RENAMES);
            equal("dry run", List.of(want, List.of("r"), "1", "2", "3", true, Map.of()),
                    List.of(dry.renamed().orElseThrow(), dry.rolesChanged().orElseThrow(), dry.outside().orElseThrow(),
                            dry.olderVersions().orElseThrow(), dry.reuseRisk().orElseThrow(), dry.schemaKept(),
                            dry.other()));
            for (boolean isRepeated : new boolean[] {false, true}) {
                next.set(written(isRepeated, NAMED + ",\"schema_kept\":true,\"note\":\"n\""));
                var saved = client.write(RENAMES);
                equal("write", List.of(want, true, "n", Map.of()), List.of(saved.renamed().orElseThrow(),
                        saved.schemaKept().orElseThrow(), saved.note().orElseThrow(), saved.other()));
            }
            for (String wrong : List.of("\"renamed\":null", "\"renamed\":{}", "\"renamed\":[1]", "\"renamed\":[{}]",
                    "\"renamed\":[" + LINE + ",\"rules\":null}]", "\"renamed\":[" + LINE + ",\"rules\":[1]}]",
                    "\"renamed\":[" + LINE + ",\"roles_not_changed\":true}]",
                    "\"renamed\":[" + LINE.replace("\"field\":\"b\",", "") + "}]",
                    "\"renamed\":[" + LINE.replace("\"b\"", "\"\"") + "}]",
                    "\"renamed\":[" + LINE.replace("\"to\":\"c\",", "") + "}]",
                    "\"renamed\":[" + LINE.replace("\"rules_changed\":2,", "") + "}]",
                    "\"renamed\":[" + LINE.replace(":1", ":-1") + "}]", "\"schema_kept\":1", "\"Renamed\":[]")) {
                next.set(written(false, "," + wrong));
                fails(UNKNOWN, wrong, () -> client.write(RENAMES));
                next.set(dryRun("," + wrong));
                try {
                    client.dryRun(RENAMES);
                    throw new AssertionError("the dry run accepted " + wrong);
                } catch (LobsterException.Protocol | LobsterException.UnknownOutcome e) {
                    // Both tell that the answer is not usable.
                }
            }
            next.set(written(false, ",\"note\":[]"));
            fails(UNKNOWN, "note", () -> client.write(RENAMES));
            next.set(dryRun(",\"roles_changed\":null"));
            fails(PROTOCOL, "roles_changed", () -> client.dryRun(RENAMES));

            String entry = "{\"more\":0,\"changes\":[{\"change\":4,\"at\":\"2026-12-25T00:00:00Z\",\"by\":\"a\","
                    + "\"records\":0,\"schema\":true";
            for (boolean isTold : new boolean[] {false, true}) {
                next.set(json(entry + (isTold ? ",\"renamed\":[\"x\"]" : "") + "}]}"));
                equal("history", isTold ? Optional.of(List.of("x")) : Optional.empty(),
                        client.history(HistoryRequest.latest(1)).changes().get(0).renamed());
            }
            next.set(json(entry + ",\"renamed\":\"x\"}]}"));
            fails(PROTOCOL, "history", () -> client.history(HistoryRequest.latest(1)));
        }
    }

    /** One request, and if its result tells about new names. */
    private record Row(String name, List<Change> changes, String members, boolean isTold, boolean isRepeated) {}

    /** After a rename, and in a repeated answer, a missing list does not mean that nothing has a new name. */
    @Test
    static void whatIsNotTold() throws Exception {
        Change raw = Change.operation("rename_collection", Map.of("collection", "a", "to", "b"));
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, next.get()));
                Client client = new Client(fake.address(), TOKEN)) {
            for (Row row : List.of(
                    new Row("insert", INSERT, "", true, false), new Row("insert, repeated", INSERT, "", false, true),
                    new Row("rename", RENAMES, "", false, false),
                    new Row("rename, repeated", RENAMES, "", false, true),
                    new Row("raw rename after another change", List.of(INSERT.get(0), raw), "", false, false),
                    new Row("insert with the member", INSERT, NAMED, true, false))) {
                next.set(written(row.isRepeated, row.members));
                var saved = client.write(row.changes);
                equal(row.name, List.of(row.isTold, !row.isRepeated, false), List.of(saved.renamed().isPresent(),
                        saved.schemaKept().isPresent(), saved.note().isPresent()));
                next.set(dryRun(row.members));
                var dry = client.dryRun(row.changes);
                equal("dry run, " + row.name, List.of(row.isTold || row.changes == INSERT, false, false, false),
                        List.of(dry.renamed().isPresent(), dry.rolesChanged().isPresent(), dry.schemaKept(),
                                dry.outside().isPresent()));
            }
        }
    }

    /** The server saves the first write, then runs meanwhile, and the answer is lost. */
    private static LosingProxy loseFirst(RealServer server, Runnable meanwhile) throws IOException {
        return new LosingProxy(server, n -> {
            if (n > 1) {
                return 0;
            }
            meanwhile.run();
            return -1;
        });
    }

    private static Change roles(String name, String rule) {
        return Change.operation("set_roles", Map.of("roles", List.of(Map.of("name", name, "rule", rule))));
    }

    @Test
    static void server_Rename() throws Exception {
        try (RealServer server = new RealServer(); Client admin = server.client("admin")) {
            String token = server.token("write");
            admin.write(List.of(collection("notes", "text", "string"), collection("links", "note", "link notes"),
                    roles("reader", "read notes")));
            Change change = Change.renameCollection("notes", "papers");
            var dry = admin.dryRun(List.of(change));
            Renamed line = dry.renamed().orElseThrow().get(0);
            equal("dry run", List.of(Optional.empty(), "papers", 1L, 1, true, true, false, Map.of()),
                    List.of(line.field(), line.to(), line.linksChanged(), line.rules().orElseThrow().size(),
                            dry.outside().isPresent(), dry.olderVersions().isPresent(), dry.reuseRisk().isPresent(),
                            dry.other()));
            Runnable meanwhile = () -> admin.write(List.of(change, Change.renameField("papers", "text", "body")));
            try (Client writer = new Client("http://127.0.0.1:" + server.port, token);
                    LosingProxy proxy = loseFirst(server, meanwhile); Client client = proxy.client(token, true)) {
                isTrue("info", writer.info().schemaChanges().containsAll(List.of("rename_field", "rename_collection")));
                equal("a changed role", "owner_only", fails(LobsterException.Auth.class, "a changed role",
                        () -> writer.write(List.of(change))).code());

                // A repeated write gets its answer, also when the collection and the field have other names now.
                var saved = client.write(List.of(Change.insert("notes", Map.of("text", "a"))));
                equal("after a rename", List.of(true, List.of(OptionalLong.of(1)), 2, false, false),
                        List.of(saved.replayed(), saved.insertedIds(), proxy.writes.get(),
                                saved.renamed().isPresent(), saved.schemaKept().isPresent()));
                equal("records", 1L, one(writer, "papers | agg count()"));
                equal("history", 2,
                        admin.history(HistoryRequest.latest(2)).changes().get(0).renamed().orElseThrow().size());

                Change old = collection("notes", "text", "string");
                var retired = fails(REQUEST, "an old name", () -> writer.write(List.of(old)));
                equal("an old name", "name_retired", retired.code());
                isTrue("the error advises to use the name again", !retired.getMessage().contains("reuse"));
                Change again = old.reuseNames(List.of("notes"));
                equal("without the role admin", "owner_only", fails(LobsterException.Auth.class, "an old name",
                        () -> writer.write(List.of(again))).code());
                admin.write(List.of(again));
                equal("the same name", "same_name", fails(REQUEST, "the same name",
                        () -> writer.write(List.of(Change.renameField("notes", "text", "text")))).code());
            }
        }
    }

    @Test
    static void server_SchemaKept() throws Exception {
        try (RealServer server = new RealServer(); Client admin = server.client("admin")) {
            admin.write(List.of(collection("notes", "text", "string"), collection("links", "text", "string")));
            var saved = admin.write(List.of(
                    Change.addFields("notes", List.of(Map.of("name", "new", "type", "string"))),
                    Change.insert("links", Map.of("text", "a"))));
            equal("an insert keeps no schema", Optional.of(false), saved.schemaKept());
            List<Change> undo = List.of(Change.undo(saved.change()));
            isTrue("dry run", admin.dryRun(undo).schemaKept());
            equal("undo", Optional.of(true), admin.write(undo).schemaKept());
            equal("records", 0L, one(admin, "links | agg count()"));
        }
    }

    /** Between the two tries, the token loses its right. The answer then tells only that the write is saved. */
    @Test
    static void server_RightIsGone() throws Exception {
        try (RealServer server = new RealServer(true, List.of("role", "worker", "write products"));
                Client admin = server.client("admin")) {
            String token = server.token("worker");
            long products = (Long) one(admin, "products | agg count()");
            Runnable take = () -> admin.write(List.of(roles("worker", "read products")));
            try (LosingProxy proxy = loseFirst(server, take); Client client = proxy.client(token, true)) {
                Change insert = Change.insert("products", Map.of("name", "Lamp", "price", "1"));
                fails(SAVED, "write", () -> client.write(List.of(insert)));
                equal("records, writes", List.of(products + 1, 2),
                        List.of(one(admin, "products | agg count()"), proxy.writes.get()));
            }
            // Without the complete role, the client does not learn if the server keeps keys. So it repeats nothing.
            admin.write(List.of(roles("worker", "write products")));
            Change noRoles = Change.operation("set_roles", Map.of("roles", List.of()));
            try (LosingProxy proxy = loseFirst(server, () -> admin.write(List.of(noRoles)));
                    Client client = proxy.client(token, true)) {
                Change insert = Change.insert("products", Map.of("name", "Lamp", "price", "1"));
                fails(UNKNOWN, "without the role", () -> client.write(List.of(insert)));
                equal("without the role: records, writes", List.of(products + 2, 1),
                        List.of(one(admin, "products | agg count()"), proxy.writes.get()));
            }
            admin.write(List.of(roles("worker", "write products")));
            AtomicInteger runs = new AtomicInteger();
            try (LosingProxy proxy = loseFirst(server, take); Client client = proxy.client(token, true)) {
                fails(SAVED, "edit", () -> client.edit("products", 1, List.of("name"),
                        record -> Map.of("name", "run " + runs.incrementAndGet())));
                equal("records, runs, writes", List.of(1L, 1, 2),
                        List.of(one(admin, "products | where name = \"run 1\" | agg count()"), runs.get(),
                                proxy.writes.get()));
            }
        }
    }
}
