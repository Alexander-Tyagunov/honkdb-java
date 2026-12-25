package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.PLACE;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.ExpectedFile;
import io.github.alexandertyagunov.lobsterdb.Types.FileInfo;
import io.github.alexandertyagunov.lobsterdb.Types.FilePlace;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/** The hash of a file: in a value, in a download, and as the comparison of an upload. */
final class FileHashTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.RecordChanged> CHANGED = LobsterException.RecordChanged.class;
    private static final String HASH = hashOf("a");
    /** These have another form than the hash of the server. */
    private static final List<String> WRONG = List.of("", "null", HASH.toUpperCase(Locale.ROOT), HASH.substring(1),
            HASH + "0", " " + HASH.substring(1), HASH.substring(1) + "g", "sha256:" + HASH, HASH + "\n");

    private FileHashTest() {}

    private static String hashOf(String text) {
        return Values.hashOf(text.getBytes(StandardCharsets.UTF_8));
    }

    private static Object value(String member) {
        String body = "{\"columns\":[\"a\"],\"types\":[\"file\"],\"rows\":[[{\"name\":\"a\",\"type\":\"b\","
                + "\"size\":1" + member + "}]],\"stats\":{\"rows\":1,\"truncated\":false}}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return Client.read("query", bytes, () -> Answers.result(bytes, "")).rows().get(0).get(0);
    }

    @Test
    static void hashInAValue() {
        equal("the hash of a known text", "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb", HASH);
        equal("no hash", new FileInfo("a", "b", 1, Optional.empty()), value(""));
        equal("a hash", new FileInfo("a", "b", 1, Optional.of(HASH)), value(",\"sha256\":\"" + HASH + "\""));
        List<String> wrong = new ArrayList<>(List.of("null", "1", "[]", "{}"));
        WRONG.forEach(text -> wrong.add("\"" + text.replace("\n", "\\n") + "\""));
        for (String text : wrong) {
            fails(PROTOCOL, text, () -> value(",\"sha256\":" + text));
        }
    }

    @Test
    static void hashOfADownload() throws Exception {
        String content = "content of the file";
        String right = "Lobster-File-Sha256: " + hashOf(content) + "\r\n";
        AtomicReference<String> header = new AtomicReference<>();
        FakeServer.Handler handler = (request, out) -> write(out, answer(200, "application/octet-stream",
                "Content-Disposition: attachment; filename*=UTF-8''a.txt\r\n" + header.get(), content));
        try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
            for (String one : List.of(right, right, "", right)) {
                header.set(one);
                equal("hash", one.isEmpty() ? Optional.empty() : Optional.of(hashOf(content)),
                        client.downloadFile(PLACE).sha256());
            }
            equal("the header does not close the connection", 1, fake.connections.get());
            header.set(right.replace(hashOf(content), HASH));
            var error = fails(PROTOCOL, "another content", () -> client.downloadFile(PLACE));
            equal("code", "file_hash_mismatch", error.code());
            isTrue("the error has a hash", !error.getMessage().matches("(?s).*[0-9a-f]{16}.*"));
            header.set(right + right);
            equal("two hashes", "", fails(PROTOCOL, "two hashes", () -> client.downloadFile(PLACE)).code());
            for (String wrong : WRONG) {
                // HTTP removes a space and a line end around a value.
                if (wrong.strip().equals(wrong)) {
                    header.set("Lobster-File-Sha256: " + wrong + "\r\n");
                    equal(wrong, "", fails(PROTOCOL, wrong, () -> client.downloadFile(PLACE)).code());
                }
            }
        }
    }

    @Test
    static void expectedFile() throws Exception {
        List<FakeServer.Request> got = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<String> next = new AtomicReference<>(json("{\"committed\":true,\"change\":3}"));
        FakeServer.Handler handler = (request, out) -> {
            got.add(request);
            return !next.get().isEmpty() && write(out, next.get());
        };
        NewFile file = new NewFile("a", "", new byte[1]);
        String target = "/v1/file?collection=c&id=1&field=f";
        try (FakeServer fake = new FakeServer(handler);
                Client client = Client.builder(fake.address(), TOKEN).writeKeys(true).build()) {
            client.uploadFile(PLACE, file);
            client.uploadFile(PLACE, file, ExpectedFile.noFile());
            equal("change", 3L, client.uploadFile(PLACE, file, ExpectedFile.hash(HASH)));
            equal("addresses", List.of(target, target + "&expected=null", target + "&expected=sha256"),
                    got.stream().map(FakeServer.Request::target).toList());
            equal("headers", List.of("", "", HASH),
                    got.stream().map(request -> request.header("lobster-file-expected")).toList());
            got.clear();

            for (String wrong : WRONG) {
                fails(LobsterException.Request.class, wrong, () -> ExpectedFile.hash(wrong));
            }
            fails(LobsterException.Request.class, "null", () -> ExpectedFile.hash(null));
            fails(LobsterException.Request.class, "null", () -> client.uploadFile(PLACE, file, null));
            isTrue("a wrong hash was sent", got.isEmpty());
            isTrue("toString has the hash", !ExpectedFile.hash(HASH).toString().contains(HASH));

            next.set("");
            var lost = fails(LobsterException.UnknownOutcome.class, "lost answer",
                    () -> client.uploadFile(PLACE, file, ExpectedFile.hash(HASH)));
            isTrue("the upload was sent again", got.size() == 1);
            isTrue("the error has the hash", !lost.getMessage().contains(HASH));
            next.set(answer(409, "application/json", "", "{\"error\":{\"code\":\"record_changed\"}}"));
            fails(CHANGED, "another file", () -> client.uploadFile(PLACE, file, ExpectedFile.hash(HASH)));
        }
    }

    @Test
    static void server_ExpectedFile() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("admin")) {
            client.write(List.of(Change.operation("create_collection", Map.of("collection", "bills", "fields",
                            List.of(Map.of("name", "scan", "type", "file")))), Change.insert("bills", Map.of())));
            FilePlace place = new FilePlace("bills", 1, "scan");
            NewFile a = new NewFile("a.txt", "", new byte[] {'a'});
            NewFile b = new NewFile("a.txt", "", new byte[] {'b'});
            fails(CHANGED, "no file is there", () -> client.uploadFile(place, a, ExpectedFile.hash(HASH)));
            client.uploadFile(place, a, ExpectedFile.noFile());
            fails(CHANGED, "a file is there", () -> client.uploadFile(place, b, ExpectedFile.noFile()));
            fails(CHANGED, "another file is there",
                    () -> client.uploadFile(place, b, ExpectedFile.hash(hashOf("b"))));
            String read = client.downloadFile(place).sha256().orElseThrow();
            equal("download", HASH, read);
            client.uploadFile(place, b, ExpectedFile.hash(read));
            FileInfo info = (FileInfo) client.query("bills | select scan").rows().get(0).get(0);
            equal("query", Optional.of(hashOf("b")), info.sha256());

            Change remove = Change.update("bills", 1, Collections.singletonMap("scan", null));
            fails(CHANGED, "remove another file",
                    () -> client.write(List.of(remove.expecting(Map.of("scan", read)))));
            client.write(List.of(remove.expecting(Map.of("scan", hashOf("b")))));
            client.write(List.of(Change.delete("bills", 1).expecting(Collections.singletonMap("scan", null))));
        }
    }
}
