package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.SchemasTest.replaceOnce;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Loads.LoadDryRun;
import io.github.alexandertyagunov.lobsterdb.Loads.LoadOptions;
import io.github.alexandertyagunov.lobsterdb.Loads.LoadResult;
import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.Ref;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

final class LoadTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;
    private static final String SAVED =
            "{\"committed\":true,\"change\":7,\"inserted\":1,\"updated\":1,\"deleted\":1}";
    private static final String DRY =
            "{\"committed\":false,\"dry_run\":true,\"inserted\":1,\"updated\":1,\"deleted\":1}";
    private static final LoadOptions NONE = new LoadOptions();
    private static final List<Change> CHANGES = List.of(
            Change.insert("bills", Map.of("more", new Json("{\"a\":\r\n1}"))),
            Change.update("bills", 17, Map.of("paid", true)), Change.delete("bills", 18));

    private LoadTest() {}

    /** The lines of a body, each with its members in one order. Map.of has none. */
    private static List<Map<String, Object>> lines(String body) {
        isTrue("the last line ends", body.endsWith("\n"));
        return body.lines().map(line -> Cases.object(new Cases.Json(line).read())).toList();
    }

    @Test
    static void requests() throws Exception {
        AtomicReference<FakeServer.Request> got = new AtomicReference<>();
        AtomicReference<String> next = new AtomicReference<>(SAVED);
        try (FakeServer fake = new FakeServer((request, out) -> {
            got.set(request);
            return write(out, json(next.get()));
        }); Client client = new Client(fake.address(), TOKEN)) {
            String changes = "{\"op\":\"insert\",\"collection\":\"bills\",\"record\":{\"more\":{\"a\":1}}}\n"
                    + "{\"op\":\"update\",\"collection\":\"bills\",\"id\":17,\"record\":{\"paid\":true}}\n"
                    + "{\"op\":\"delete\",\"collection\":\"bills\",\"id\":18}\n";
            LoadResult saved = client.load(CHANGES, NONE.reason("import"));
            equal("request", "POST /v1/load application/x-ndjson", got.get().method() + " " + got.get().target() + " "
                    + got.get().header("content-type"));
            equal("lines", lines("{\"reason\":\"import\"}\n" + changes), lines(got.get().text()));
            isTrue("the line break", got.get().text().contains("{\"a\":  1}") && !got.get().text().contains("\r"));
            equal("result", new LoadResult(7, 1, 1, 1, Optional.of(Map.of()), Map.of(), false, saved.requestId()),
                    saved);

            next.set(replaceOnce(DRY, "}", ",\"roles_changed\":[\"shop\"],\"new\":1}"));
            LoadDryRun dry = client.dryRunLoad(CHANGES, NONE.create(Map.of("collection", "bills")));
            equal("lines", lines("{\"create\":{\"collection\":\"bills\"},\"dry_run\":true}\n" + changes),
                    lines(got.get().text()));
            equal("dry run", new LoadDryRun(1, 1, 1, Optional.of(List.of("shop")), Map.of("new", new Json("1")),
                    dry.requestId()), dry);

            next.set("{\"committed\":true,\"inserted\":0,\"updated\":0,\"deleted\":0}");
            client.load(List.of());
            equal("an empty load", "{}\n", got.getAndSet(null).text());

            fails(REQUEST, "no create", () -> NONE.create(null));
            fails(REQUEST, "an empty create", () -> NONE.create(Map.of()));
            for (String label : Arrays.asList(null, "", " ")) {
                fails(REQUEST, "a label", () -> CHANGES.get(0).ref(label));
                fails(REQUEST, "a link", () -> new Ref(label));
                Map<String, Object> members = new LinkedHashMap<>(Map.of("collection", "a"));
                members.put("ref", label);
                fails(REQUEST, "an operation", () -> client.load(List.of(Change.operation("insert", members))));
            }
            for (Change wrong : List.of(Change.delete("a", 0), Change.insert("a", Map.of("b", "\ud800")),
                    Change.insert("a", Map.of("b", new Json("1}\n{\"a\":1"))))) {
                var error = fails(REQUEST, "a wrong change", () -> client.load(List.of(CHANGES.get(0), wrong)));
                isTrue("the number of the change", error.getMessage().startsWith("change 2: "));
                fails(REQUEST, "a wrong dry run", () -> client.dryRunLoad(List.of(wrong), NONE));
            }
            equal("a wrong load was sent", null, got.get());
        }
    }

    @Test
    static void labels() throws Exception {
        AtomicReference<String> sent = new AtomicReference<>();
        AtomicReference<String> next = new AtomicReference<>();
        AtomicReference<String> header = new AtomicReference<>("");
        List<Change> changes = List.of(Change.insert("trips", Map.of("n", 1)).ref("t1"),
                Change.operation("insert", Map.of("collection", "trips", "ref", new Json(" \"t2\" "))),
                Change.insert("days", Map.of("trip", new Ref("t1"))));
        String start = "{\"committed\":true,\"inserted\":3,\"updated\":0,\"deleted\":0";
        try (FakeServer fake = FakeServer.withKeys((request, out) -> {
            sent.set(request.text());
            return write(out, FakeServer.answer(200, "application/json", header.get(), next.get()));
        }); Client client = fake.clientWithKeys()) {
            for (Map.Entry<String, Optional<Map<String, Long>>> row : Map.of(
                    ",\"refs\":{\"t1\":\"981\",\"t2\":\"982\"}", Optional.of(Map.of("t1", 981L, "t2", 982L)),
                    ",\"refs\":{\"t2\":\"982\"}", Optional.of(Map.of("t2", 982L)),
                    ",\"refs\":{}", Optional.of(Map.<String, Long>of()),
                    ",\"refs_complete\":false", Optional.<Map<String, Long>>empty(),
                    ",\"refs_complete\":false,\"refs\":{\"t1\":\"981\"}", Optional.<Map<String, Long>>empty(),
                    "", Optional.<Map<String, Long>>empty()).entrySet()) {
                next.set(start + row.getKey() + "}");
                equal("the ids after " + row.getKey(), row.getValue(), client.load(changes).refs());
            }
            equal("lines", lines("{}\n"
                    + "{\"op\":\"insert\",\"collection\":\"trips\",\"record\":{\"n\":1},\"ref\":\"t1\"}\n"
                    + "{\"op\":\"insert\",\"collection\":\"trips\",\"ref\":\"t2\"}\n"
                    + "{\"op\":\"insert\",\"collection\":\"days\",\"record\":{\"trip\":{\"ref\":\"t1\"}}}\n"),
                    lines(sent.get()));
            for (String refs : List.of("{\"t3\":\"1\"}", "{\"t1\":\"0\"}", "{\"t1\":1}",
                    "{\"t1\":\"1\",\"t1\":\"2\"}", "[]", "null", "{\"t1\":null}")) {
                next.set(start + ",\"refs\":" + refs + "}");
                fails(UNKNOWN, refs, () -> client.load(changes));
            }
            header.set("Lobster-Replayed: yes\r\n");
            next.set(start + ",\"refs_complete\":false}");
            LoadResult repeated = client.load(changes);
            isTrue("a repeated answer", repeated.replayed() && repeated.refs().isEmpty());
        }
    }

    @Test
    static void wrongAnswers() throws Exception {
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, next.get()));
                Client client = new Client(fake.address(), TOKEN)) {
            for (String[] change : new String[][] {{"\"inserted\":1", "\"inserted\":2"},
                    {"\"updated\":1", "\"updated\":0"}, {",\"deleted\":1", ""}}) {
                next.set(json(replaceOnce(SAVED, change[0], change[1])));
                fails(UNKNOWN, change[1], () -> client.load(CHANGES));
                next.set(json(replaceOnce(DRY, change[0], change[1])));
                fails(PROTOCOL, change[1], () -> client.dryRunLoad(CHANGES, NONE));
            }
            String unclear = "{\"committed\":false,\"inserted\":1,\"updated\":1,\"deleted\":1}";
            for (String wrong : List.of(DRY, unclear, "{}", replaceOnce(SAVED, "true", "true,\"dry_run\":true"))) {
                next.set(json(wrong));
                fails(UNKNOWN, wrong, () -> client.load(CHANGES));
            }
            for (String wrong : List.of(SAVED, unclear, "{}")) {
                next.set(json(wrong));
                fails(UNKNOWN, wrong, () -> client.dryRunLoad(CHANGES, NONE));
            }
            next.set(FakeServer.answer(400, "application/json", "",
                    "{\"error\":{\"code\":\"invalid_input\",\"message\":\"a\",\"position\":3}}"));
            equal("the line", 3, fails(REQUEST, "a refused line", () -> client.load(CHANGES)).position());
        }
    }

    @Test
    static void tries() throws Exception {
        Queue<String> sent = new ConcurrentLinkedQueue<>();
        FakeServer.Handler lost = (request, out) -> {
            sent.add(request.header("idempotency-key") + " " + request.text());
            return sent.size() > 1 && write(out, json(SAVED));
        };
        try (FakeServer fake = FakeServer.withKeys(lost);
                Client client = Client.builder(fake.address(), TOKEN).writeKeys(false).build()) {
            fails(UNKNOWN, "without a key", () -> client.load(CHANGES));
            equal("tries without a key", 1, sent.size());
            isTrue("no key", sent.remove().startsWith(" "));
        }
        try (FakeServer fake = FakeServer.withKeys(lost); Client client = fake.clientWithKeys()) {
            equal("change", 7L, client.load(CHANGES).change());
            equal("tries with a key", 2, sent.size());
            equal("the second try", sent.remove(), sent.peek());
            isTrue("a key", !sent.remove().startsWith(" "));
        }
    }

    @Test
    static void server_Load() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            LoadOptions options = NONE.reason("import").create(Map.of("collection", "trips", "fields", List.of(
                    Map.of("name", "name", "type", "string"), Map.of("name", "after", "type", "link trips"))));
            List<Change> changes = List.of(Change.insert("trips", Map.of("name", "A")).ref("a"),
                    Change.insert("trips", Map.of("name", "B", "after", new Ref("a"))).ref("b"));
            equal("a dry run", 2L, client.dryRunLoad(changes, options).inserted());
            Map<String, Long> ids = client.load(changes, options).refs().orElseThrow();
            equal("the link", List.of(List.of(ids.get("b"), ids.get("a"))),
                    client.query("trips | where name = \"B\" | select id, after").rows());
            equal("the line", 3, fails(REQUEST, "a missing record", () -> client.load(List.of(
                    Change.insert("trips", Map.of("name", "C")),
                    Change.update("trips", 99, Map.of("name", "D"))))).position());
            equal("records", 2L, client.query("trips | agg count()").rows().get(0).get(0));
        }
    }
}
