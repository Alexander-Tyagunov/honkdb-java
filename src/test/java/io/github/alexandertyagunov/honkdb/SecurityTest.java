package io.github.alexandertyagunov.honkdb;

import static io.github.alexandertyagunov.honkdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.honkdb.ContractTest.PLACE;
import static io.github.alexandertyagunov.honkdb.FakeServer.answer;
import static io.github.alexandertyagunov.honkdb.FakeServer.json;
import static io.github.alexandertyagunov.honkdb.FakeServer.write;
import static io.github.alexandertyagunov.honkdb.Tests.ID;
import static io.github.alexandertyagunov.honkdb.Tests.TOKEN;
import static io.github.alexandertyagunov.honkdb.Tests.VALUE;
import static io.github.alexandertyagunov.honkdb.Tests.equal;
import static io.github.alexandertyagunov.honkdb.Tests.fails;
import static io.github.alexandertyagunov.honkdb.Tests.isTrue;
import static io.github.alexandertyagunov.honkdb.Tests.noMarks;

import io.github.alexandertyagunov.honkdb.Loads.LoadDryRun;
import io.github.alexandertyagunov.honkdb.Loads.LoadOptions;
import io.github.alexandertyagunov.honkdb.Loads.LoadResult;
import io.github.alexandertyagunov.honkdb.Memory.NewNote;
import io.github.alexandertyagunov.honkdb.Memory.Note;
import io.github.alexandertyagunov.honkdb.Memory.RecallRequest;
import io.github.alexandertyagunov.honkdb.Memory.RecallStep;
import io.github.alexandertyagunov.honkdb.Memory.Recalled;
import io.github.alexandertyagunov.honkdb.Memory.Vector;
import io.github.alexandertyagunov.honkdb.Patterns.PatternColumn;
import io.github.alexandertyagunov.honkdb.Patterns.PatternExample;
import io.github.alexandertyagunov.honkdb.Patterns.PatternPart;
import io.github.alexandertyagunov.honkdb.Patterns.PatternRequest;
import io.github.alexandertyagunov.honkdb.Patterns.PatternResult;
import io.github.alexandertyagunov.honkdb.Schemas.Schema;
import io.github.alexandertyagunov.honkdb.Schemas.SchemaCaller;
import io.github.alexandertyagunov.honkdb.Schemas.SchemaCheck;
import io.github.alexandertyagunov.honkdb.Schemas.SchemaCollection;
import io.github.alexandertyagunov.honkdb.Schemas.SchemaComputed;
import io.github.alexandertyagunov.honkdb.Schemas.SchemaField;
import io.github.alexandertyagunov.honkdb.Tests.Test;
import io.github.alexandertyagunov.honkdb.Types.Appointment;
import io.github.alexandertyagunov.honkdb.Types.Backup;
import io.github.alexandertyagunov.honkdb.Types.Change;
import io.github.alexandertyagunov.honkdb.Types.Defaults;
import io.github.alexandertyagunov.honkdb.Types.DryRunResult;
import io.github.alexandertyagunov.honkdb.Types.FileInfo;
import io.github.alexandertyagunov.honkdb.Types.FilePlace;
import io.github.alexandertyagunov.honkdb.Types.History;
import io.github.alexandertyagunov.honkdb.Types.HistoryEntry;
import io.github.alexandertyagunov.honkdb.Types.Json;
import io.github.alexandertyagunov.honkdb.Types.NewFile;
import io.github.alexandertyagunov.honkdb.Types.Param;
import io.github.alexandertyagunov.honkdb.Types.Query;
import io.github.alexandertyagunov.honkdb.Types.RecordChange;
import io.github.alexandertyagunov.honkdb.Types.Renamed;
import io.github.alexandertyagunov.honkdb.Types.Result;
import io.github.alexandertyagunov.honkdb.Types.State;
import io.github.alexandertyagunov.honkdb.Types.Stats;
import io.github.alexandertyagunov.honkdb.Types.StoredFile;
import io.github.alexandertyagunov.honkdb.Types.WriteResult;
import java.io.ByteArrayInputStream;
import java.io.ObjectInputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** The names of the tests have the IDs of the rules in docs/security/rules.md. */
final class SecurityTest {
    private static final Class<HonkException.Config> CONFIG = HonkException.Config.class;
    private static final Class<HonkException.Request> REQUEST = HonkException.Request.class;

    private SecurityTest() {}

    @Test
    static void sdk01_sdk08_Addresses() {
        for (String good : List.of("https://db.example.com", "https://db.example.com/", "https://db.example.com:7600",
                "https://[2001:db8::1]:1", "https://localhost", "https://localhost.", "http://127.0.0.1:7600",
                "http://127.9.9.9", "http://[::1]:7600", "http://localhost:7600", "http://LOCALHOST:7600")) {
            new Client(good, "x").close();
        }
        for (String bad : List.of("", "db.example.com", "ftp://127.0.0.1", "HTTPS//x", "https://", "https://:7600",
                "https:127.0.0.1", "http://db.example.com", "http://localhost.example.com",
                "http://127.0.0.1.example.com", "http://localhost.", "http://localhost.:7600", "http://a.localhost",
                "http://localhost.localdomain", "http://LOCALHOST.evil", "http://0.0.0.0", "http://[::]",
                "http://10.0.0.1", "http://127.0.0.256", "http://127.0.0.01", "http://[::ffff:127.0.0.1]",
                "http://127.1", "http://2130706433", "http://0x7f.0.0.1", "http://[::1%25lo0]",
                "https://" + VALUE + "@db.example.com", "https://user:" + VALUE + "@db.example.com",
                "https://@db.example.com", "http://127.0.0.1@evil.example.com",
                "http://evil.example.com#@127.0.0.1", "https://db.example.com?token=" + VALUE,
                "https://db.example.com?", "https://db.example.com#" + VALUE, "https://db.example.com/" + VALUE,
                "https://db.example.com/..", "https://db.example.com:0", "https://db.example.com:65536",
                "https://db.example.com:x", "https://db_.example.com", "https://db.example.com\r\nX: y",
                "https://db.example.com\n", "https://exa mple.com", "https://b\u00fccher.example")) {
            var error = fails(CONFIG, bad, () -> new Client(bad, TOKEN));
            isTrue("the error shows the address", bad.length() < 12 || !error.getMessage().contains(bad));
        }
        fails(CONFIG, "no address", () -> new Client(null, TOKEN));
    }

    private record Localhost(String address, String header, boolean hasFirst, boolean hasSecond, int first,
            int second) {}

    @Test
    static void sdk02_AddressOfLocalhost() throws Exception {
        TlsTest.Keys keys = new TlsTest.Keys().authority("trusted")
                .server("good", "trusted", "CN=x", "san=dns:localhost,ip:127.0.0.1,ip:::1", "-1d");
        byte[] roots = keys.certificate("trusted").getBytes(StandardCharsets.US_ASCII);
        for (Localhost row : List.of(
                new Localhost("http://localhost", "127.0.0.1", true, true, 1, 0),
                new Localhost("http://LocalHost", "127.0.0.1", true, true, 1, 0),
                new Localhost("http://localhost", "", false, true, 0, 0),
                new Localhost("http://127.0.0.1", "", false, true, 0, 0),
                new Localhost("http://[::1]", "[::1]", true, true, 0, 1),
                new Localhost("http://[::1]", "", true, false, 0, 0),
                new Localhost("https://localhost", "localhost", true, true, 1, 0),
                new Localhost("https://LocalHost", "LocalHost", true, true, 1, 0),
                new Localhost("https://localhost", "", false, true, 0, 0),
                new Localhost("https://127.0.0.1", "", false, true, 0, 0),
                new Localhost("https://[::1]", "[::1]", true, true, 0, 1),
                new Localhost("https://[::1]", "", true, false, 0, 0))) {
            boolean isTls = row.address.startsWith("https:");
            List<ServerSocket> listeners = FakeServer.listenOnBoth(
                    isTls ? (address, number) -> keys.listenAt("good", address, number) : FakeServer::listen);
            int port = listeners.get(0).getLocalPort();
            AtomicReference<String> host = new AtomicReference<>("");
            FakeServer.Handler handler = (request, out) -> {
                host.set(request.header("host"));
                return write(out, FakeServer.text("ok"));
            };
            try (FakeServer first = new FakeServer(listeners.get(0), handler);
                    FakeServer second = new FakeServer(listeners.get(1), handler);
                    Socket missing = row.hasFirst ? row.hasSecond ? null : second.refuse() : first.refuse();
                    Client client = Client.builder(row.address + ":" + port, TOKEN).rootCertificates(roots).build()) {
                isTrue("the port is kept", missing == null || missing.isBound());
                if (row.header.isEmpty()) {
                    fails(HonkException.Connection.class, row.toString(), client::describe);
                } else {
                    client.describe();
                    equal("the header Host", row.header + ":" + port, host.get());
                }
                equal(row.toString(), List.of(row.first, row.second),
                        List.of(first.connections.get(), second.connections.get()));
            }
        }
    }

    @Test
    static void sdk04_Redirect() throws Exception {
        try (FakeServer second = FakeServer.sending(FakeServer.text("ok"))) {
            for (int status : new int[] {300, 301, 302, 303, 304, 307, 308}) {
                String answer = answer(status, "text/plain", "Location: " + second.address() + "/v1/describe\r\n", "");
                try (FakeServer first = FakeServer.sending(answer);
                        Client client = new Client(first.address(), TOKEN)) {
                    fails(HonkException.Protocol.class, "read " + status, client::describe);
                    fails(HonkException.UnknownOutcome.class, "write " + status, () -> client.write(INSERT));
                }
            }
            equal("the second server got a request", 0, second.connections.get());
        }
    }

    @Test
    static void sdk06_sdk07_NoTokenOrValueInText() throws Exception {
        Client.Builder builder = Client.builder("https://db.example.com", TOKEN);
        noMarks("builder", builder);
        try (Client client = builder.build()) {
            noMarks("client", client);
        }
        String body = "{\"error\":{\"code\":\"some_code\",\"detail\":\"" + VALUE + "\",\"message\":\""
                + VALUE + " " + TOKEN + "\",\"hint\":\"" + VALUE + "\",\"start\":4,\"end\":6,\"position\":3}}";
        var server = HonkException.Server.class;
        var auth = HonkException.Auth.class;
        for (Map.Entry<Integer, Class<? extends HonkException>> row : Map.of(400, REQUEST, 401, auth, 403, auth,
                404, REQUEST, 409, REQUEST, 413, REQUEST, 500, server, 507, server).entrySet()) {
            String answer = answer(row.getKey(), "application/json", "Honk-Request-Id: " + ID + "\r\n", body);
            AtomicReference<String> token = new AtomicReference<>();
            FakeServer.Handler handler = (request, out) -> {
                token.set(request.header("authorization"));
                return write(out, answer);
            };
            // Each answer has the same ID, and a client that uses a connection again refuses that.
            try (FakeServer fake = new FakeServer(handler);
                    Client client = Client.builder(fake.address(), TOKEN).reuseConnections(false).build()) {
                // The server counts bytes: each of the first two chars has 2.
                HonkException error = fails(row.getValue(), "query", () -> client.query("\u00fc\u00fcab" + VALUE));
                equal("the token arrives", "Bearer " + TOKEN, token.get());
                equal("message", VALUE + " " + TOKEN, error.serverMessage());
                equal("details", List.of(row.getKey(), "some_code", ID, "query", VALUE, 2, 4, 3),
                        List.of(error.status(), error.code(), error.requestId(), error.operation(),
                                error.serverHint(), error.start(), error.end(), error.position()));
                var in = new ObjectInputStream(new ByteArrayInputStream(Tests.serialized(error)));
                HonkException copy = (HonkException) in.readObject();
                equal("a copy", List.of("some_code", "", "", -1),
                        List.of(copy.code(), copy.serverMessage(), copy.serverHint(), copy.start()));
                noMarks("a write", fails(HonkException.UnknownOutcome.class, "write", () -> client.write(INSERT)));
            }
        }
        noMarks("transport", new Transport(Address.parse("http://127.0.0.1"), TOKEN, 1, 1, null));
        for (Object object : dataObjects()) {
            noMarks(object.getClass().getSimpleName(), object);
        }
    }

    /** One object of each type with data. */
    private static List<Object> dataObjects() {
        Json json = new Json(VALUE);
        Map<String, Object> record = Map.of(VALUE, VALUE);
        State state = new State(record, false);
        RecordChange change = new RecordChange(VALUE, OptionalLong.of(1), state, state);
        Defaults defaults = new Defaults(VALUE, 1, record);
        HistoryEntry entry = new HistoryEntry(1, Instant.EPOCH, VALUE, VALUE, 0, 1, false,
                Optional.of(List.of(VALUE)), state, state);
        Renamed renamed = new Renamed(VALUE, Optional.of(VALUE), VALUE, 1, 1, Optional.of(List.of(VALUE)),
                Optional.of(List.of(VALUE)));
        Stats stats = new Stats(VALUE, 1, 1, false, Duration.ZERO);
        byte[] bytes = VALUE.getBytes(StandardCharsets.UTF_8);
        Optional<String> text = Optional.of(VALUE);
        Note note = new Note(1, VALUE, VALUE, text, text, text, text, true, Optional.empty(), List.of(),
                OptionalLong.of(1), List.of(VALUE), VALUE, VALUE, 1,
                Instant.EPOCH, Instant.EPOCH);
        RecallStep step = new RecallStep(OptionalLong.empty(), text, VALUE, OptionalInt.empty(),
                OptionalDouble.empty());
        NewNote newNote = new NewNote(VALUE, VALUE).about(VALUE).cites(VALUE);
        PatternPart part = new PatternPart(0, 0, 0, VALUE);
        PatternExample example = new PatternExample(1, VALUE, false, false, OptionalLong.empty());
        PatternColumn column = new PatternColumn(0, 1, 0, List.of(example), VALUE);
        SchemaCaller caller = new SchemaCaller(VALUE, VALUE, text, true);
        SchemaField field = new SchemaField(VALUE, VALUE, List.of(VALUE), true, true, true, Optional.of(json), text,
                text);
        SchemaComputed computed = new SchemaComputed(VALUE, VALUE, VALUE);
        SchemaCheck check = new SchemaCheck(VALUE, text);
        SchemaCollection collection = new SchemaCollection(VALUE, VALUE, false, false, OptionalLong.empty(),
                List.of(field), List.of(computed), List.of(check), List.of(List.of(VALUE)));
        return List.of(caller, field, computed, check, collection,
                new Schema(VALUE, VALUE, Optional.empty(), true, caller, List.of(collection), ID),
                new Types.Ref(VALUE), INSERT.get(0).ref(VALUE),
                new LoadOptions().reason(VALUE).create(Map.of("collection", VALUE)),
                new LoadResult(1, 1, 1, 1, Optional.of(Map.of(VALUE, 1L)), Map.of("new", json), false, ID),
                new LoadDryRun(1, 1, 1, Optional.of(List.of(VALUE)), Map.of("new", json), ID),
                part, example, column, new PatternResult(List.of(part), List.of(), Optional.of(column), ID),
                new PatternRequest(VALUE).values(List.of(VALUE)).field(VALUE, VALUE), note,
                new Recalled(List.of(note), 0, 0, List.of(step), ID), step,
                new Types.Content(record, Optional.of(record), ID), newNote, Change.remember(newNote),
                new RecallRequest().text(VALUE), new Vector(VALUE, new float[] {1}), json, state, change,
                defaults, entry, stats, renamed,
                INSERT.get(0), Param.choice(VALUE), Param.link(VALUE, 1), new Query(VALUE, record, 0, VALUE),
                new Appointment(LocalDateTime.MIN, VALUE),
                new Result(List.of(VALUE), List.of(VALUE), List.of(List.of(VALUE)), stats, ID),
                new WriteResult(List.of(OptionalLong.of(1)), 1, List.of(defaults), false, json,
                        Optional.of(List.of()), Optional.of(List.of()), Optional.of(List.of(renamed)),
                        Optional.of(true), Optional.of(VALUE), Optional.of(List.of()),
                        Optional.of(List.of(record)), Map.of("new", json), true, ID),
                new DryRunResult(List.of(change), 0, json, Optional.of(List.of()), Optional.of(List.of()),
                        Optional.of(List.of(renamed)), Optional.of(List.of(VALUE)), Optional.of(VALUE),
                        Optional.of(VALUE), Optional.of(VALUE), true, Optional.of(List.of()),
                        Optional.of(List.of(record)), Map.of("new", json), ID),
                new History(List.of(entry), List.of(change), 0, ID), new NewFile(VALUE, VALUE, bytes),
                // No object shows a hash, which is as private as the file.
                new StoredFile(VALUE, bytes, Optional.of(VALUE), ID),
                new FileInfo(VALUE, VALUE, 1, Optional.of(VALUE)),
                Change.addFields(VALUE, List.of(record)).filling(record).rolesCanUse(true),
                new Backup(VALUE, 1, ID),
                new RecordView(Map.of(VALUE, new RecordView.Value("string", VALUE))),
                new RecordView.Value("string", VALUE));
    }

    @Test
    static void sdk09_Tokens() {
        for (String token : List.of("", " ", TOKEN + "\n", TOKEN + "\r\nX: y", "\u0000" + TOKEN, TOKEN + " ",
                TOKEN + "\t", TOKEN + "\u007f", TOKEN + "\u00e9", TOKEN.repeat(60))) {
            fails(CONFIG, "token", () -> new Client("https://db.example.com", token));
        }
        fails(CONFIG, "no token", () -> new Client("https://db.example.com", null));
    }

    /**
     * A new method must be looked at here: no option may turn a check off, and nothing may put a value into the
     * text of a query.
     */
    @Test
    static void sdk03_sdk10_PublicMethods() throws Exception {
        TreeSet<String> got = new TreeSet<>();
        for (Class<?> type : List.of(Client.class, Client.Builder.class, HonkException.class, Types.class,
                Memory.class, NewNote.class, RecallRequest.class, Vector.class, Export.class, Loads.class,
                LoadOptions.class, Schemas.class, Types.Ref.class,
                Patterns.class, PatternRequest.class, Types.Param.class,
                Types.Change.class, Types.ExpectedFile.class, RecordView.class)) {
            for (Method method : type.getDeclaredMethods()) {
                if (Modifier.isPublic(method.getModifiers()) && !method.isSynthetic()) {
                    got.add(type.getSimpleName() + "." + method.getName());
                }
            }
        }
        equal("methods", new TreeSet<>(List.of("""
                Builder.build Builder.connectTimeout Builder.reuseConnections Builder.rootCertificates
                Builder.timeout Builder.toString Builder.writeKeys
                Change.addFields Change.delete Change.expecting Change.filling Change.forget Change.insert
                Change.operation Change.ref Change.remember Change.renameCollection Change.renameField Change.reuseNames
                Change.rolesCanUse Change.toString Change.undo Change.update
                Client.backup Client.builder Client.close Client.content Client.describe Client.downloadFile
                Client.dryRun
                Client.edit Client.forget Client.health Client.history Client.info Client.query Client.ready
                Client.recall Client.remember Client.toString Client.tryPattern
                Client.uploadFile Client.write
                Client.dryRunLoad Client.export Client.load Client.schema
                Export.close Export.columns Export.next Export.requestId Export.toString Export.types
                LoadOptions.create LoadOptions.reason LoadOptions.toString
                Ref.equals Ref.hashCode Ref.label Ref.toString
                ExpectedFile.hash ExpectedFile.noFile ExpectedFile.toString
                HonkException.code HonkException.end HonkException.operation HonkException.position
                HonkException.requestId HonkException.serverHint HonkException.serverMessage
                HonkException.start HonkException.status
                NewNote.about NewNote.also NewNote.cites NewNote.links NewNote.record NewNote.pinned
                NewNote.replaces NewNote.source
                NewNote.space NewNote.toString NewNote.until NewNote.vector
                PatternRequest.field PatternRequest.toString PatternRequest.values
                Param.choice Param.link Param.money Param.toString
                RecallRequest.about RecallRequest.fromOthers RecallRequest.limit RecallRequest.maxBytes
                RecallRequest.pinned RecallRequest.space RecallRequest.text RecallRequest.toString RecallRequest.topic
                RecallRequest.vector RecallRequest.record RecallRequest.ids RecallRequest.steps Vector.toString
                RecordView.getAppointment RecordView.getBoolean RecordView.getDate RecordView.getDecimal
                RecordView.getDouble RecordView.getInstant RecordView.getLink RecordView.getLong RecordView.getString
                RecordView.isNull RecordView.toString""".split("\\s+"))), got);

        TreeSet<String> types = new TreeSet<>();
        try (Stream<Path> files = Files.list(Path.of("src/main/java/io/github/alexandertyagunov/honkdb"))) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString().replace(".java", "");
                if (Modifier.isPublic(Class.forName(Client.class.getPackageName() + "." + name).getModifiers())) {
                    types.add(name);
                }
            }
        }
        equal("public types",
                new TreeSet<>(List.of("Client", "Export", "Loads", "HonkException", "Memory", "Patterns",
                        "RecordView", "Schemas", "Types")),
                types);
    }

    @Test
    static void sdk11_PartsOfAnAddress() throws Exception {
        AtomicReference<FakeServer.Request> got = new AtomicReference<>();
        String file = answer(200, "application/octet-stream",
                "Content-Disposition: attachment; filename*=UTF-8''a%20b.txt\r\n", "abc");
        FakeServer.Handler handler = (request, out) -> {
            got.set(request);
            return write(out, request.method().equals("PUT") ? json("{\"committed\":true,\"change\":null}") : file);
        };
        try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
            for (String name : List.of("/", "..", ".", "a/../b", "a&id=9", "a#b", "a%2e%2e", "a?b", "a=b", "a;b",
                    "a+b c", "\u00fc\u4e16\ud83e\udd9e", "\"'\\")) {
                StoredFile stored = client.downloadFile(new FilePlace(name, 7, name));
                equal("name of the file", "a b.txt", stored.name());
                equal("content", "abc", new String(stored.content(), StandardCharsets.UTF_8));
                String[] parts = got.get().target().split("[?&=]");
                equal("parts of " + name, 7, parts.length);
                equal("target of " + name, List.of("/v1/file", "collection", name, "id", "7", "field", name),
                        List.of(parts[0], parts[1], decoded(parts[2]), parts[3], parts[4], parts[5],
                                decoded(parts[6])));
            }
            String name = "a&b=#%..\u00fc?.txt";
            equal("no change", 0L, client.uploadFile(PLACE, new NewFile(name, "", new byte[0])));
            equal("name", name, decoded(got.getAndSet(null).header("honk-file-name")));
            for (String wrong : List.of("", "a\nb", "a\r\nX: y", "a\u0000", "a\u007f", "a\u0085", "\ud800",
                    "a".repeat(256), "\u00fc".repeat(128))) {
                fails(REQUEST, "collection", () -> client.downloadFile(new FilePlace(wrong, 1, "f")));
                fails(REQUEST, "field", () -> client.downloadFile(new FilePlace("c", 1, wrong)));
                fails(REQUEST, "name", () -> client.uploadFile(PLACE, new NewFile(wrong, "", new byte[0])));
            }
            for (String wrong : List.of("..", ".", "../a", "..\\a", "/etc/a", "C:a", " . ", "a\u202egnp.exe",
                    "a\u200b", "a\u2028b")) {
                fails(REQUEST, wrong, () -> client.uploadFile(PLACE, new NewFile(wrong, "", new byte[0])));
            }
            fails(REQUEST, "id", () -> client.downloadFile(new FilePlace("c", 0, "f")));
            equal("a wrong name was sent", null, got.get());
        }
    }

    private static String decoded(String text) {
        // URLDecoder makes a space from +, and the client must never send a plain +.
        isTrue("a plain +", !text.contains("+"));
        return URLDecoder.decode(text, StandardCharsets.UTF_8);
    }

    @Test
    static void sdk15_NameOfADownload() throws Exception {
        AtomicReference<String> header = new AtomicReference<>();
        FakeServer.Handler handler = (request, out) -> write(out, answer(200, "application/octet-stream",
                "Content-Disposition: " + header.get() + "\r\n", ""));
        try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
            for (String name : List.of("..%2F..%2Fa", "%2Fetc%2Fpasswd", "..%5Ca", "C%3Aa", "..", "a%00b", "a%0Ab", "",
                    "%FF", "a%", "a%2", "a%c3%bc", "a;b", "a\"", "a~")) {
                header.set("attachment; filename*=UTF-8''" + name);
                fails(HonkException.Protocol.class, name, () -> client.downloadFile(PLACE));
            }
            header.set("inline; filename=a");
            fails(HonkException.Protocol.class, "other form", () -> client.downloadFile(PLACE));
            header.set("attachment; filename*=UTF-8''%C3%BC%20a.txt");
            equal("name", "\u00fc a.txt", client.downloadFile(PLACE).name());
        }
    }

    @Test
    static void sdk17_bld01_bld06_FilesOfTheSdk() throws Exception {
        List<String> files = new ArrayList<>();
        try (Stream<Path> all = Files.walk(Path.of(""))) {
            // ConformanceTest looks at the copy in conformance. Its tokens are not real.
            for (Path file : all.filter(Files::isRegularFile)
                    .filter(f -> !f.startsWith(".git") && !f.startsWith("conformance")).toList()) {
                files.add(file.toString().replace("io/github/alexandertyagunov/honkdb/", ""));
                // A picture is not UTF-8, and each byte is a character here.
                String text = Files.readString(file, StandardCharsets.ISO_8859_1);
                // In two parts, so this file does not have them.
                for (String secret : List.of("hnk" + "_", "PRIVATE " + "KEY-----", "/Use" + "rs/", "/ho" + "me/",
                        "Bearer" + " ey")) {
                    isTrue(file + " has " + secret, !text.contains(secret));
                }
            }
        }
        equal("files", new TreeSet<>(List.of("""
                .gitattributes .gitignore CHANGELOG.md COMPATIBILITY.md LICENSE README.md SECURITY.md
                docs/banner.webp
                docs/guide.md held-tests.txt src/test/java/Cases.java src/test/java/ConformanceTest.java
                scripts/check.sh src/example/java/EditExample.java src/example/java/FilesExample.java
                src/example/java/QueryExample.java src/example/java/WriteExample.java
                src/example/java/AddFieldsExample.java src/example/java/ReplaceFileExample.java
                src/example/java/MemoryExample.java src/example/java/PatternExample.java
                src/example/java/PagesExample.java src/example/java/PublishExample.java
                src/example/java/MemoryRecordExample.java src/main/java/Contents.java src/test/java/WebsiteTest.java
                src/main/java/Patterns.java src/test/java/PatternsTest.java
                src/example/java/SchemaExample.java src/example/java/ExportExample.java
                src/example/java/LoadExample.java src/main/java/Export.java src/main/java/Lines.java
                src/main/java/Loads.java src/main/java/Schemas.java src/test/java/ExportTest.java
                src/test/java/LoadTest.java src/test/java/SchemasTest.java
                src/test/java/FileHashTest.java src/test/java/SchemaTest.java
                src/main/java/Address.java src/main/java/Answers.java
                src/main/java/Client.java src/main/java/Connections.java src/main/java/Edit.java
                src/main/java/JsonReader.java src/main/java/Memory.java src/main/java/Notes.java
                src/main/java/Pending.java src/main/java/RecordView.java
                src/test/java/CallerTest.java
                src/main/java/HonkException.java src/main/java/Transport.java src/main/java/Types.java
                src/main/java/Values.java src/main/java/Watch.java src/main/java/Wire.java
                src/main/java/WriteKeys.java src/test/java/KeysServerTest.java src/test/java/KeysTest.java
                src/main/java/module-info.java src/test/java/CheckTest.java src/test/java/ConnectionTest.java
                src/test/java/ContractTest.java src/test/java/EditServerTest.java src/test/java/EditTest.java
                src/test/java/FakeServer.java
                src/test/java/HttpTest.java src/test/java/IdsTest.java src/test/java/LimitsTest.java
                src/test/java/NamesTest.java
                src/test/java/MemoryTest.java src/test/java/ProcessTest.java src/test/java/RenameTest.java
                src/test/java/SecurityTest.java
                src/test/java/ServerTest.java src/test/java/StackTest.java src/test/java/Tests.java
                src/test/java/TlsTest.java
                src/test/java/ValuesTest.java src/test/java/WaitingTest.java""".split("\\s+"))), new TreeSet<>(files));
        String module = Files.readString(Path.of("src/main/java/module-info.java"));
        isTrue("the module needs another one", !module.contains("requires"));
    }

    /** ServerTest runs these examples. This compares the text and runs nothing from the guide. */
    @Test
    static void guideQuotesTheExamples() throws Exception {
        StringBuilder examples = new StringBuilder();
        for (String name : List.of("QueryExample", "EditExample", "WriteExample", "FilesExample", "AddFieldsExample",
                "ReplaceFileExample", "MemoryExample", "PatternExample",
                "SchemaExample", "ExportExample", "LoadExample", "PagesExample", "PublishExample",
                "MemoryRecordExample")) {
            examples.append(Files.readString(Path.of("src/example/java", name + ".java")));
        }
        String[] blocks = (Files.readString(Path.of("docs/guide.md")) + Files.readString(Path.of("README.md")))
                .split("```java\n");
        equal("examples in the guide and the README", 16, blocks.length - 1);
        for (int i = 1; i < blocks.length; i++) {
            String block = blocks[i].substring(0, blocks[i].indexOf("```"));
            String body = block.indent(8).replaceAll("(?m)^ +$", "");
            isTrue("no example has this text:\n" + block, examples.indexOf("{\n" + body + "    }\n") >= 0);
        }
    }
}
