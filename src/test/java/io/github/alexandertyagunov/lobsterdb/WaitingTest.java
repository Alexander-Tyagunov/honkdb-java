package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;

import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Connections that wait for the next request. When the server has closed one, the next write must use a new one. */
final class WaitingTest {
    private static final int WRITES = 40;

    private WaitingTest() {}

    private static Client client(String scheme, int port, String roots) {
        // These tests count requests, so the client must not ask about keys.
        Client.Builder builder = Client.builder(scheme + "://127.0.0.1:" + port, TOKEN).writeKeys(false);
        return (roots.isEmpty() ? builder : builder.rootCertificates(roots.getBytes(StandardCharsets.UTF_8))).build();
    }

    private static TlsTest.Keys keys() throws Exception {
        return new TlsTest.Keys().authority("trusted").server("good", "trusted", "CN=x", "san=ip:127.0.0.1", "-1d");
    }

    private static void write(Client client, int count) throws Exception {
        for (int i = 0; i < count; i++) {
            client.write(INSERT);
            Thread.sleep(10);
        }
    }

    @Test
    static void sdk13_ClosedWaitingConnections() throws Exception {
        TlsTest.Keys keys = keys();
        for (String version : List.of("", "TLSv1.3", "TLSv1.2")) {
            // The server closes the connection after its answer, and does not tell that before.
            FakeServer.Handler handler = (request, out) -> !FakeServer.write(out, json(FakeServer.SAVED));
            boolean isTls = !version.isEmpty();
            ServerSocket listener = isTls ? keys.listen("good", version) : FakeServer.listen("127.0.0.1", 0);
            try (FakeServer fake = new FakeServer(listener, handler); Client client = client(
                    isTls ? "https" : "http", fake.port(), isTls ? keys.certificate("trusted") : "")) {
                write(client, WRITES);
                equal(version + ": requests", WRITES, fake.requests.get());
                equal(version + ": connections", WRITES, fake.connections.get());
            }
        }
    }

    /** The server ends TLS and leaves the TCP connection open. */
    @Test
    static void sdk13_EndOfTlsOnly() throws Exception {
        TlsTest.Keys keys = keys();
        AtomicInteger requests = new AtomicInteger();
        Queue<Socket> open = new ConcurrentLinkedQueue<>();
        try (ServerSocket listener = keys.listen("good", "TLSv1.3")) {
            Thread server = new Thread(() -> {
                while (true) {
                    try {
                        Socket socket = listener.accept();
                        open.add(socket);
                        String check = FakeServer.read(socket.getInputStream()).header("lobster-request-check");
                        requests.incrementAndGet();
                        FakeServer.write(socket.getOutputStream(), FakeServer.answer(200, "application/json",
                                FakeServer.CHECK + ": " + check + "\r\n", FakeServer.SAVED));
                        socket.shutdownOutput();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            server.setDaemon(true);
            server.start();
            try (Client client = client("https", listener.getLocalPort(), keys.certificate("trusted"))) {
                write(client, WRITES);
            }
            equal("requests", WRITES, requests.get());
            for (Socket socket : open) {
                socket.close();
            }
        }
    }

    /** Without a close, the same connection takes all requests. */
    @Test
    static void waitingConnectionIsUsedAgain() throws Exception {
        TlsTest.Keys keys = keys();
        for (boolean isTls : new boolean[] {false, true}) {
            ServerSocket listener = isTls ? keys.listen("good") : FakeServer.listen("127.0.0.1", 0);
            FakeServer.Handler handler = (request, out) -> FakeServer.write(out, json(FakeServer.SAVED));
            try (FakeServer fake = new FakeServer(listener, handler);
                    Client client = client(isTls ? "https" : "http", fake.port(),
                            isTls ? keys.certificate("trusted") : "")) {
                write(client, WRITES);
                Thread.sleep(1200);
                write(client, 1);
                equal("TLS " + isTls + ": connections", 1, fake.connections.get());
            }
        }
    }
}
