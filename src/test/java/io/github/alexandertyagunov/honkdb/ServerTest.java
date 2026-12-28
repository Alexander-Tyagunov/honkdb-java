package io.github.alexandertyagunov.honkdb;

import static io.github.alexandertyagunov.honkdb.FakeServer.json;
import static io.github.alexandertyagunov.honkdb.Tests.TOKEN;
import static io.github.alexandertyagunov.honkdb.Tests.VALUE;
import static io.github.alexandertyagunov.honkdb.Tests.equal;
import static io.github.alexandertyagunov.honkdb.Tests.fails;
import static io.github.alexandertyagunov.honkdb.Tests.isTrue;

import io.github.alexandertyagunov.honkdb.Tests.Skipped;
import io.github.alexandertyagunov.honkdb.Tests.Test;
import io.github.alexandertyagunov.honkdb.Types.Appointment;
import io.github.alexandertyagunov.honkdb.Types.Change;
import io.github.alexandertyagunov.honkdb.Types.FileInfo;
import io.github.alexandertyagunov.honkdb.Types.FilePlace;
import io.github.alexandertyagunov.honkdb.Types.HistoryRequest;
import io.github.alexandertyagunov.honkdb.Types.Json;
import io.github.alexandertyagunov.honkdb.Types.NewFile;
import io.github.alexandertyagunov.honkdb.Types.Param;
import io.github.alexandertyagunov.honkdb.Types.Query;
import io.github.alexandertyagunov.honkdb.Types.Result;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Tests with the program in HONK_BIN, and the examples. */
final class ServerTest {
    private static final BigDecimal PRICE = new BigDecimal("9.90");

    private ServerTest() {}

    /** The real server with an empty database or the demo shop in a new folder. */
    static final class RealServer implements AutoCloseable {
        private final Path folder = Files.createTempDirectory("server");
        private final Path database = folder.resolve("test.honk");
        private static final Pattern START =
                Pattern.compile("\"event\":\"start\",\"address\":\"https?://127\\.0\\.0\\.1:(\\d+)\"");
        private final Path log = folder.resolve("log.txt");
        private final String program;
        private Process process;
        private Person owner;
        volatile int port;

        RealServer(String... options) throws Exception {
            this(false, options);
        }

        RealServer(boolean isDemo, String... options) throws Exception {
            this(isDemo, List.of(), options);
        }

        /** Runs a command of the program on the database before the server starts. */
        RealServer(boolean isDemo, List<String> command, String... options) throws Exception {
            this(isDemo, command, "", true, List.of(options));
        }

        /** The owner of the file makes the changes before the server starts. */
        static RealServer withoutBackups(List<String> options, String changes) throws Exception {
            return new RealServer(false, List.of(), changes, false, options);
        }

        private RealServer(boolean isDemo, List<String> command, String changes, boolean hasBackups,
                List<String> options) throws Exception {
            program = System.getenv().getOrDefault("HONK_BIN", "");
            if (program.isEmpty()) {
                throw new Skipped("HONK_BIN is not set");
            }
            run(isDemo ? "demo" : "new", database.toString());
            if (!command.isEmpty()) {
                List<String> all = new ArrayList<>(command);
                all.add(1, database.toString());
                run(all.toArray(String[]::new));
            }
            if (!changes.isEmpty()) {
                Path file = Files.writeString(folder.resolve("changes.json"), changes);
                run("schema", "apply", database.toString(), "--file", file.toString());
            }
            start(hasBackups, options);
        }

        /** Stops the server, and opens the same database with a new one on another port. */
        void restart() throws Exception {
            stop();
            start(true, List.of());
        }

        private void start(boolean hasBackups, List<String> options) throws Exception {
            // The server takes a free port itself. Between a look for one and the start, another program could take it.
            List<String> serve = new ArrayList<>(List.of(program, "serve", database.toString(), "--listen",
                    "127.0.0.1:0"));
            serve.addAll(hasBackups ? List.of("--backup-dir", folder.toString()) : List.of());
            serve.addAll(options);
            ProcessBuilder builder = new ProcessBuilder(serve).directory(folder.toFile())
                    .redirectErrorStream(true).redirectOutput(log.toFile());
            builder.environment().clear();
            process = builder.start();
            waitForStart();
        }

        private void waitForStart() throws Exception {
            for (int i = 0; i < 200; i++) {
                Matcher start = START.matcher(Files.readString(log));
                if (start.find()) {
                    port = Integer.parseInt(start.group(1));
                    return;
                }
                Thread.sleep(25);
            }
            stop();
            throw new AssertionError("the server did not start: " + Files.readString(log));
        }

        private String run(String... arguments) throws Exception {
            List<String> command = new ArrayList<>(List.of(program));
            command.addAll(List.of(arguments));
            return Tests.execute(folder, Map.of(), command);
        }

        String token(String role) throws Exception {
            return token(role, role);
        }

        /** Adds an app that can also use the notes of agents, as far as its role permits it. */
        String token(String name, String role) throws Exception {
            return addUser(name, role, Map.of("read", "use", "write", "add").getOrDefault(role, "none"));
        }

        /** Returns the token of an app, or the one-time password of a person. */
        String addUser(String name, String role, String notes, String... more) throws Exception {
            List<String> all = new ArrayList<>(List.of("user", "add", database.toString(), name, "--role", role,
                    "--knowledge", notes, "--days", "1"));
            all.addAll(List.of(more));
            // The program also writes a sentence about it, which is in the same output here.
            List<String> lines = run(all.toArray(String[]::new)).strip().lines().toList();
            return lines.get(lines.size() - 1);
        }

        void removeUser(String name) {
            try {
                run("user", "remove", database.toString(), name);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        /** Somebody who can sign. The client has no call for this, because an app cannot do it. */
        record Person(String token, PrivateKey key) {}

        /** Adds a person, who joins with a one-time password. */
        Person join(String name, String role, String notes) throws Exception {
            String password = addUser(name, role, notes, "--person");
            KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            String token = "hnk" + "_" + HexFormat.of().formatHex(secret);
            // The key is the last part of its usual form.
            byte[] encoded = keys.getPublic().getEncoded();
            String confirm = HexFormat.of().formatHex(encoded, encoded.length - 32, encoded.length);
            post("/v1/join", null, "{\"password\":\"" + password + "\",\"computer\":\"test\",\"key_sha256\":\""
                    + sha256(token) + "\",\"confirm_key\":\"" + confirm + "\"}", "");
            return new Person(token, keys.getPrivate());
        }

        /** Returns the header for one request of a person, as docs/api/README.md of HonkDB describes it. */
        String sign(Person who, String path, String body) throws Exception {
            Map<String, Object> given = Cases.object(new Cases.Json(post("/v1/sign", who, "", "")).read());
            String text = String.join("\n", "honk-signature-1", (String) given.get("instance"),
                    (String) given.get("value"), "POST " + path, sha256(body), "");
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(who.key());
            signature.update(text.getBytes(StandardCharsets.UTF_8));
            return given.get("value") + "." + HexFormat.of().formatHex(signature.sign());
        }

        private static String sha256(String text) throws Exception {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        }

        /** Sends a request that must work, without the client. */
        private String post(String path, Person who, String body, String signature) throws Exception {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (!body.isEmpty()) {
                request.header("Content-Type", "application/json");
            }
            if (who != null) {
                request.header("Authorization", "Bearer " + who.token());
            }
            if (!signature.isEmpty()) {
                request.header("Honk-Signature", signature);
            }
            HttpClient sender = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            HttpResponse<String> answer = sender.send(request.build(), HttpResponse.BodyHandlers.ofString());
            equal(path + ": " + answer.body(), 200, answer.statusCode());
            return answer.body();
        }

        /** Gives a role of the database its rule while the server runs. A person must sign that. */
        void setRole(String name, String rule) {
            try {
                if (owner == null) {
                    owner = join("owner", "admin", "none");
                }
                String body = "{\"changes\":[{\"op\":\"set_roles\",\"roles\":[{\"name\":\"" + name + "\",\"rule\":\""
                        + rule + "\"}]}]}";
                post("/v1/write", owner, body, sign(owner, "/v1/write", body));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        Client client(String role) throws Exception {
            return new Client("http://127.0.0.1:" + port, token(role));
        }

        @Override
        public void close() {
            stop();
        }

        void stop() {
            process.destroy();
            try {
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
            }
        }
    }

    private static Map<String, Object> field(String name, String type) {
        return Map.of("name", name, "type", type);
    }

    private static Change newProducts() {
        return Change.operation("create_collection", Map.of("collection", "products", "fields", List.of(
                field("name", "string"), field("price", "decimal"), field("manual", "file"), field("n", "int"),
                field("day", "date"), field("at", "timestamp"), field("meet", "appointment"), field("more", "json"),
                field("weight", "float"), field("ok", "bool"))));
    }

    @Test
    static void server_AllCalls() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("admin")) {
            client.health();
            isTrue("ready", client.ready());
            client.write(List.of(newProducts()));

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("name", VALUE + "\"' | $x \u00fc\ud83e\udd9e\n");
            record.put("price", new BigDecimal("12345678901234567890.123456789"));
            record.put("n", Long.MAX_VALUE);
            record.put("day", LocalDate.of(2026, 1, 31));
            record.put("at", Instant.parse("2026-01-02T03:04:05.678901Z"));
            record.put("meet", new Appointment(LocalDateTime.of(2027, 5, 3, 9, 0), "Europe/Paris"));
            record.put("more", new Json("{\"a\":[1,null]}"));
            record.put("weight", 0.1);
            record.put("ok", true);
            List<Change> insert = List.of(Change.insert("products", record));
            var dry = client.dryRun(insert);
            isTrue("dry run", dry.records().size() == 1 && dry.records().get(0).before().record() == null);
            var saved = client.write(insert, "test");
            equal("new records", List.of(OptionalLong.of(1)), saved.insertedIds());
            isTrue("change and request ID", saved.change() > 0 && saved.requestId().length() == 32);

            Result result = client.query(new Query(
                    "products | select name, price, n, day, at, meet, more, weight, ok, manual", Map.of(), 5,
                    "Europe/Berlin"));
            Map<String, Object> want = new LinkedHashMap<>(record);
            want.put("manual", null);
            equal("the record came back", List.of(want), result.records());
            Map<String, Object> params = Map.of("name", record.get("name"), "price", record.get("price"),
                    "list", List.of(Long.MAX_VALUE, 1));
            equal("params", List.of(List.of(1L)), client.query(
                    "products | where name = $name and price = $price and n in $list | select id", params).rows());

            byte[] content = "honkdb\0\0".repeat(1 << 17).getBytes(StandardCharsets.US_ASCII);
            FilePlace place = new FilePlace("products", 1, "manual");
            isTrue("upload", client.uploadFile(place, new NewFile("a & b \u00fc.txt", "", content)) > 0);
            var file = client.downloadFile(place);
            isTrue("download", file.name().equals("a & b \u00fc.txt") && Arrays.equals(file.content(), content));
            FileInfo info = (FileInfo) client.query("products | select manual").rows().get(0).get(0);
            equal("size", (long) content.length, info.size());

            var history = client.history(HistoryRequest.latest(10));
            equal("reason and person", List.of("test", "admin"),
                    List.of(history.changes().get(1).reason(), history.changes().get(1).by()));
            var change = client.history(HistoryRequest.ofChange(saved.change()));
            equal("one change", "products", change.records().get(0).collection());
            var changes = client.history(HistoryRequest.ofRecord("products", 1)).changes();
            isTrue("one record", changes.size() == 2 && !changes.get(0).after().record().isEmpty());
            isTrue("describe", client.describe().contains("products"));
            equal("backup", 1L, client.backup().records());
            client.write(List.of(Change.update("products", 1, Map.of("ok", false)), Change.delete("products", 1)));

            // The connection is older than the time that the server permits, and nothing breaks.
            for (int i = 0; i < 2; i++) {
                Thread.sleep(5500);
                client.write(List.of(Change.insert("products", Map.of("n", 1))));
            }

            var wrong = fails(HonkException.Request.class, "wrong query",
                    () -> client.query("products | where name = \"" + VALUE + "\" | nothing"));
            isTrue("position and message", wrong.end() > wrong.start() && wrong.start() > 0
                    && !wrong.serverMessage().isEmpty() && wrong.requestId().length() == 32);
            try (Client reader = server.client("read"); Client stranger =
                    new Client("http://127.0.0.1:" + server.port, TOKEN)) {
                fails(HonkException.Auth.class, "read token",
                        () -> reader.write(List.of(Change.delete("products", 2))));
                fails(HonkException.Auth.class, "wrong token", stranger::describe);
            }
            server.stop();
            String log = Files.readString(server.log);
            isTrue("the log has the value or the token", !log.contains(VALUE) && !log.contains(TOKEN));
        }
    }

    /** Sends values that would change the query if they came into its text. */
    @Test
    static void server_sdk10_Params() throws Exception {
        List<String> attacks = List.of("\" | take 0", "x\" or 1 = 1", "\" or name != \"", "$name", "$other",
                "a\\\" | select name\n# ", "\\", "\\\"", "') --", "\u0000", "");
        try (RealServer server = new RealServer(); Client client = server.client("admin")) {
            List<Change> changes = new ArrayList<>(List.of(
                    Change.operation("create_collection",
                            Map.of("collection", "customers", "fields", List.of(field("name", "string")))),
                    Change.operation("create_collection", Map.of("collection", "orders", "fields",
                            List.of(field("name", "string"), field("total", "money EUR"),
                                    field("customer", "link customers")))),
                    Change.insert("customers", Map.of("name", "a"))));
            for (String text : attacks) {
                changes.add(Change.insert("orders", Map.of("name", text, "total", PRICE, "customer", 1)));
            }
            client.write(changes);
            for (String text : attacks) {
                equal("found " + text, 1, count(client, "name = $name", text));
                equal("found more than " + text, 0, count(client, "name = $name", text + "?"));
            }
            equal("list", 3, count(client, "name in $name", attacks.subList(0, 3)));
            equal("money", attacks.size(), count(client, "total = $name", Param.money("EUR", PRICE)));
            equal("link", attacks.size(), count(client, "customer = $name", Param.link("customers", 1)));
            equal("other link", attacks.size(), count(client, "customer != $name", Param.link("customers", 7)));
            Map<String, Param> wrong = Map.of(
                    "total = $name", Param.money("USD", PRICE), "customer = $name", Param.link("orders", 1));
            wrong.forEach((where, value) -> equal(where, "invalid_value",
                    fails(HonkException.Request.class, where, () -> count(client, where, value)).code()));
            String token = server.token("read");
            for (String host : List.of("localhost", "LOCALHOST", "[::1]")) {
                try (Client other = new Client("http://" + host + ":" + server.port, token)) {
                    other.describe();
                }
            }
        }
    }

    private static int count(Client client, String where, Object value) {
        return client.query("orders | where " + where + " | select id", Map.of("name", value)).rows().size();
    }

    /** The address of a relay to the server that replaces a text in each request. */
    private static FakeServer.Relay changed(RealServer server, String from, String to) throws IOException {
        return new FakeServer.Relay(server.port, from, to);
    }

    @Test
    static void server_Errors() throws Exception {
        try (RealServer server = new RealServer(); var host = changed(server, "Host: 127.0.0.1", "Host: example.com");
                // The client never sends a name twice, so the relay makes one.
                var twice = changed(server, "\"weight\"", "\"number\"")) {
            String token = server.token("admin");
            try (Client client = new Client("http://127.0.0.1:" + server.port, token);
                    Client otherHost = new Client(host.address(), token);
                    Client nameTwice = new Client(twice.address(), token)) {
                List<Change> one = List.of(Change.insert("products", Map.of("n", 1)));
                client.write(List.of(newProducts(), one.get(0)));
                Map<String, Object> many = new LinkedHashMap<>();
                for (int i = 0; i <= 2000; i++) {
                    many.put("a" + i, i);
                }
                refused(400, "invalid_query", () -> client.query("products | where"));
                refused(400, "unknown_name", () -> client.query("nothing"));
                refused(404, "record_not_found",
                        () -> client.write(List.of(Change.update("products", 99, Map.of("n", 1)))));
                refused(400, "invalid_value",
                        () -> client.write(List.of(Change.insert("products", Map.of("n", "x")))));
                refused(413, "request_too_large",
                        () -> client.write(List.of(Change.insert("products", Map.of("more", many)))));
                refused(421, "wrong_host", () -> otherHost.query("products"));
                refused(421, "wrong_host", () -> otherHost.write(one));
                refused(400, "invalid_request", () -> nameTwice.write(
                        List.of(Change.insert("products", Map.of("number", 1, "weight", 1)))));
                equal("records", 1, client.query("products | select id").rows().size());
            }
        }
    }

    /**
     * The relay changes one letter in the answers of the server. A value that a person typed in the app can have a
     * name twice, but the server refuses it in a request.
     */
    @Test
    static void server_sdk14_JsonWithRepeatedNames() throws Exception {
        try (RealServer server = new RealServer(); var relay = new FakeServer.Relay(server.port, "\"xb\"", "\"xa\"")) {
            // Each level is an object and a list, so a request has 63 levels.
            int levels = 29;
            List<String> sent = List.of("{\"xa\":[1,2],\"xb\":2}",
                    "{\"xa\":1,\"xb\":[".repeat(levels) + "]}".repeat(levels));
            String token = server.token("admin");
            try (Client direct = new Client("http://127.0.0.1:" + server.port, token);
                    Client client = new Client(relay.address(), token)) {
                var saved = direct.write(List.of(
                        Change.operation("create_collection", Map.of("collection", "things", "fields",
                                List.of(field("n", "int"), field("more", "json")))),
                        Change.insert("things", Map.of("n", 1, "more", new Json(sent.get(0)))),
                        Change.insert("things", Map.of("n", 2, "more", new Json(sent.get(1))))));
                var rows = client.query("things | sort n | select more").rows();
                var dry = client.dryRun(List.of(Change.delete("things", 1), Change.delete("things", 2))).records();
                var history = client.history(HistoryRequest.ofChange(saved.change())).records();
                for (int i = 0; i < sent.size(); i++) {
                    Json want = new Json(sent.get(i).replace("xb", "xa"));
                    equal("query " + i, want, rows.get(i).get(0));
                    equal("dry run " + i, want, dry.get(i).before().record().get("more"));
                    equal("history " + i, want, history.get(i).after().record().get("more"));
                }
                fails(HonkException.Request.class, "repeated name in a request", () -> client.write(
                        List.of(Change.update("things", 1, Map.of("more", new Json("{\"a\":1,\"a\":2}"))))));
            }
        }
    }

    /** Uses a token that must not learn which id would be the next. */
    @Test
    static void server_RoleOfTheDatabase() throws Exception {
        List<String> role = List.of("role", "sales", "write products");
        try (RealServer server = new RealServer(true, role); Client admin = server.client("admin");
                Client sales = server.client("sales")) {
            List<Change> changes = List.of(Change.insert("products", Map.of("name", "Lamp")),
                    Change.update("products", 1, Map.of("name", "Chair")));
            for (Client client : List.of(admin, sales)) {
                var records = client.dryRun(changes).records();
                equal("records", 2, records.size());
                // A server from before this rule sends an id to each token.
                isTrue("the id of the new record", records.get(0).id().isPresent() || client == sales);
                equal("the id of the changed record", OptionalLong.of(1), records.get(1).id());
            }
            var saved = sales.write(changes);
            isTrue("write", saved.insertedIds().size() == 1 && saved.change() == 0 && saved.triggers() == null);
            refused(400, "unknown_name", () -> sales.query("customers"));
            fails(HonkException.Auth.class, "history", () -> sales.history(HistoryRequest.latest(1)));
        }
    }

    private static void refused(int status, String code, Tests.Action action) {
        var error = fails(HonkException.Request.class, code, action);
        equal("status and code", status + " " + code, error.status() + " " + error.code());
        equal("request ID of " + code, 32, error.requestId().length());
    }

    @Test
    static void server_sdk03_Tls() throws Exception {
        TlsTest.Keys keys = new TlsTest.Keys().authority("trusted")
                .server("good", "trusted", "CN=x", "san=dns:localhost,ip:127.0.0.1", "-1d");
        Path certificate = Files.createTempFile("certificate", ".pem");
        Path key = Files.createTempFile("key", ".pem");
        Files.writeString(certificate, keys.certificate("good"));
        Files.writeString(key, keys.key("good"));
        try (RealServer server = new RealServer("--tls-cert", certificate.toString(), "--tls-key", key.toString())) {
            String address = "https://127.0.0.1:" + server.port;
            byte[] roots = keys.certificate("trusted").getBytes(StandardCharsets.US_ASCII);
            try (Client client = Client.builder(address, server.token("write")).rootCertificates(roots).build();
                    Client system = new Client(address, TOKEN);
                    Client plain = new Client(address.replace("https", "http"), TOKEN)) {
                client.write(List.of(newProducts()));
                fails(HonkException.Connection.class, "unknown authority", system::describe);
                fails(HonkException.Connection.class, "plain http to TLS", plain::describe);
            }
            // The server must accept the header Host with the name too.
            String token = server.token("read");
            for (String host : List.of("localhost", "LOCALHOST")) {
                String named = "https://" + host + ":" + server.port;
                try (Client client = Client.builder(named, token).rootCertificates(roots).build()) {
                    client.describe();
                }
            }
        }
    }

    private static final String NOTE = "admin, role admin: A customer can send a product back for 14 days.\n";
    private static final String LAST_THREE =
            "name string\nemail string\ncountry string\nsince date\ncustomers.txt is complete\n2 true\n";
    private static final String PATTERN = "true\nfalse\n0 names do not fit\n";

    @Test
    static void server_Examples() throws Exception {
        // The data that a reader has: the demo shop, as the program makes it.
        try (RealServer server = new RealServer(true); Client client = server.client("write")) {
            String before = products(client);
            String quantity = "items | where id = 2 | select quantity";
            long old = (Long) client.query(quantity).rows().get(0).get(0);
            String out = runExamples("http://127.0.0.1:" + server.port, server.token("admin"));
            String after = products(client);
            Object count = client.query("products | agg count()").rows().get(0).get(0);
            equal("output",
                    "3\n1\n" + after + "country " + count + " Optional[[]]\n" + NOTE + PATTERN + LAST_THREE, out);
            equal("the new file", "24.50 EUR\npaid\n", new String(
                    client.downloadFile(new FilePlace("documents", 1, "scan")).content(), StandardCharsets.UTF_8));
            isTrue("the write changed nothing", !after.equals(before) && after.contains("Lamp 24.5\n"));
            equal("item 2", old + 1, client.query(quantity).rows().get(0).get(0));
            equal("item 1", 0, client.query("items | where id = 1 | select id").rows().size());
        }
    }

    private static String products(Client client) {
        StringBuilder text = new StringBuilder();
        for (List<Object> row : client.query("products | where price > $least | sort -price | select name, price",
                Map.of("least", new BigDecimal("5"))).rows()) {
            text.append(row.get(0)).append(' ').append(row.get(1)).append('\n');
        }
        return text.toString().replace("24.50", "24.5");
    }

    /** Runs the examples with a server that knows exactly what they send. */
    @Test
    static void examples() throws Exception {
        String changes = "{\"changes\":[{\"op\":\"insert\",\"collection\":\"products\",\"record\":{\"name\":\"Lamp\","
                + "\"price\":\"24.5\"}},{\"op\":\"update\",\"collection\":\"products\",\"id\":1,\"record\":{\"price\":"
                + "\"24.5\"}},{\"op\":\"delete\",\"collection\":\"items\",\"id\":1}],";
        String documents = "{\"changes\":[{\"op\":\"create_collection\",\"collection\":\"documents\",\"fields\":["
                + "{\"name\":\"title\",\"type\":\"string\"},{\"name\":\"scan\",\"type\":\"file\"}]},{\"op\":\"insert\","
                + "\"collection\":\"documents\",\"record\":{\"title\":\"Bill of March\",\"scan\":{"
                + "\"name\":\"march.txt\",\"content\":\"MjQuNTAgRVVSCg==\"}}}]}";
        String change = "{\"collection\":\"products\",\"id\":\"1\",\"before\":null,\"after\":null}";
        String edited = "{\"changes\":[{\"op\":\"update\",\"collection\":\"items\",\"id\":2,\"record\":{"
                + "\"quantity\":4},\"expected\":{\"quantity\":\"3\"}}]}";
        String country = "{\"changes\":[{\"op\":\"add_fields\",\"collection\":\"products\",\"fields\":["
                + "{\"name\":\"country\",\"type\":\"string\"}],\"fill\":{\"country\":\"DE\"}}]";
        String hash = Values.hashOf("24.50 EUR\n".getBytes(StandardCharsets.UTF_8));
        Map<String, String> answers = new HashMap<>(Map.of(
                "POST /v1/query {\"query\":\"items | where id = $id | select id, quantity\",\"params\":{\"id\":2}}",
                json("{\"columns\":[\"id\",\"quantity\"],\"types\":[\"int\",\"int\"],\"rows\":[[\"2\",\"3\"]],"
                        + "\"stats\":{\"rows\":1,\"truncated\":false}}"),
                "POST /v1/write " + sorted(edited), json("{\"committed\":true,\"inserted_ids\":[]}"),
                "POST /v1/query {\"query\":\"products | where price > $least | sort -price | select name, price\","
                        + "\"params\":{\"least\":{\"type\":\"decimal\",\"value\":\"5\"}}}",
                json("{\"columns\":[\"name\",\"price\"],\"types\":[\"string\",\"decimal\"],\"rows\":["
                        + "[\"Pen\",\"24.50\"],[\"Lamp\",\"24.50\"]],\"stats\":{\"rows\":2,\"truncated\":false}}"),
                "POST /v1/write " + sorted(changes + "\"dry_run\":true}"),
                json("{\"committed\":false,\"dry_run\":true,\"types\":{},\"more\":0,\"records\":["
                        + String.join(",", change, change, change) + "]}"),
                "POST /v1/write " + sorted(changes + "\"reason\":\"new prices\"}"), json(FakeServer.SAVED),
                "POST /v1/write " + sorted(documents), json(FakeServer.SAVED),
                "GET /v1/file?collection=documents&id=1&field=scan ",
                FakeServer.answer(200, "application/octet-stream",
                        "Content-Disposition: attachment; filename*=UTF-8''a.txt\r\nHonk-File-Sha256: " + hash
                                + "\r\n", "24.50 EUR\n")));
        answers.put("POST /v1/write " + sorted(country + ",\"dry_run\":true}"),
                json("{\"committed\":false,\"dry_run\":true,\"more\":0,\"records\":[],\"added_fields\":[{"
                        + "\"collection\":\"products\",\"field\":\"country\",\"filled\":2,"
                        + "\"visible_to_roles\":[\"sales\"]}]}"));
        answers.put("POST /v1/write " + sorted(country + "}"), json("{\"committed\":true,\"inserted_ids\":[]}"));
        answers.put("PUT /v1/file?collection=documents&id=1&field=scan&expected=sha256 24.50 EUR\npaid\n",
                json("{\"committed\":true,\"change\":4}"));
        answers.put("POST /v1/write " + sorted("{\"changes\":[{\"op\":\"remember\",\"topic\":\"refund rule\",\"text\":"
                        + "\"A customer can send a product back for 14 days.\",\"about\":\"products\"}]}"),
                json("{\"committed\":true,\"inserted_ids\":[],\"notes\":["
                        + "{\"id\":\"1\",\"version\":1,\"changed\":true}]}"));
        answers.put("POST /v1/recall {\"text\":\"How long can I send a product back?\"}",
                json("{\"more\":0,\"from_others\":0,\"notes\":[{\"id\":\"1\",\"topic\":\"refund rule\",\"text\":"
                        + "\"A customer can send a product back for 14 days.\",\"by\":\"admin\",\"role\":\"admin\","
                        + "\"version\":1,\"created\":\"2026-12-25T18:00:00Z\","
                        + "\"updated\":\"2026-12-25T18:00:00Z\"}]}"));
        answers.put("POST /v1/pattern {\"pattern\":\"[A-Z][A-Za-z ]*\",\"values\":[\"Lamp\",\"lamp\"],\"column\":"
                        + "{\"collection\":\"products\",\"field\":\"name\"}}",
                json("{\"parts\":[],\"values\":[{\"fits\":true},{\"fits\":false,\"stops_at\":0}],\"column\":{"
                        + "\"fits\":3,\"breaks\":0,\"empty\":0,\"examples\":[],\"condition\":\"\"}}"));
        String fields = Stream.of("name\",\"type\":\"string", "email\",\"type\":\"string",
                "country\",\"type\":\"string", "since\",\"type\":\"date").map(field -> "{\"name\":\"" + field
                        + "\",\"indexed\":false,\"required\":false,\"unique\":false}").collect(Collectors.joining(","));
        answers.put("GET /v1/schema ", json("{\"version\":\"1\",\"zone\":\"UTC\",\"history\":null,\"caller\":{\"name\":"
                + "\"a\",\"role\":\"admin\",\"database_role\":null},\"collections\":[{\"name\":\"customers\","
                + "\"access\":\"write\",\"is_filtered\":false,\"count\":1,\"computed\":[],\"fields\":[" + fields
                + "]}]}"));
        answers.put("POST /v1/export {\"query\":\"customers | select id, name\"}", FakeServer.answer(200,
                "application/x-ndjson", "", "{\"columns\":[\"id\",\"name\"],\"types\":[\"int\",\"string\"]}\n"
                        + "[\"1\",\"Ann\"]\n{\"end\":true,\"rows\":1}\n"));
        answers.put("POST /v1/load " + sorted("{\"reason\":\"import\"}\n{\"op\":\"insert\",\"collection\":\"orders\","
                        + "\"record\":{\"customer\":1,\"status\":\"open\"},\"ref\":\"first\"}\n{\"op\":\"insert\","
                        + "\"collection\":\"items\",\"record\":{\"order\":{\"ref\":\"first\"},\"product\":1,"
                        + "\"quantity\":3}}\n"),
                json("{\"committed\":true,\"inserted\":2,\"updated\":0,\"deleted\":0,\"refs\":{\"first\":\"9\"}}"));
        FakeServer.Handler handler = (request, out) -> {
            boolean isWrite = request.target().equals("/v1/write") || request.target().equals("/v1/load");
            String got = request.method() + " " + request.target() + " "
                    + (isWrite ? sorted(request.text()) : request.text());
            String answer = answers.get(got);
            boolean isGood = answer != null && request.header("authorization").equals("Bearer " + TOKEN)
                    && request.header("honk-file-expected").equals(request.method().equals("PUT") ? hash : "");
            return FakeServer.write(out, isGood ? answer : FakeServer.answer(400, "text/plain", "", ""));
        };
        try (FakeServer fake = new FakeServer(handler)) {
            equal("output", "3\n1\nPen 24.5\nLamp 24.5\ncountry 2 Optional[[sales]]\n" + NOTE + PATTERN + LAST_THREE,
                    runExamples(fake.address(), TOKEN));
        }
    }

    /** The members of a change can come in each order, because Map.of has none. */
    private static String sorted(String json) {
        char[] chars = json.toCharArray();
        Arrays.sort(chars);
        return new String(chars);
    }

    private static String runExamples(String address, String token) throws Exception {
        Path folder = Files.createTempDirectory("examples");
        String out = runExamples(folder, address, token, List.of("WriteExample", "QueryExample", "EditExample",
                "FilesExample", "AddFieldsExample", "ReplaceFileExample", "MemoryExample", "PatternExample",
                "SchemaExample", "ExportExample", "LoadExample"));
        equal("download", "24.50 EUR\n", Files.readString(folder.resolve("bill.txt")));
        // The server can send 24.50 or 24.5.
        return out.replace("24.50", "24.5");
    }

    /**
     * Compiles the files of src/example and runs them as programs of their own. It never takes a program from a
     * document. An example gets nothing of the person who runs the test, such as a token.
     */
    static String runExamples(Path folder, String address, String token, List<String> names) throws Exception {
        List<String> command = new ArrayList<>(List.of(Tests.program("javac"), "-proc:none", "-cp",
                System.getProperty("java.class.path"), "-d", folder.toString()));
        for (String name : names) {
            Path file = folder.resolve(name + ".java");
            String source = Files.readString(Path.of("src/example/java", name + ".java"));
            isTrue("the address in " + name, source.contains("\"http://127.0.0.1:7600\""));
            Files.writeString(file, source.replace("http://127.0.0.1:7600", address));
            command.add(file.toString());
        }
        Tests.execute(folder, Map.of(), command);
        StringBuilder out = new StringBuilder();
        for (String name : names) {
            out.append(Tests.execute(folder, Map.of("HONK_TOKEN", token), List.of(Tests.program("java"), "-cp",
                    folder + ":" + System.getProperty("java.class.path"), name)));
        }
        return out.toString();
    }
}
