package com.honkdb;

import static com.honkdb.FakeServer.json;
import static com.honkdb.FakeServer.write;
import static com.honkdb.Tests.TOKEN;
import static com.honkdb.Tests.equal;
import static com.honkdb.Tests.fails;
import static com.honkdb.Tests.isTrue;

import com.honkdb.ServerTest.RealServer;
import com.honkdb.Tests.Test;
import com.honkdb.Types.Change;
import com.honkdb.Types.Json;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** The content of a website. */
final class WebsiteTest {
    private static final Class<HonkException.Protocol> PROTOCOL = HonkException.Protocol.class;
    private static final Class<HonkException.Request> REQUEST = HonkException.Request.class;
    private static final Class<HonkException.UnknownOutcome> UNKNOWN = HonkException.UnknownOutcome.class;
    private static final long LONG = 9007199254740993L;
    private static final Change OTHER = Change.delete("a", 1);
    private static final Change PUBLISH = publish(List.of(1), null, null);

    private WebsiteTest() {}

    /** Map.of cannot have null. */
    private static Change publish(List<Object> documents, Object expected, Object hash) {
        Map<String, Object> members = new HashMap<>(Map.of("documents", documents));
        members.put("expected", expected);
        if (hash != null) {
            members.put("sha256", hash);
        }
        return Change.operation("publish", members);
    }

    @Test
    static void requests() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> {
            got.set(request.method() + " " + request.target() + " " + request.text());
            return write(out, json("{\"pages\":[]}"));
        }); Client client = new Client(fake.address(), TOKEN)) {
            equal("the answer", Map.of("pages", List.of()), client.content("pages").answer());
            equal("no members", "POST /v1/content {\"ask\":\"pages\"}", got.get());
            client.content("pages", Map.of("version", LONG));
            equal("a long number", "POST /v1/content {\"ask\":\"pages\",\"version\":9007199254740993}", got.get());
            client.content("types", Map.of("names", List.of("page")));
            equal("a list", "POST /v1/content {\"ask\":\"types\",\"names\":[\"page\"]}", got.get());
            client.content("a_later_question", Map.of("of", new Json("1.50")));
            equal("later", "POST /v1/content {\"ask\":\"a_later_question\",\"of\":1.50}", got.getAndSet(null));
            for (Object value : Arrays.asList(null, "", " ", List.of(), new Json("null"), new Json(" \"\" "),
                    new Json("[ ]"), Double.NaN, new Object())) {
                Map<String, Object> members = new HashMap<>();
                members.put("path", value);
                fails(REQUEST, "the value " + value, () -> client.content("pages", members));
            }
            for (String question : Arrays.asList(null, "", " ")) {
                fails(REQUEST, "no question", () -> client.content(question));
            }
            fails(REQUEST, "no members", () -> client.content("pages", null));
            fails(REQUEST, "another question", () -> client.content("pages", Map.of("ask", "drafts")));
            equal("a wrong request was sent", null, got.get());
        }
    }

    @Test
    static void answers() throws Exception {
        AtomicReference<String> next = new AtomicReference<>();
        AtomicReference<String> got = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> {
            got.set(request.text());
            return write(out, json(next.get()));
        }); Client client = new Client(fake.address(), TOKEN)) {
            next.set("{\"blocks\":[{\"id\":9007199254740993,\"a\":[true,false,null,\"b\",0.1,-2,1.0,"
                    + "12345678901234567890]}],\"next\":{\"before\":9007199254740993}}");
            var content = client.content("draft", Map.of("document", 1));
            var block = (Map<?, ?>) ((List<?>) content.answer().get("blocks")).get(0);
            equal("the numbers", List.of(LONG, Arrays.asList(true, false, null, "b", 0.1, -2L, 1.0,
                    new BigInteger("12345678901234567890"))), List.of(block.get("id"), block.get("a")));
            // The place goes back to the server without a change.
            client.content("versions", content.next().orElseThrow());
            equal("the place", "{\"ask\":\"versions\",\"before\":9007199254740993}", got.get());
            next.set("{\"next\":null}");
            equal("a complete answer", Optional.empty(), client.content("pages").next());
            // With a wrong place, a program would read the first part again and again.
            for (String body : List.of("[]", "1", "null", "{\"next\":1}", "{\"next\":\"x\"}", "{\"next\":[]}",
                    "{\"next\":{}}", "{\"next\":{\"after\":null}}", "{\"next\":false}", "{\"Next\":{\"after\":1}}",
                    "{\"pages\":[],\"pages\":[]}", "{\"pages\":[{\"a\":1,\"a\":2}]}", "{\"a\":1e999}",
                    "{\"a\":" + "9".repeat(1001) + "}")) {
                next.set(body);
                fails(PROTOCOL, body, () -> client.content("pages"));
            }
            // Many small values need much more memory than their text.
            next.set("{\"a\":[" + "0,".repeat(4_000_000) + "0]}");
            var many = fails(PROTOCOL, "too many values", () -> client.content("pages"));
            isTrue(many.getMessage(), many.getMessage().contains("too many values"));
        }
    }

    /**
     * One write and the results in its answer.
     *
     * @param want the number of results, -1 for "not told" and -2 for an error
     */
    private record Row(String name, List<Change> changes, String content, int want) {}

    @Test
    static void resultsOfAWrite() throws Exception {
        String one = "{\"version\":1}";
        Map<String, Object> settings = new HashMap<>(Map.of("name", "spacing", "settings", List.of()));
        settings.put("expected", null);
        // The hash of a type or of shared settings is not a comparison with a record.
        List<Change> shared = List.of(Change.operation("set_settings", settings),
                Change.operation("delete_settings", Map.of("name", "spacing", "expected", "a hash")),
                Change.operation("delete_type", Map.of("name", "hero", "expected", "a hash")));
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(next.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            for (Row row : List.of(new Row("one", List.of(PUBLISH, OTHER), "[" + one + "]", 1),
                    new Row("two", List.of(PUBLISH, PUBLISH), "[" + one + "," + one + "]", 2),
                    new Row("none sent", List.of(OTHER), "", 0),
                    new Row("without a result", List.of(Change.operation("create_content", Map.of())), "", 0),
                    // The write can be saved, so a missing member is not an error.
                    new Row("missing", List.of(PUBLISH), "", -1),
                    new Row("shared settings", shared, "[" + one + "," + one + "," + one + "]", 3),
                    new Row("one of three", shared, "[" + one + "]", -2),
                    new Row("one of two", List.of(PUBLISH, PUBLISH), "[" + one + "]", -2),
                    new Row("too many", List.of(PUBLISH), "[" + one + "," + one + "]", -2),
                    new Row("a number", List.of(PUBLISH), "[1]", -2), new Row("null", List.of(PUBLISH), "null", -2),
                    new Row("a name twice", List.of(PUBLISH), "[{\"a\":1,\"a\":2}]", -2),
                    new Row("a later operation", List.of(Change.operation("later", Map.of()), PUBLISH),
                            "[" + one + "," + one + "]", 2))) {
                String content = row.content.isEmpty() ? "" : ",\"content\":" + row.content;
                next.set("{\"committed\":true,\"inserted_ids\":[]" + content + "}");
                if (row.want == -2) {
                    fails(UNKNOWN, row.name, () -> client.write(row.changes));
                } else {
                    equal(row.name, row.want, client.write(row.changes).content().map(List::size).orElse(-1));
                }
                next.set("{\"committed\":false,\"dry_run\":true,\"more\":0,\"records\":[]" + content + "}");
                if (row.want == -2) {
                    fails(PROTOCOL, "dry run, " + row.name, () -> client.dryRun(row.changes));
                } else {
                    equal("dry run, " + row.name, row.want,
                            client.dryRun(row.changes).content().map(List::size).orElse(-1));
                }
            }
        }
    }

    private static List<Change> types() {
        Map<String, Object> text = new HashMap<>(Map.of("name", "text", "definition", new Json(
                "{\"settings\":[{\"name\":\"text\",\"type\":\"text\"}],\"template\":[{\"tag\":\"p\","
                + "\"children\":[{\"value\":\"text\"}]}]}")));
        text.put("expected", null);
        return List.of(Change.operation("set_type", Map.of("name", "page", "definition", new Json(
                "{\"document\":true,\"slots\":[{\"name\":\"main\"}],\"settings\":[{\"name\":\"title\","
                + "\"type\":\"text\"}],\"head\":{\"title\":\"title\",\"lang\":\"en\"},"
                + "\"template\":[{\"slot\":\"main\"}]}"))), Change.operation("set_type", text));
    }

    private static Change page(String path, String text) {
        return Change.operation("add_document", Map.of("path", path, "block", Map.of("type", "page", "settings",
                Map.of("title", path), "slots", Map.of("main", List.of(Map.of("type", "text", "as", path,
                        "settings", Map.of("text", text)))))));
    }

    @Test
    static void server_Website() throws Exception {
        try (RealServer server = new RealServer(); Client admin = server.client("admin");
                Client writer = server.client("write"); Client reader = server.client("read")) {
            fails(REQUEST, "a database without content", () -> admin.content("documents"));
            admin.write(List.of(Change.operation("create_content", Map.of())));
            List<Change> first = new ArrayList<>(types());
            first.addAll(List.of(page("index", "Hello"), page("about", "Us")));
            var made = admin.write(first).content().orElseThrow();
            Object block = ((Map<?, ?>) made.get(2).get("names")).get("index");
            var outline = writer.content("outline", Map.of("path", "index")).answer();
            isTrue("the outline", ((String) outline.get("outline")).contains("Hello"));
            Change set = Change.operation("set_block", Map.of("block", block, "seen", outline.get("revision"),
                    "settings", Map.of("text", "Hi & bye")));
            writer.write(List.of(set));
            fails(HonkException.RecordChanged.class, "an old revision", () -> writer.write(List.of(
                    Change.operation("set_block", Map.of("block", block, "seen", outline.get("revision"),
                            "settings", Map.of("text", "Lost"))))));
            equal("nothing is published", "record_not_found",
                    fails(REQUEST, "pages", () -> reader.content("pages")).code());

            List<Object> documents = List.of(made.get(2).get("document"), made.get(3).get("document"));
            Object hash = writer.dryRun(List.of(publish(documents, null, null))).content().orElseThrow().get(0)
                    .get("sha256");
            List<Change> publish = List.of(publish(documents, null, hash));
            fails(HonkException.Auth.class, "a writer publishes", () -> writer.write(publish));
            var done = admin.write(publish).content().orElseThrow().get(0);
            var pages = reader.content("pages");
            var last = (Map<?, ?>) ((List<?>) pages.answer().get("pages")).get(1);
            equal("the pages", List.of(Optional.empty(), done.get("version"), "index"),
                    List.of(pages.next(), pages.answer().get("version"), last.get("path")));
            isTrue("the HTML", ((String) last.get("html")).contains("<p>Hi &amp; bye</p>"));
            fails(REQUEST, "an unknown question", () -> reader.content("nothing"));
            fails(REQUEST, "an unknown member", () -> reader.content("pages", Map.of("paht", "index")));
            parts(admin, reader);
        }
    }

    /** The server gives at most 20 blocks that have the words. */
    private static void parts(Client admin, Client reader) {
        List<Change> many = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            many.add(page("page" + i, "same words"));
        }
        admin.write(many);
        List<Integer> sizes = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        Optional<Map<String, Object>> next = Optional.of(Map.of());
        while (next.isPresent()) {
            Map<String, Object> members = new HashMap<>(next.get());
            members.put("words", "same words");
            var part = reader.content("find", members);
            List<?> blocks = (List<?>) part.answer().get("blocks");
            blocks.forEach(block -> seen.add(((Map<?, ?>) block).get("block")));
            sizes.add(blocks.size());
            next = part.next();
        }
        equal("parts", List.of(List.of(20, 20, 5), 45), List.of(sizes, seen.size()));
    }

    /** Runs the examples about the website and about a note of one record. */
    @Test
    static void server_WebsiteExamples() throws Exception {
        try (RealServer server = new RealServer(true)) {
            String token = server.token("admin");
            String address = "http://127.0.0.1:" + server.port;
            try (Client admin = new Client(address, token)) {
                List<Change> first = new ArrayList<>(List.of(Change.operation("create_content", Map.of()),
                        Change.operation("create_memory", Map.of())));
                first.addAll(types());
                first.addAll(List.of(page("index", "Hello"), page("about", "Us")));
                admin.write(first);
                List<Object> documents = List.of(1, 2);
                Object hash = admin.dryRun(List.of(publish(documents, null, null))).content().orElseThrow().get(0)
                        .get("sha256");
                admin.write(List.of(publish(documents, null, hash)));
                var draft = (List<?>) admin.content("draft", Map.of("document", 1)).answer().get("blocks");
                admin.write(List.of(Change.operation("set_block", Map.of("block", ((Map<?, ?>) draft.get(0)).get("id"),
                        "seen", 1, "settings", Map.of("title", "Home")))));
            }
            equal("output", "/about true\n/ true\nindex changed\nversion 2\n"
                            + "Pays each invoice after the first reminder. [orders/1]\norders/1 start\n"
                            + "customers/1029 data\na note about\n",
                    ServerTest.runExamples(Files.createTempDirectory("examples"), address, token,
                            List.of("PagesExample", "PublishExample", "MemoryRecordExample")));
        }
    }
}
