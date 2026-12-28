package io.github.alexandertyagunov.honkdb;

import static io.github.alexandertyagunov.honkdb.Tests.TOKEN;
import static io.github.alexandertyagunov.honkdb.Tests.equal;
import static io.github.alexandertyagunov.honkdb.Tests.isTrue;

import io.github.alexandertyagunov.honkdb.Cases.Got;
import io.github.alexandertyagunov.honkdb.Cases.Num;
import io.github.alexandertyagunov.honkdb.Loads.LoadOptions;
import io.github.alexandertyagunov.honkdb.Memory.NewNote;
import io.github.alexandertyagunov.honkdb.Memory.RecallRequest;
import io.github.alexandertyagunov.honkdb.Memory.Vector;
import io.github.alexandertyagunov.honkdb.Patterns.PatternRequest;
import io.github.alexandertyagunov.honkdb.ServerTest.RealServer;
import io.github.alexandertyagunov.honkdb.Tests.Test;
import io.github.alexandertyagunov.honkdb.Types.Change;
import io.github.alexandertyagunov.honkdb.Types.ExpectedFile;
import io.github.alexandertyagunov.honkdb.Types.FilePlace;
import io.github.alexandertyagunov.honkdb.Types.HistoryRequest;
import io.github.alexandertyagunov.honkdb.Types.NewFile;
import io.github.alexandertyagunov.honkdb.Types.Query;
import java.math.BigInteger;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Stream;

/** Runs the cases that HonkDB has for each client, and compares the client with openapi.yaml. */
final class ConformanceTest {
    private static final Path FOLDER = Path.of("conformance");

    private ConformanceTest() {}

    /** Finds a changed, missing or new file in the copy. */
    @Test
    static void bld06_FilesOfTheCopy() throws Exception {
        List<String> lines = Files.readAllLines(FOLDER.resolve("SOURCE"));
        isTrue("complete commit", lines.get(0).matches("commit [0-9a-f]{64}"));
        Set<String> want = new TreeSet<>(Set.of("SOURCE"));
        for (String line : lines.subList(1, lines.size())) {
            String[] parts = line.split("  ", 2);
            want.add(parts[1]);
            byte[] content = Files.readAllBytes(FOLDER.resolve(parts[1]));
            equal(parts[1], parts[0],
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)));
        }
        Set<String> got = new TreeSet<>();
        try (Stream<Path> all = Files.walk(FOLDER)) {
            all.filter(Files::isRegularFile).forEach(file -> got.add(FOLDER.relativize(file).toString()));
        }
        equal("files", want, got);
    }

    /** A server with the data of setup.json, and a client for each of its tokens. */
    private static final class CaseServer implements AutoCloseable {
        private final RealServer server;
        private final Map<String, String> tokens = new HashMap<>();
        private final Map<String, RealServer.Person> people = new HashMap<>();
        private final Map<String, Client> clients = new HashMap<>();

        /** Starts a server. More is the text of a list with more changes, or an empty text. */
        CaseServer(List<?> options, String more) throws Exception {
            Cases.Json json = Cases.open("setup.json");
            Map<String, Object> setup = Cases.file(json, Set.of("options", "changes", "tokens", "people",
                    "knowledge"));
            List<String> all = new ArrayList<>();
            Stream.concat(Cases.list(setup.get("options")).stream(), options.stream())
                    .forEach(option -> all.add((String) option));
            String changes = json.source(setup.get("changes"));
            String body = "{\"changes\":" + changes.substring(0, changes.lastIndexOf(']'))
                    + (more.isEmpty() ? "]" : "," + more.substring(1)) + "}";
            server = RealServer.withoutBackups(all, body);
            Map<String, Object> knowledge = Cases.object(setup.get("knowledge"));
            for (Map.Entry<String, Object> token : Cases.object(setup.get("tokens")).entrySet()) {
                String name = token.getKey();
                String role = (String) token.getValue();
                String notes = (String) knowledge.getOrDefault(name, "none");
                if (Cases.list(setup.get("people")).contains(name)) {
                    people.put(name, server.join(name, role, notes));
                }
                String text = people.containsKey(name) ? people.get(name).token() : server.addUser(name, role, notes);
                tokens.put(name, text);
                clients.put(name, new Client("http://127.0.0.1:" + server.port, text));
            }
        }

        Got send(Cases.Json json, Map<String, Object> one) throws Exception {
            if (!Boolean.TRUE.equals(one.get("signed"))) {
                return Cases.send(server.port, tokens, json, one);
            }
            String signature = server.sign(people.get(one.get("token")), (String) one.get("path"),
                    json.source(one.get("json")));
            Map<String, Object> signed = new HashMap<>(one);
            signed.put("headers", List.of(List.of("Honk-Signature", signature)));
            return Cases.send(server.port, tokens, json, signed);
        }

        @Override
        public void close() {
            clients.values().forEach(Client::close);
            server.close();
        }
    }

    /**
     * Sends each case as the file has it. A second server gets the same cases from the methods of the client, as far as
     * they can make the request.
     */
    @Test
    static void server_Conformance() throws Exception {
        List<String> names;
        try (Stream<Path> all = Files.list(Cases.FOLDER)) {
            names = all.map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".json") && !name.equals("setup.json")).sorted().toList();
        }
        isTrue("files with cases", !names.isEmpty());
        List<String> failed = new ArrayList<>();
        int found = 0;
        int byClient = 0;
        for (String name : names) {
            Cases.Json json = Cases.open(name);
            Map<String, Object> file = Cases.file(json, Set.of("cases", "options", "other"));
            List<?> options = Cases.list(file.get("options"));
            Map<String, Got> earlier = new HashMap<>();
            try (CaseServer server = new CaseServer(options, "");
                    CaseServer second = new CaseServer(options, "");
                    CaseServer other = file.get("other") == null ? null
                            : new CaseServer(options, json.source(file.get("other")))) {
                for (Object item : Cases.list(file.get("cases"))) {
                    Map<String, Object> one = Cases.object(item);
                    Map<String, Object> want = Cases.object(one.get("answer"));
                    int times = one.get("times") instanceof Num number ? Integer.parseInt(number.text()) : 1;
                    Got got = server.send(json, one);
                    for (int i = 1; i < times; i++) {
                        got = server.send(json, one);
                    }
                    List<String> wrong = Cases.problems(want, got);
                    Got same = Cases.withoutId(one, got.stable());
                    if (want.get("same_as") != null && !same.equals(earlier.get((String) want.get("same_as")))) {
                        wrong.add("it is not the same as " + want.get("same_as"));
                    }
                    if (other != null && !Cases.withoutVersion(one, other.send(json, one))
                            .equals(Cases.withoutVersion(one, got))) {
                        wrong.add("hidden data changes the answer");
                    }
                    Asked asked = times > 1 ? null : ask(second, one);
                    if (asked == null) {
                        second.send(json, one);
                    } else {
                        byClient++;
                        wrong.addAll(asked.problems(want,
                                hasWrongId(one) || hasEmptyExpected(one) || hasWrongFillOrHash(one)
                                        || hasWrongNote(one)));
                    }
                    isTrue("two cases have the name " + one.get("name"),
                            earlier.put((String) one.get("name"), same) == null);
                    found++;
                    if (!wrong.isEmpty()) {
                        failed.add(name + ", " + one.get("name") + ": " + wrong + "\n" + got.status() + " "
                                + got.body());
                    }
                }
            }
        }
        System.out.printf("conformance cases: %d found, %d run, %d passed, %d of them also with the methods of the "
                + "client%n", found, found, found - failed.size(), byClient);
        isTrue(String.join("\n", failed), failed.isEmpty());
    }

    /** What the client made of an answer: the number of rows, or an error. */
    private record Asked(int rows, HonkException error) {
        List<String> problems(Map<String, Object> want, boolean canRefuse) {
            int status = Integer.parseInt(((Num) want.get("status")).text());
            if (status == 200) {
                Object body = want.get("has") == null ? want.get("json") : want.get("has");
                Object list = body instanceof Map<?, ?> object ? object.get("rows") : null;
                if (error != null) {
                    return List.of("the client failed: " + error);
                }
                return list instanceof List<?> items && items.size() != rows
                        ? List.of("the client has " + rows + " rows") : List.of();
            }
            boolean isRight = error != null && error.getClass() == kind(status, error.code())
                    && error.status() == status
                    && (want.get("code") == null || want.get("code").equals(error.code()));
            // The client refuses some wrong requests itself, and then there is no status.
            boolean isRefusedHere = (status == 400 && want.get("code") == null || canRefuse)
                    && error instanceof HonkException.Request && error.status() == 0;
            return isRight || isRefusedHere ? List.of() : List.of("the client has the error " + error);
        }

        private static Class<?> kind(int status, String code) {
            if (code.equals("record_changed")) {
                return HonkException.RecordChanged.class;
            } else if (code.equals("roles_can_use")) {
                return HonkException.RolesCanUse.class;
            } else if (code.equals("note_exists")) {
                return HonkException.NoteExists.class;
            }
            return switch (status) {
                case 401, 403 -> HonkException.Auth.class;
                case 408 -> HonkException.Timeout.class;
                case 429, 503 -> HonkException.Busy.class;
                default -> status >= 500 ? HonkException.Server.class : HonkException.Request.class;
            };
        }
    }

    /** Tells if a write has an id that no record can have. The client refuses it, and the server has other answers. */
    private static boolean hasWrongId(Map<String, Object> one) {
        if (!(one.get("json") instanceof Map<?, ?> body)) {
            return false;
        }
        for (Object change : Cases.list(body.get("changes"))) {
            Map<String, Object> members = Cases.object(change);
            // In "remember", the record is only an id.
            Object inRecord = members.get("record") instanceof Map<?, ?> record ? record.get("id") : null;
            for (Object id : Arrays.asList(members.get("id"), inRecord)) {
                if (id != null && !isRecordId(id instanceof Num number ? number.text() : String.valueOf(id))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The lines of a load, or nothing when they are not one text with an object in each line. */
    private static List<Map<String, Object>> loadLines(Map<String, Object> one) {
        List<?> parts = Cases.list(one.get("parts"));
        if (parts.size() != 1 || !(parts.get(0) instanceof String text)) {
            return List.of();
        }
        try {
            // The reader of the client refuses two equal names, and the one of the tests does not.
            List<Map<String, Object>> lines = new ArrayList<>();
            for (String line : text.lines().toList()) {
                if (JsonReader.hasRepeatedNames(line.getBytes(StandardCharsets.UTF_8))) {
                    return List.of();
                }
                lines.add(Cases.object(new Cases.Json(line).read()));
            }
            return lines;
        } catch (AssertionError | ClassCastException e) {
            return List.of();
        }
    }

    /** Sends a load whose lines are objects that the client can make. */
    private static Request loadRequest(Client client, Map<String, Object> one) {
        List<Map<String, Object>> lines = loadLines(one);
        if (lines.isEmpty() || one.get("headers") != null || lines.get(0).containsKey("op")
                || !Set.of("dry_run", "reason", "create").containsAll(lines.get(0).keySet())
                || !lines.subList(1, lines.size()).stream().allMatch(line -> line.get("op") instanceof String)) {
            return null;
        }
        Map<String, Object> head = Cases.object(plain(lines.get(0)));
        return () -> {
            LoadOptions options = new LoadOptions().reason((String) head.getOrDefault("reason", ""));
            if (head.containsKey("create")) {
                options = options.create(Cases.object(head.get("create")));
            }
            List<Change> changes = changes(lines.subList(1, lines.size()));
            if (Boolean.TRUE.equals(head.get("dry_run"))) {
                client.dryRunLoad(changes, options);
            } else {
                client.load(changes, options);
            }
            return 0;
        };
    }

    private static List<Change> changes(List<?> list) {
        List<Change> changes = new ArrayList<>();
        for (Object change : list) {
            Map<String, Object> members = Cases.object(plain(change));
            changes.add(Change.operation((String) members.remove("op"), members));
        }
        return changes;
    }

    /** Tells if a write has an expected without a value. The client refuses it before the server can. */
    private static boolean hasEmptyExpected(Map<String, Object> one) {
        List<Object> changes = new ArrayList<>(loadLines(one));
        if (one.get("json") instanceof Map<?, ?> body) {
            changes.addAll(Cases.list(body.get("changes")));
        }
        return changes.stream().map(Cases::object).anyMatch(
                change -> change.containsKey("expected") && Cases.object(change.get("expected")).isEmpty());
    }

    /** Tells if a write has a fill without a value or with a null, or if an upload has a hash of another form. */
    private static boolean hasWrongFillOrHash(Map<String, Object> one) {
        for (Object header : Cases.list(one.get("headers"))) {
            if (Cases.list(header).get(0).equals("Honk-File-Expected")
                    && !Values.isHash((String) Cases.list(header).get(1))) {
                return true;
            }
        }
        return one.get("json") instanceof Map<?, ?> body && Cases.list(body.get("changes")).stream()
                .map(change -> Cases.object(plain(change)))
                .anyMatch(change -> change.containsKey("fill") && Values.isWrongFill(change.get("fill")));
    }

    /** Tells if a request has a part of a note that is blank, or a "forget" without a version. */
    private static boolean hasWrongNote(Map<String, Object> one) {
        if (!(one.get("json") instanceof Map<?, ?> body)) {
            return false;
        }
        return isBlankText(body.get("space")) || Cases.list(body.get("changes")).stream().map(Cases::object).anyMatch(
                change -> Stream.of("also", "space", "source").anyMatch(name -> isBlankText(change.get(name)))
                        || "forget".equals(change.get("op")) && change.get("version") == null);
    }

    private static boolean isBlankText(Object value) {
        return value instanceof String text && text.isBlank();
    }

    private static boolean isRecordId(String text) {
        return text.matches("[1-9][0-9]{0,18}") && new BigInteger(text).bitLength() < 64;
    }

    private interface Request {
        int send();
    }

    /** Sends a case with the methods of the client. Returns null for a request that they cannot make. */
    private static Asked ask(CaseServer server, Map<String, Object> one) {
        Client client = one.get("token") instanceof String token ? server.clients.get(token) : null;
        Request request = client == null || one.containsKey("raw") || one.containsKey("signed")
                    ? null : request(client, one);
        if (request == null) {
            return null;
        }
        try {
            return new Asked(request.send(), null);
        } catch (HonkException e) {
            return new Asked(0, e);
        }
    }

    private static Request request(Client client, Map<String, Object> one) {
        String[] path = ((String) one.get("path")).split("\\?", 2);
        String call = one.getOrDefault("method", "POST") + " " + path[0];
        if (call.endsWith(" /v1/file")) {
            return fileRequest(client, one, call, path.length < 2 ? "" : path[1]);
        }
        if (call.equals("POST /v1/load")) {
            return loadRequest(client, one);
        }
        if (one.get("parts") != null || one.get("headers") != null) {
            return null;
        }
        Map<String, Object> body = Cases.object(plain(one.get("json")));
        Set<String> names = body.keySet();
        if (call.equals("POST /v1/query") && Set.of("query", "params", "max_rows").containsAll(names)) {
            Map<String, Object> params = Cases.object(body.get("params"));
            // The client writes the type of a value itself, also for each Double.
            if (params.values().stream()
                    .flatMap(value -> value instanceof List<?> all ? all.stream() : Stream.of(value))
                    .anyMatch(value -> value instanceof Map || value instanceof Double)) {
                return null;
            }
            int most = ((Long) body.getOrDefault("max_rows", 0L)).intValue();
            Query query = new Query((String) body.get("query"), params, most, "");
            return () -> client.query(query).rows().size();
        } else if (call.equals("POST /v1/write") && Set.of("changes", "dry_run").containsAll(names)) {
            List<Change> changes = changes(Cases.list(body.get("changes")));
            boolean isDryRun = Boolean.TRUE.equals(body.get("dry_run"));
            return () -> isDryRun ? client.dryRun(changes).records().size()
                    : client.write(changes).insertedIds().size();
        } else if (call.equals("POST /v1/history") && Set.of("limit", "collection", "id").containsAll(names)
                && !Long.valueOf(0).equals(body.get("limit"))
                && (body.get("id") == null || isRecordId((String) body.get("id")))) {
            HistoryRequest part = new HistoryRequest((String) body.getOrDefault("collection", ""),
                    Long.parseLong((String) body.getOrDefault("id", "0")), 0, 0,
                    ((Long) body.getOrDefault("limit", 0L)).intValue());
            return () -> client.history(part).changes().size();
        } else if (call.equals("POST /v1/recall") && !body.containsValue(null)
                && Set.of("text", "topic", "about", "space", "pinned", "from_others", "limit", "max_bytes", "vector",
                        "record", "ids", "steps")
                        .containsAll(names)) {
            return () -> {
                RecallRequest part = new RecallRequest();
                for (Map.Entry<String, Object> member : body.entrySet()) {
                    part = with(part, member.getKey(), member.getValue());
                }
                client.recall(part);
                return 0;
            };
        } else if (call.equals("POST /v1/pattern") && Set.of("pattern", "values", "column").containsAll(names)) {
            return () -> {
                PatternRequest part = new PatternRequest((String) body.get("pattern"));
                if (body.containsKey("values")) {
                    part = part.values(Cases.list(body.get("values")).stream().map(String.class::cast).toList());
                }
                if (body.containsKey("column")) {
                    Map<String, Object> column = Cases.object(body.get("column"));
                    part = part.field((String) column.get("collection"), (String) column.get("field"));
                }
                client.tryPattern(part);
                return 0;
            };
        } else if (call.equals("GET /v1/schema")) {
            return () -> client.schema().collections().size();
        } else if (call.equals("POST /v1/export") && Set.of("query", "params", "zone").containsAll(names)) {
            Query query = new Query((String) body.get("query"), Cases.object(body.get("params")), 0,
                    (String) body.getOrDefault("zone", ""));
            return () -> {
                try (Export export = client.export(query)) {
                    int rows = 0;
                    while (export.next().isPresent()) {
                        rows++;
                    }
                    return rows;
                }
            };
        } else if (call.equals("GET /v1/info")) {
            return () -> {
                client.info();
                return 0;
            };
        } else if (call.equals("POST /v1/backup")) {
            return () -> client.backup().file().length();
        } else if (call.equals("GET /healthz")) {
            return () -> {
                client.health();
                return 0;
            };
        }
        return null;
    }

    private static RecallRequest with(RecallRequest part, String name, Object value) {
        return switch (name) {
            case "text" -> part.text((String) value);
            case "topic" -> part.topic((String) value);
            case "about" -> part.about((String) value);
            case "space" -> part.space((String) value);
            case "pinned" -> (Boolean) value ? part.pinned() : part;
            case "from_others" -> (Boolean) value ? part.fromOthers() : part;
            case "vector" -> part.vector(vector(Cases.object(value)));
            case "record" -> part.record(Long.parseLong(text(value)));
            case "ids" -> part.ids(Cases.list(value).stream().mapToLong(id -> Long.parseLong(text(id))).toArray());
            case "steps" -> (Boolean) value ? part.steps() : part;
            case "limit" -> part.limit(((Long) value).intValue());
            default -> part.maxBytes(((Long) value).intValue());
        };
    }

    private static String text(Object id) {
        return id instanceof Num number ? number.text() : String.valueOf(id);
    }

    private static Vector vector(Map<String, Object> members) {
        List<?> list = Cases.list(members.get("values"));
        float[] values = new float[list.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = ((Number) list.get(i)).floatValue();
        }
        return new Vector((String) members.get("model"), values);
    }

    private static Request fileRequest(Client client, Map<String, Object> one, String call, String text) {
        Map<String, String> query = new HashMap<>();
        for (String part : text.split("&")) {
            String[] parts = part.split("=", 2);
            if (parts.length < 2 || query.put(parts[0], decoded(parts[1])) != null) {
                return null;
            }
        }
        String expected = query.remove("expected");
        if (!query.keySet().equals(Set.of("collection", "id", "field")) || !isRecordId(query.get("id"))
                || expected != null && call.startsWith("GET ")) {
            return null;
        }
        FilePlace place = new FilePlace(query.get("collection"), Long.parseLong(query.get("id")), query.get("field"));
        if (call.startsWith("GET ")) {
            return one.get("headers") != null ? null : () -> client.downloadFile(place).content().length;
        }
        Map<String, String> headers = new HashMap<>();
        Cases.list(one.get("headers")).forEach(header -> headers.put(
                (String) Cases.list(header).get(0), (String) Cases.list(header).get(1)));
        String name = decoded(headers.getOrDefault("Honk-File-Name", ""));
        try {
            Values.checkFileName(name);
        } catch (HonkException.Request e) {
            return null;
        }
        NewFile file = new NewFile(name, headers.getOrDefault("Content-Type", ""),
                ((String) Cases.list(one.get("parts")).get(0)).getBytes(StandardCharsets.UTF_8));
        String hash = headers.get("Honk-File-Expected");
        if (expected == null && hash == null) {
            return () -> client.uploadFile(place, file) > 0 ? 1 : 0;
        } else if ("null".equals(expected) && hash == null) {
            return () -> client.uploadFile(place, file, ExpectedFile.noFile()) > 0 ? 1 : 0;
        } else if ("sha256".equals(expected) && hash != null) {
            return () -> client.uploadFile(place, file, ExpectedFile.hash(hash)) > 0 ? 1 : 0;
        }
        return null;
    }

    private static String decoded(String text) {
        return URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /** Makes a value for the client from one of a case. */
    private static Object plain(Object value) {
        if (value instanceof Num number) {
            if (number.text().matches("-?[0-9]{1,18}")) {
                return Long.valueOf(number.text());
            }
            return Double.valueOf(number.text());
        } else if (value instanceof Map<?, ?> object) {
            Map<String, Object> plain = new LinkedHashMap<>();
            object.forEach((name, member) -> plain.put((String) name, plain(member)));
            return plain;
        } else if (value instanceof List<?> items) {
            List<Object> plain = new ArrayList<>();
            items.forEach(item -> plain.add(plain(item)));
            return plain;
        }
        return value;
    }

    /**
     * Compares the codes after which a write saved nothing with x-known-codes in openapi.yaml. After "internal", the
     * server does not know what it saved, and after "saved_answer_unavailable" the write is saved.
     */
    @Test
    static void knownCodesOfTheContract() throws Exception {
        List<String> lines = Files.readAllLines(FOLDER.resolve("openapi.yaml"));
        int start = lines.stream().map(String::strip).toList().indexOf("x-known-codes:");
        isTrue("openapi.yaml has x-known-codes", start >= 0);
        Set<String> codes = new TreeSet<>();
        for (String line : lines.subList(start + 1, lines.size())) {
            if (!line.matches(" +\"[0-9]{3}\": \\[.*]")) {
                break;
            }
            codes.addAll(List.of(line.substring(line.indexOf('[') + 1, line.length() - 1).split(", ")));
        }
        Set<String> want = new TreeSet<>(Transport.KNOWN_CODES);
        isTrue("internal is not one of the client", want.add("internal"));
        isTrue("a saved write is not one of them", want.add(Transport.SAVED_CODE));
        equal("codes", want, codes);
    }

    /**
     * Makes each call fail with an answer that asks for another try. The client can repeat only the calls that
     * openapi.yaml marks as x-read.
     */
    @Test
    static void sdk13_OnlyReadsOfTheContractAreRepeated() throws Exception {
        Map<String, Boolean> isRead = new HashMap<>();
        String path = "";
        String method = "";
        for (String line : Files.readAllLines(FOLDER.resolve("openapi.yaml"))) {
            if (line.matches(" {2}/.*:")) {
                path = line.strip().replace(":", "");
            } else if (line.matches(" {4}[a-z]+:")) {
                method = line.strip().replace(":", "").toUpperCase(Locale.ROOT);
            } else if (line.startsWith("      x-read: ")) {
                isRead.put(method + " " + path, line.endsWith(" true"));
            }
        }
        equal("calls with x-read", 25, isRead.size());
        Queue<String> sent = new ConcurrentLinkedQueue<>();
        String busy = "{\"error\":{\"code\":\"busy\",\"message\":\"a\"}}";
        FakeServer.Handler handler = (request, out) -> {
            sent.add(request.method() + " " + request.target().split("\\?")[0]);
            return FakeServer.write(out, "HTTP/1.1 503 Busy\r\nHonk-Api-Version: 1\r\nRetry-After: 0\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + busy.length() + "\r\n\r\n" + busy);
        };
        FilePlace place = new FilePlace("a", 1, "b");
        List<Change> changes = List.of(Change.delete("a", 1));
        Map<String, Tests.Call> calls = new HashMap<>(Map.of("describe", Client::describe,
                "query", client -> client.query("a"),
                "write", client -> client.write(changes), "dry run", client -> client.dryRun(changes),
                "history", client -> client.history(HistoryRequest.latest(1)),
                "upload", client -> client.uploadFile(place, new NewFile("a", "", new byte[1])),
                "download", client -> client.downloadFile(place), "backup", Client::backup,
                "health", Client::health, "ready", Client::ready));
        calls.put("info", Client::info);
        calls.put("recall", client -> client.recall(new RecallRequest()));
        calls.put("content", client -> client.content("pages"));
        calls.put("pattern", client -> client.tryPattern(new PatternRequest("a")));
        calls.put("schema", Client::schema);
        calls.put("export", client -> client.export("a").close());
        calls.put("load", client -> client.load(changes));
        calls.put("dry load", client -> client.dryRunLoad(changes, new LoadOptions()));
        calls.put("remember", client -> client.remember(new NewNote("a", "b")));
        calls.put("forget", client -> client.forget(1, 1));
        Set<String> repeated = new TreeSet<>();
        try (FakeServer fake = FakeServer.withInfo(handler);
                Client client = Client.builder(fake.address(), TOKEN).writeKeys(false).build()) {
            for (Map.Entry<String, Tests.Call> call : calls.entrySet()) {
                sent.clear();
                boolean isBusy = false;
                try {
                    call.getValue().run(client);
                } catch (HonkException.Busy e) {
                    isBusy = true;
                }
                equal(call.getKey() + " fails", !call.getKey().equals("ready"), isBusy);
                isTrue(call.getKey() + " is in openapi.yaml", isRead.containsKey(sent.peek()));
                if (sent.size() > 1) {
                    isTrue(call.getKey() + " is a read", isRead.get(sent.peek()));
                    repeated.add(call.getKey());
                }
            }
        }
        equal("repeated", Set.of("content", "describe", "download", "export", "health", "history", "info", "pattern",
                "query", "recall", "schema"), repeated);
    }
}
