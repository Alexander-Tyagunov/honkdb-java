package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Tests.Action;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryRequest;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tests that need a new JVM, because its options hold for the whole program. */
final class ProcessTest {
    private ProcessTest() {}

    /** Accepts connections and closes them. */
    private static FakeServer proxy() throws IOException {
        return new FakeServer((request, out) -> false);
    }

    @Test
    static void sdk05_NoProxy() throws Exception {
        FakeServer.Handler handler = (request, out) -> FakeServer.write(out, FakeServer.text("ok"));
        try (FakeServer http = proxy(); FakeServer socks = proxy();
                FakeServer first = new FakeServer(handler);
                FakeServer second = new FakeServer(FakeServer.listen("::1", 0), handler)) {
            List<String> httpOptions = List.of("-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=" + http.port(),
                    "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=" + http.port(), "-Dhttp.nonProxyHosts=");
            List<String> socksOptions = List.of("-DsocksProxyHost=127.0.0.1", "-DsocksProxyPort=" + socks.port(),
                    "-DsocksNonProxyHosts=");
            List<String> targets = List.of(first.address(), "http://localhost:" + first.port(),
                    "http://[::1]:" + second.port());
            for (List<String> options : List.of(httpOptions, socksOptions, List.of("-Djava.net.useSystemProxies=true"),
                    List.of("-Dlobster.test.selector=" + http.port()))) {
                first.requests.set(0);
                second.requests.set(0);
                Tests.executeJava(ProxyClient.class, options, targets);
                equal(options + ": answers", List.of(2, 1), List.of(first.requests.get(), second.requests.get()));
                equal(options + ": connections to a proxy", 0, http.connections.get() + socks.connections.get());
            }
            // A client that uses the proxy shows that the options work.
            Tests.executeJava(ProxyControl.class, httpOptions, List.of("http", targets.get(0)));
            isTrue("nobody used the HTTP proxy", http.connections.getAndSet(0) > 0);
            Tests.executeJava(ProxyControl.class, List.of("-Dlobster.test.selector=" + http.port()),
                    List.of("http", targets.get(0)));
            isTrue("nobody used the selector", http.connections.get() > 0);
            Tests.executeJava(ProxyControl.class, socksOptions, List.of("socket", targets.get(0)));
            isTrue("nobody used the SOCKS proxy", socks.connections.get() > 0);
        }
    }

    /** Sets a proxy for the whole JVM when an option asks for it. */
    private static void setSelector() {
        Integer port = Integer.getInteger("lobster.test.selector");
        if (port == null) {
            return;
        }
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                boolean isSocket = uri.getScheme().equals("socket");
                return List.of(new Proxy(isSocket ? Proxy.Type.SOCKS : Proxy.Type.HTTP,
                        new InetSocketAddress("127.0.0.1", port)));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException error) {}
        });
    }

    /** Calls each target. */
    static final class ProxyClient {
        private ProxyClient() {}

        public static void main(String[] targets) {
            setSelector();
            for (String target : targets) {
                try (Client client = new Client(target, TOKEN)) {
                    client.describe();
                }
            }
            try (Client client = new Client("https://db.invalid", TOKEN)) {
                fails(LobsterException.Connection.class, "no such host", client::describe);
            }
        }
    }

    /** Uses the Java library as other programs do. */
    static final class ProxyControl {
        private ProxyControl() {}

        public static void main(String[] args) throws Exception {
            setSelector();
            URI target = URI.create(args[1]);
            try {
                if (args[0].equals("http")) {
                    ((HttpURLConnection) target.toURL().openConnection()).getResponseCode();
                } else {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(target.getHost(), target.getPort()), 5000);
                    }
                }
            } catch (IOException e) {
                // The proxy closes the connection.
            }
        }
    }

    /** A file with names can send localhost to another computer. */
    @Test
    static void sdk02_NameThatGivesAnotherAddress() throws Exception {
        Path names = Files.createTempFile("hosts", "");
        // 192.0.2.1 is for documents, so nobody answers.
        Files.writeString(names, "192.0.2.1 localhost\n");
        TlsTest.Keys keys = new TlsTest.Keys().authority("trusted")
                .server("good", "trusted", "CN=x", "san=dns:localhost", "-1d");
        FakeServer.Handler handler = (request, out) -> FakeServer.write(out, FakeServer.text("ok"));
        try (FakeServer fake = new FakeServer(handler);
                FakeServer secure = new FakeServer(keys.listen("good"), handler)) {
            Tests.executeJava(OtherNames.class, List.of("-Djdk.net.hosts.file=" + names),
                    List.of(keys.certificate("trusted"), "http://localhost:" + fake.port(),
                            "https://localhost:" + secure.port()));
            equal("requests", 1, fake.requests.get());
            equal("requests with TLS", 1, secure.requests.get());
        }
    }

    static final class OtherNames {
        private OtherNames() {}

        public static void main(String[] args) throws Exception {
            equal("the option works", "192.0.2.1", InetAddress.getByName("localhost").getHostAddress());
            byte[] roots = args[0].getBytes(StandardCharsets.US_ASCII);
            for (String address : List.of(args[1], args[2])) {
                try (Client client = Client.builder(address, TOKEN).rootCertificates(roots).build()) {
                    client.describe();
                }
            }
        }
    }

    /** Options that weaken the HTTP client or the TLS of the Java library must change nothing here. */
    @Test
    static void sdk03_sdk06_OptionsOfTheJvm() throws Exception {
        TlsTest.Keys keys = new TlsTest.Keys().authority("trusted")
                .server("name", "trusted", "CN=127.0.0.1", "san=dns:other.example", "-1d");
        Path roots = Files.createTempFile("roots", ".pem");
        Files.writeString(roots, keys.certificate("trusted"));
        ServerSocket listener = keys.listen("name");
        FakeServer.Handler handler = (request, out) -> FakeServer.write(out, FakeServer.text("ok"));
        try (FakeServer secure = new FakeServer(listener, handler); FakeServer plain = new FakeServer(handler)) {
            String out = Tests.executeJava(OtherOptions.class,
                    List.of("-Djdk.internal.httpclient.disableHostnameVerification=true",
                            "-Djdk.httpclient.enableAllMethodRetry=true", "-Djdk.httpclient.HttpClient.log=all",
                            "-Djdk.tls.trustNameService=true"),
                    List.of("https://127.0.0.1:" + secure.port(), roots.toString(), plain.address()));
            isTrue("the output has the token", !out.contains(TOKEN));
            equal("requests", List.of(0, 1), List.of(secure.requests.get(), plain.requests.get()));
        }
    }

    static final class OtherOptions {
        private OtherOptions() {}

        public static void main(String[] args) throws Exception {
            byte[] roots = Files.readAllBytes(Path.of(args[1]));
            try (Client client = Client.builder(args[0], TOKEN).rootCertificates(roots).build()) {
                fails(LobsterException.Connection.class, "a certificate for another name", client::describe);
            }
            try (Client client = new Client(args[2], TOKEN)) {
                client.describe();
            }
        }
    }

    /** Answers of 16 MiB with very many small values must not fill the memory. */
    @Test
    static void sdk12_ManySmallValues() throws Exception {
        Tests.executeJava(SmallMemory.class, List.of("-Xmx320m", "-XX:+ExitOnOutOfMemoryError"), List.of());
    }

    static final class SmallMemory {
        private static final int SIZE = 16 << 20;

        private SmallMemory() {}

        /** Repeats an item with commas until the answer has 16 MiB. */
        private static byte[] fill(String before, String item, String after) {
            byte[] all = new byte[SIZE];
            byte[] start = before.getBytes(StandardCharsets.US_ASCII);
            byte[] end = after.getBytes(StandardCharsets.US_ASCII);
            byte[] part = (item + ",").getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(start, 0, all, 0, start.length);
            int at = start.length;
            for (; at + part.length + end.length <= SIZE; at += part.length) {
                System.arraycopy(part, 0, all, at, part.length);
            }
            System.arraycopy(end, 0, all, at - 1, end.length);
            for (int i = at - 1 + end.length; i < SIZE; i++) {
                all[i] = ' ';
            }
            return all;
        }

        private record Row(String before, String item, String after, String call) {}

        public static void main(String[] args) throws Exception {
            String stats = "],\"stats\":{\"rows\":1,\"truncated\":false}}";
            String dryRun = "{\"committed\":false,\"dry_run\":true,\"more\":0,\"records\":[";
            String history = "{\"more\":0,\"changes\":[],\"types\":{";
            Map<String, Row> table = new LinkedHashMap<>();
            String one = "{\"columns\":[\"a\"],\"types\":[\"float\"],\"rows\":[";
            table.put("rows", new Row(one, "[1]", stats, "query"));
            table.put("empty rows",
                    new Row("{\"columns\":[],\"types\":[],\"rows\":[", "[]", stats, "query"));
            table.put("wide row", new Row(one + "[", "1", "]" + stats, "query"));
            table.put("columns", new Row("{\"columns\":[", "\"\"", "],\"types\":[],\"rows\":[" + stats, "query"));
            table.put("history", new Row("{\"more\":0,\"changes\":[", "{}", "]}", "history"));
            table.put("dry run", new Row(dryRun, "{}", "]}", "dry run"));
            table.put("ids", new Row("{\"committed\":true,\"inserted_ids\":[", "\"1\"", "]}", "write"));
            table.put("defaults",
                    new Row("{\"committed\":true,\"inserted_ids\":[],\"defaults\":[", "{}", "]}", "write"));
            table.put("types", new Row(history + "\"a\":{", "\"a\":\"int\"", "}}}", "history"));
            table.put("collections", new Row(history, "\"a\":{}", "}}", "history"));
            table.put("fields", new Row(dryRun
                    + "{\"collection\":\"a\",\"id\":\"1\",\"before\":null,\"after\":{", "\"a\":1", "}}]}", "dry run"));
            for (Map.Entry<String, Row> entry : table.entrySet()) {
                Row row = entry.getValue();
                byte[] body = fill(row.before, row.item, row.after);
                refuses(entry.getKey(), body, row.call);
            }
            names();
            limits();
        }

        /** Answers that are good but for their size. */
        private static void limits() {
            String empty = "{\"columns\":[],\"types\":[],\"rows\":[[]";
            for (int rows : List.of(100_000, 100_001)) {
                byte[] body = (empty + ",[]".repeat(rows - 1) + "],\"stats\":{\"rows\":" + rows
                        + ",\"truncated\":false}}").getBytes(StandardCharsets.US_ASCII);
                check(rows + " rows", rows == 100_000, () -> Answers.result(body, ""));
            }
            for (int records : List.of(99, 100)) {
                // Each record has 10,000 fields, and the types count too.
                StringBuilder fields = new StringBuilder("{\"0\":null");
                for (int i = 1; i < 10_000; i++) {
                    fields.append(",\"").append(Integer.toString(i, 36)).append("\":null");
                }
                String record = "{\"collection\":\"a\",\"id\":\"1\",\"before\":null,\"after\":" + fields + "}}";
                byte[] body = ("{\"more\":0,\"types\":{\"a\":{}},\"records\":[" + record
                        + ("," + record).repeat(records - 1) + "]}").getBytes(StandardCharsets.US_ASCII);
                check(records + " records", records == 99, () -> Answers.dryRun(body, Answers.Asked.by(List.of()), ""));
            }
        }

        private static void check(String name, boolean isGood, Runnable read) {
            boolean isRead = true;
            try {
                read.run();
            } catch (JsonReader.Wrong e) {
                isRead = false;
            }
            equal(name, isGood, isRead);
        }

        private static void refuses(String name, byte[] body, String kind) throws Exception {
            try (FakeServer fake = serving(body); Client client = new Client(fake.address(), TOKEN)) {
                Action call = switch (kind) {
                    case "query" -> () -> client.query("a");
                    case "history" -> () -> client.history(HistoryRequest.latest(1));
                    case "dry run" -> () -> client.dryRun(INSERT);
                    default -> () -> client.write(INSERT);
                };
                Class<? extends LobsterException> want = kind.equals("write")
                        ? LobsterException.UnknownOutcome.class : LobsterException.Protocol.class;
                fails(want, name, call);
            }
        }

        private static FakeServer serving(byte[] body) throws IOException {
            return new FakeServer((request, out) -> {
                FakeServer.write(out, FakeServer.JSON_HEAD + "Content-Length: " + body.length + "\r\n\r\n");
                out.write(body);
                out.flush();
                return true;
            });
        }

        /** Different names, because the reader keeps them to find two equal ones. */
        private static void names() throws Exception {
            List<String> names = new ArrayList<>();
            for (int i = 0; i < 1_000_000; i++) {
                names.add("\"" + Integer.toString(i, 36) + "\":0");
            }
            refuses("names", ("{" + String.join(",", names) + "}").getBytes(StandardCharsets.US_ASCII), "query");
        }
    }
}
