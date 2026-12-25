package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Certificates and versions of TLS. The keys are made for each run. */
final class TlsTest {
    /** Protects a file that lives for one test. */
    private static final String PASSWORD = "only-for-this-test";
    private static final String HERE = "san=ip:127.0.0.1";

    private TlsTest() {}

    /** Certificates in a new folder. keytool of the JDK makes them. */
    static final class Keys {
        private final Path folder;

        Keys() throws IOException {
            folder = Files.createTempDirectory("keys");
        }

        private String store() {
            return folder.resolve("keys.p12").toString();
        }

        private void run(String... options) throws Exception {
            List<String> command = new ArrayList<>(List.of(Tests.program("keytool")));
            command.addAll(List.of(options));
            command.addAll(List.of("-keystore", store(), "-storepass", PASSWORD, "-storetype", "PKCS12"));
            Tests.execute(folder, Map.of("HOME", folder.toString()), command);
        }

        /** Makes a certificate authority. */
        Keys authority(String name) throws Exception {
            run("-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + name,
                    "-ext", "bc:c=ca:true", "-ext", "ku:c=keyCertSign");
            return this;
        }

        /**
         * Makes a certificate for a server.
         *
         * @param signer the authority, or empty when the certificate signs itself
         * @param extension the names of the server, or empty
         * @param start the start of its two days, such as -1d
         */
        Keys server(String name, String signer, String dname, String extension, String start) throws Exception {
            List<String> options = new ArrayList<>(List.of("-genkeypair", "-alias", name, "-keyalg", "EC",
                    "-groupname", "secp256r1", "-dname", dname, "-startdate", start, "-validity", "2"));
            if (!signer.isEmpty()) {
                options.addAll(List.of("-signer", signer));
            }
            if (!extension.isEmpty()) {
                options.addAll(List.of("-ext", extension));
            }
            run(options.toArray(String[]::new));
            return this;
        }

        private KeyStore load() throws Exception {
            return KeyStore.getInstance(Path.of(store()).toFile(), PASSWORD.toCharArray());
        }

        String certificate(String name) throws Exception {
            return pem("CERTIFICATE", load().getCertificate(name).getEncoded());
        }

        String key(String name) throws Exception {
            return pem("PRIVATE" + " KEY", load().getKey(name, PASSWORD.toCharArray()).getEncoded());
        }

        private static String pem(String kind, byte[] content) {
            String text = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(content);
            return "-----BEGIN " + kind + "-----\n" + text + "\n-----END " + kind + "-----\n";
        }

        /** A server that shows one of the certificates. */
        SSLServerSocket listen(String name, String... versions) throws Exception {
            SSLServerSocket socket = listenAt(name, "127.0.0.1", 0);
            if (versions.length > 0) {
                socket.setEnabledProtocols(versions);
                socket.setEnabledCipherSuites(socket.getSupportedCipherSuites());
            }
            return socket;
        }

        SSLServerSocket listenAt(String name, String address, int port) throws Exception {
            KeyStore one = KeyStore.getInstance("PKCS12");
            one.load(null, null);
            KeyStore all = load();
            char[] password = PASSWORD.toCharArray();
            one.setKeyEntry(name, all.getKey(name, password), password, all.getCertificateChain(name));
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(one, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return (SSLServerSocket) context.getServerSocketFactory()
                    .createServerSocket(port, 50, InetAddress.getByName(address));
        }
    }

    private static Client client(String address, String roots) {
        return Client.builder(address, TOKEN).rootCertificates(roots.getBytes(StandardCharsets.UTF_8)).build();
    }

    private record Row(String certificate, String version, String reason) {}

    @Test
    static void sdk03_Certificates() throws Exception {
        String here = "CN=127.0.0.1";
        Keys keys = new Keys().authority("trusted").authority("other")
                .server("good", "trusted", "CN=x", HERE, "-1d").server("stranger", "other", here, HERE, "-1d")
                .server("alone", "", here, HERE, "-1d").server("old", "trusted", here, HERE, "-3d")
                .server("future", "trusted", here, HERE, "+1d")
                .server("name", "trusted", here, "san=dns:secret-name.example", "-1d")
                .server("common", "trusted", here, "", "-1d");
        String roots = keys.certificate("trusted");
        String wrong = "the certificate of the server is not valid";
        for (Row row : List.of(new Row("good", "TLSv1.3", ""), new Row("good", "TLSv1.2", ""),
                new Row("good", "TLSv1.1", "there is no secure connection"), new Row("stranger", "TLSv1.3", wrong),
                new Row("alone", "TLSv1.3", wrong), new Row("old", "TLSv1.3", wrong),
                new Row("future", "TLSv1.3", wrong),
                new Row("name", "TLSv1.3", wrong), new Row("common", "TLSv1.3", wrong),
                new Row("name", "TLSv1.2", wrong), new Row("stranger", "TLSv1.2", wrong))) {
            FakeServer.Handler handler = (request, out) -> FakeServer.write(out, FakeServer.text("ok"));
            SSLServerSocket listener = keys.listen(row.certificate, row.version);
            String address = "https://127.0.0.1:" + listener.getLocalPort();
            try (FakeServer fake = new FakeServer(listener, handler); Client client = client(address, roots);
                    Client system = new Client(address, TOKEN)) {
                if (row.version.equals("TLSv1.1")) {
                    talkWithoutCheck(fake.port(), row.version);
                }
                if (row.reason.isEmpty()) {
                    client.describe();
                    client.describe();
                } else {
                    var error = fails(LobsterException.Connection.class, row.toString(), client::describe);
                    isTrue(row + ": " + error.getMessage(), error.getMessage().contains(row.reason)
                            && !error.getMessage().contains("secret-name"));
                }
                // Without the option, nobody trusts the authority of the test.
                fails(LobsterException.Connection.class, "roots of the JVM", system::describe);
                equal(row + ": requests", row.reason.isEmpty() ? 2 : 0, fake.requests.get());
            }
        }
        for (String text : List.of("", "x", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n")) {
            fails(LobsterException.Config.class, "PEM", () -> client("https://db.example.com", text));
        }
    }

    /** Shows that the server speaks this version, so the test sees the check of the client. */
    private static void talkWithoutCheck(int port, String version) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String type) {}

            @Override
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String type) {}

            @Override
            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[0];
            }
        }}, null);
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.setEnabledProtocols(new String[] {version});
            socket.setEnabledCipherSuites(socket.getSupportedCipherSuites());
            socket.startHandshake();
            equal("version", version, socket.getSession().getProtocol());
        } catch (SSLException e) {
            throw new AssertionError("this JDK does not speak " + version + ", so the test shows nothing", e);
        }
    }

    @Test
    static void sdk01_NoPlainTextOnATlsClient() throws Exception {
        try (FakeServer fake = FakeServer.sending(FakeServer.text("ok"))) {
            LobsterException error = null;
            try (Client client = new Client("https://127.0.0.1:" + fake.port(), TOKEN)) {
                client.describe();
            } catch (LobsterException e) {
                error = e;
            }
            isTrue("a connection came", fake.connections.get() > 0);
            isTrue("all connections ended", fake.ended.tryAcquire(fake.connections.get(), 10, TimeUnit.SECONDS));
            for (byte[] bytes : fake.firstBytes) {
                // The messages do not have the bytes, because these could have the token.
                isTrue("the first byte is that of a TLS handshake", bytes.length > 0 && bytes[0] == 0x16);
                String text = new String(bytes, StandardCharsets.ISO_8859_1);
                isTrue("the token is not in the bytes", !text.contains(TOKEN));
                for (String method : List.of("GET ", "POST ", "PUT ", "HEAD ", "CONNECT ")) {
                    isTrue("no plain HTTP in the bytes", !text.contains(method));
                }
            }
            equal("requests", 0, fake.requests.get());
            isTrue("the call fails", error instanceof LobsterException.Connection);
        }
    }

    /** The random bytes of a TLS handshake can have a line feed, one other byte and a line feed. */
    @Test
    static void bytesOfTlsAreNoRequest() throws Exception {
        for (String text : List.of("\u0016\u0003\u0001\0\u0040\u0001\0\0\u003c\u0003\u0003ab\nc\nde",
                "GET / HTTP/1.1\n\n", "GET /\r\n\r\n", "GET / HTTP/1.1\r\nHost: a\r\nx\n")) {
            try {
                FakeServer.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.ISO_8859_1)));
            } catch (IOException e) {
                continue;
            }
            throw new AssertionError("the server of the tests took other bytes for a request");
        }
        String plain = "GET /v1/info HTTP/1.1\r\nHost: a\r\n\r\n";
        FakeServer.Request request =
                FakeServer.read(new ByteArrayInputStream(plain.getBytes(StandardCharsets.ISO_8859_1)));
        equal("a real request", "GET /v1/info a", request.method() + " " + request.target() + " "
                + request.header("host"));
    }

    /** The server accepts the connection and then says nothing, so only the handshake waits. */
    @Test
    static void sdk12_SlowHandshake() throws Exception {
        try (ServerSocket silent = FakeServer.listen("127.0.0.1", 0);
                Client client = Client.builder("https://127.0.0.1:" + silent.getLocalPort(), TOKEN)
                        .connectTimeout(Duration.ofMillis(400)).build()) {
            long start = System.nanoTime();
            fails(LobsterException.Timeout.class, "handshake", client::describe);
            isTrue("it took too long", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
        }
    }

    /** With https, the name must stay for the check of the certificate. */
    @Test
    static void sdk03_NameLocalhost() throws Exception {
        Keys keys = new Keys().authority("trusted").server("good", "trusted", "CN=x", "san=dns:localhost", "-1d")
                .server("wrong", "trusted", "CN=localhost", "san=dns:a.localhost", "-1d")
                // Java itself accepts the next two, because their common name is right.
                .server("no list", "trusted", "CN=localhost", "", "-1d")
                .server("no name in the list", "trusted", "CN=localhost", "san=ip:127.0.0.1", "-1d");
        for (String name : List.of("good", "wrong", "no list", "no name in the list")) {
            AtomicReference<String> host = new AtomicReference<>("");
            FakeServer.Handler handler = (request, out) -> {
                host.set(request.header("host"));
                return FakeServer.write(out, FakeServer.text("ok"));
            };
            SSLServerSocket listener = keys.listen(name);
            String authority = "localhost:" + listener.getLocalPort();
            try (FakeServer fake = new FakeServer(listener, handler);
                    Client client = client("https://" + authority, keys.certificate("trusted"))) {
                if (name.equals("good")) {
                    client.describe();
                    equal("the header Host", authority, host.get());
                } else {
                    fails(LobsterException.Connection.class, name, client::describe);
                    equal("requests", 0, fake.requests.get());
                }
            }
        }
    }
}
