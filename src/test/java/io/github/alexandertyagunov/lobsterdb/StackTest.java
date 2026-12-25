package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.LobsterException.UnknownOutcome;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.FilePlace;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** Calls from a deep recursion, when the stack of the thread is almost full. */
final class StackTest {
    /** The smallest stack that the guide names. */
    private static final int SMALL = 512 << 10;
    private static final Pattern NUMBER = Pattern.compile("case ([0-9]+)\\.");
    /** With the objects around it, this has almost all levels that an answer can have. */
    private static final String DEEP = "{\"a\":".repeat(128) + "1" + "}".repeat(128);
    private static final Object STARTED = "started";
    private static final Object SUCCESS = "success";

    private StackTest() {}

    private interface Call {
        void run(Client client, String text);
    }

    /**
     * One kind of call.
     *
     * @param want the usual result
     */
    private record Kind(String name, Object want, boolean isSaving, Call call) {}

    private static final Call WRITE = (client, text) ->
            client.write(List.of(Change.insert("notes", Map.of("a", 1))), text);
    /** Made here, because Java can never make a lambda again after it failed on a full stack. */
    private static final Types.EditFunction<RuntimeException> STOCK = record -> Map.of("stock", 4);
    private static final List<Kind> KINDS = List.of(
            new Kind("write", SUCCESS, true, WRITE),
            new Kind("lost", SUCCESS, true, WRITE),
            new Kind("tls", SUCCESS, true, WRITE),
            new Kind("edit", SUCCESS, true, (client, text) ->
                    client.edit("products", 7, List.of("stock"), STOCK, text)),
            new Kind("upload", SUCCESS, true, (client, text) -> client.uploadFile(
                    new FilePlace("notes", 1, "scan"),
                    new NewFile("a.txt", "", text.getBytes(StandardCharsets.US_ASCII)))),
            new Kind("wrong", UnknownOutcome.class, true, WRITE),
            new Kind("refused", LobsterException.Request.class, true, WRITE),
            new Kind("query", SUCCESS, false, (client, text) -> client.query(text)));

    /** Remembers the numbers of the calls that came. */
    private static final class Server implements AutoCloseable {
        final Set<Integer> came = ConcurrentHashMap.newKeySet();
        private final String kind;
        private final FakeServer fake;
        private byte[] root;
        volatile int count;
        volatile boolean isUsual;

        Server(String kind) throws Exception {
            this.kind = kind;
            fake = kind.equals("tls") ? new FakeServer(tls(), this::answers) : FakeServer.withInfo(this::answers);
        }

        private boolean answers(FakeServer.Request request, OutputStream out) throws IOException {
            if (request.target().equals("/v1/info")) {
                return FakeServer.write(out, FakeServer.json(KeysTest.WITH_KEYS));
            }
            Matcher number = NUMBER.matcher(request.text());
            boolean isFirst = number.find() && came.add(Integer.valueOf(number.group(1)));
            if (isFirst) {
                count = came.size();
            }
            if (request.target().equals("/v1/query")) {
                return FakeServer.write(out, FakeServer.json("{\"columns\":[\"id\",\"stock\"],\"types\":[\"int\","
                        + "\"int\"],\"rows\":[[\"7\",\"5\"]],\"stats\":{\"rows\":1,\"truncated\":false}}"));
            } else if (kind.equals("lost") && isFirst && !isUsual) {
                return false;
            } else if (kind.equals("wrong") && !isUsual) {
                return FakeServer.write(out, FakeServer.json("{\"committed\":" + DEEP + "}"));
            } else if (kind.equals("refused") && !isUsual) {
                return FakeServer.write(out, FakeServer.answer(400, "application/json", "",
                        "{\"error\":{\"code\":\"invalid_value\",\"message\":\"a\",\"more\":" + DEEP + "}}"));
            }
            return FakeServer.write(out, FakeServer.json("{\"committed\":true,\"inserted_ids\":[\"1\"],\"change\":7}"));
        }

        /** Makes a key and a certificate for 127.0.0.1. They are only in memory. */
        private ServerSocket tls() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keys = generator.generateKeyPair();
            Certificate certificate = certificate(keys);
            root = ("-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder().encodeToString(certificate.getEncoded())
                    + "\n-----END CERTIFICATE-----\n").getBytes(StandardCharsets.US_ASCII);
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            char[] password = "in-memory".toCharArray();
            store.setKeyEntry("own", keys.getPrivate(), password, new Certificate[] {certificate});
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            return context.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        }

        Client client() {
            Client.Builder builder = Client.builder((root == null ? "http" : "https") + "://127.0.0.1:" + fake.port(),
                    TOKEN).writeKeys(kind.equals("lost") || kind.equals("edit")).timeout(Duration.ofSeconds(10));
            // Each call over TLS makes a handshake.
            return root == null ? builder.build() : builder.rootCertificates(root).reuseConnections(false).build();
        }

        @Override
        public void close() throws IOException {
            fake.close();
        }
    }

    /** A part of a certificate in DER: its tag, its length and its content. */
    private static byte[] der(int tag, byte[]... parts) {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            content.writeBytes(part);
        }
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(tag);
        int length = content.size();
        if (length > 0xff) {
            all.write(0x82);
            all.write(length >> 8);
        } else if (length > 0x7f) {
            all.write(0x81);
        }
        all.write(length);
        all.writeBytes(content.toByteArray());
        return all.toByteArray();
    }

    private static byte[] hex(String text) {
        return HexFormat.of().parseHex(text);
    }

    /** RFC 5280, 4.1. The certificate signs itself. */
    private static Certificate certificate(KeyPair keys) throws Exception {
        DateTimeFormatter form = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'");
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        byte[] ecdsaWithSha256 = der(0x30, der(0x06, hex("2a8648ce3d040302")));
        byte[] name = der(0x30, der(0x31, der(0x30, der(0x06, hex("550403")), der(0x0c, new byte[] {'x'}))));
        byte[] days = der(0x30, der(0x17, form.format(now.minusDays(1)).getBytes(StandardCharsets.US_ASCII)),
                der(0x17, form.format(now.plusDays(1)).getBytes(StandardCharsets.US_ASCII)));
        byte[] address = der(0x30, der(0x06, hex("551d11")), der(0x04, der(0x30, der(0x87, hex("7f000001")))));
        byte[] content = der(0x30, der(0xa0, der(0x02, new byte[] {2})), der(0x02, new byte[] {1}), ecdsaWithSha256,
                name, days, name, keys.getPublic().getEncoded(), der(0xa3, der(0x30, address)));
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(keys.getPrivate());
        signature.update(content);
        byte[] all = der(0x30, content, ecdsaWithSha256, der(0x03, new byte[1], signature.sign()));
        return CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(all));
    }

    /**
     * Fills the stack, and makes a call at many levels on the way back. So the first one has almost no stack, and each
     * later one has a little more. It stops after some calls that came to the server.
     */
    private static final class Series implements Runnable {
        private final Kind kind;
        private final Server server;
        private final Client client;
        private final int step;
        private final int most;
        /** The levels of the calls and their results: STARTED, SUCCESS or an error. */
        final int[] levels = new int[1 << 16];
        final Object[] results = new Object[levels.length];
        private final String[] texts = new String[levels.length];
        int calls;
        /** All levels of the stack of this thread. */
        int depth;
        private int level;
        private int next;

        Series(Kind kind, Server server, Client client, int first, int step, int most) {
            this.kind = kind;
            this.server = server;
            this.client = client;
            this.step = step;
            this.most = most;
            next = first;
            for (int i = 0; i < texts.length; i++) {
                texts[i] = "case " + i + ".";
            }
        }

        @Override
        public void run() {
            down();
        }

        private void down() {
            depth++;
            try {
                down();
            } catch (StackOverflowError e) {
                // This is the end of the stack, or a call left no place for its result.
            }
            level++;
            if (level >= next && server.count < most && calls < levels.length) {
                next = level + step;
                levels[calls] = level;
                call(calls++);
            }
        }

        /** Keeps the result without a call of a method, because there can be no stack for one. */
        private void call(int number) {
            results[number] = STARTED;
            try {
                kind.call.run(client, texts[number]);
                results[number] = SUCCESS;
            } catch (Throwable e) {
                results[number] = e;
            }
        }

        private boolean isWanted(int number) {
            Object result = results[number];
            return result == kind.want || kind.want instanceof Class<?> type && type.isInstance(result);
        }

        /** Returns the calls that break a rule. */
        List<String> faults() {
            List<String> faults = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                boolean came = server.came.contains(i);
                Object result = results[i];
                boolean isRight = came ? isWanted(i) || result instanceof UnknownOutcome || !kind.isSaving
                        : result != SUCCESS;
                if (!isRight) {
                    faults.add("level " + levels[i] + (came ? ", came: " : ", did not come: ") + result);
                }
            }
            return faults;
        }

        /** The level from which on each call has its usual result, or -1. */
        int firstGood() {
            int first = -1;
            for (int i = calls - 1; i >= 0 && isWanted(i); i--) {
                first = levels[i];
            }
            return first;
        }
    }

    /** Runs a series, and then a usual call from another thread, which needs each lock of the client. */
    private static Series run(Kind kind, boolean isVirtual, int first, int step, int most) throws Exception {
        String name = kind.name + (isVirtual ? ", virtual thread" : "");
        try (Server server = new Server(kind.name)) {
            Client client = server.client();
            Series series = new Series(kind, server, client, first, step, most);
            Thread thread;
            if (isVirtual) {
                // JDK 21 loads some of its own classes in the first virtual thread. When they come from a call with a
                // full stack, also without this client, they stay broken.
                server.isUsual = true;
                startVirtual(() -> kind.call.run(client, "case 1000001.")).join(20_000);
                server.came.clear();
                server.count = 0;
                server.isUsual = false;
                thread = startVirtual(series);
            } else {
                thread = new Thread(null, series, "series", SMALL);
                thread.setDaemon(true);
                thread.start();
            }
            thread.join(60_000);
            isTrue(name + ": the series ends", !thread.isAlive());
            server.isUsual = true;
            Object[] last = {STARTED};
            Thread after = new Thread(() -> {
                try {
                    kind.call.run(client, "case 1000000.");
                    client.close();
                    last[0] = SUCCESS;
                } catch (Throwable e) {
                    last[0] = e;
                }
            });
            after.setDaemon(true);
            after.start();
            after.join(15_000);
            isTrue(name + ": the next call ends", !after.isAlive());
            isTrue(name + ": the next call: " + (last[0] instanceof Throwable e ? Tests.trace(e) : ""),
                    last[0] == SUCCESS);
            equal(name + ": places", 64, client.transport.connections.places.availablePermits());
            return series;
        }
    }

    /** The tests are for Java 17 too, which does not have this method. */
    private static Thread startVirtual(Runnable task) throws Exception {
        return (Thread) Thread.class.getMethod("startVirtualThread", Runnable.class).invoke(null, task);
    }

    private static void check(boolean isVirtual) throws Exception {
        for (Kind kind : KINDS) {
            Series series = run(kind, isVirtual, 1, isVirtual ? 64 : 16, 5);
            equal(kind.name, List.of(), series.faults());
            isTrue(kind.name + ": some calls have too little stack", series.results[0] != SUCCESS);
            isTrue(kind.name + ": some calls have sufficient stack", series.firstGood() > 0);
        }
    }

    @Test
    static void sdk13_AlmostFullStack() throws Exception {
        check(false);
        if (Runtime.version().feature() >= 21) {
            check(true);
        }
    }

    /** The same in a new JVM, where the first call also loads the classes of the client. */
    @Test
    static void sdk13_AlmostFullStackInANewProgram() throws Exception {
        for (String kind : List.of("write", "tls")) {
            Tests.executeJava(StackTest.class, List.of("-Xint"), List.of(kind, "platform", "1", "16", "3"));
        }
    }

    /**
     * Runs one series: KIND platform|virtual FIRST_LEVEL STEP CALLS. It prints the levels of the stack, the first
     * level where all calls are good, and the faults.
     */
    public static void main(String[] args) throws Exception {
        Kind kind = KINDS.stream().filter(k -> k.name.equals(args[0])).findFirst().orElseThrow();
        Series series = run(kind, args[1].equals("virtual"), Integer.parseInt(args[2]), Integer.parseInt(args[3]),
                Integer.parseInt(args[4]));
        List<String> faults = series.faults();
        System.out.println("depth " + series.depth + ", calls " + series.calls + ", good from level "
                + series.firstGood() + ", faults " + faults.size() + " " + faults.stream().limit(3).toList());
        // The usual result comes at the end of the series, not only errors that break no rule.
        boolean isGood = faults.isEmpty() && series.firstGood() > 0;
        if (!isGood) {
            System.out.println("the last result: " + series.results[series.calls - 1]);
        }
        System.exit(isGood ? 0 : 1);
    }
}
