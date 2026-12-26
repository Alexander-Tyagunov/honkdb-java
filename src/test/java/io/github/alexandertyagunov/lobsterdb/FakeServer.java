package io.github.alexandertyagunov.lobsterdb;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A server that sends exactly the bytes of a test. A char of an answer is one byte. */
final class FakeServer implements AutoCloseable {
    static final String JSON_HEAD =
            "HTTP/1.1 200 OK\r\nLobster-Api-Version: 1\r\nContent-Type: application/json\r\n";
    static final String EMPTY_RESULT =
            "{\"columns\":[],\"types\":[],\"rows\":[],\"stats\":{\"rows\":0,\"truncated\":false}}";
    static final String CHECK = "Lobster-Request-Check";
    static final String SAVED = "{\"committed\":true,\"inserted_ids\":[\"1\"]}";
    /** The first line of a request. */
    private static final Pattern START = Pattern.compile("[A-Z]+ [!-~]+ HTTP/1\\.[01]");

    /** A request. The names of the headers have small letters. */
    record Request(String method, String target, Map<String, String> headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            return headers.getOrDefault(name, "");
        }
    }

    interface Handler {
        /** Answers a request, and returns true when the connection stays open. */
        boolean answer(Request request, OutputStream out) throws IOException;
    }

    /** Opens a port, with or without TLS. */
    interface Opener {
        ServerSocket listen(String address, int port) throws Exception;
    }

    final AtomicInteger connections = new AtomicInteger();
    final AtomicInteger requests = new AtomicInteger();
    /** Gets one permit for each connection that ended. */
    final Semaphore ended = new Semaphore(0);
    /** The first bytes of each connection that ended, as they came. They can have a token, so no test prints them. */
    final Queue<byte[]> firstBytes = new ConcurrentLinkedQueue<>();
    private final ServerSocket listener;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final Handler handler;
    private final boolean hidesInfo;

    FakeServer(ServerSocket listener, Handler handler) {
        this(listener, handler, true);
    }

    private FakeServer(ServerSocket listener, Handler handler, boolean hidesInfo) {
        this.listener = listener;
        this.handler = handler;
        this.hidesInfo = hidesInfo;
        start(this::accept);
    }

    /**
     * The handler of this server also gets the question if it keeps keys. Each other server says no by itself and does
     * not count it, because most tests look at the one request of a call.
     */
    static FakeServer withInfo(Handler handler) throws IOException {
        return new FakeServer(listen("127.0.0.1", 0), handler, false);
    }

    /** Says that it keeps keys. The handler gets all other requests. */
    static FakeServer withKeys(Handler handler) throws IOException {
        return withInfo((request, out) -> request.target().equals("/v1/info")
                ? write(out, json(KeysTest.WITH_KEYS)) : handler.answer(request, out));
    }

    /** A client that writes with keys. */
    Client clientWithKeys() {
        return Client.builder(address(), Tests.TOKEN).writeKeys(true).build();
    }

    FakeServer(Handler handler) throws IOException {
        this(listen("127.0.0.1", 0), handler);
    }

    /** Answers each request with the same bytes. */
    static FakeServer sending(String answer) throws IOException {
        return new FakeServer((request, out) -> write(out, answer));
    }

    static ServerSocket listen(String address, int port) throws IOException {
        return new ServerSocket(port, 50, InetAddress.getByName(address));
    }

    /**
     * Sends the value of Lobster-Request-Check back with each head, as the server does. A head must come in one piece.
     */
    private static final class Echo extends OutputStream {
        private static final Pattern STATUS = Pattern.compile("HTTP/1\\.1 [0-9]{3}[^\r\n]*\r\n");
        private final OutputStream out;
        private String check = "";

        Echo(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
        }

        @Override
        public void write(byte[] bytes, int from, int count) throws IOException {
            if (!check.isEmpty()) {
                String text = new String(bytes, from, count, StandardCharsets.ISO_8859_1);
                String line = "$0" + CHECK + ": " + Matcher.quoteReplacement(check) + "\r\n";
                out.write(STATUS.matcher(text).replaceAll(line).getBytes(StandardCharsets.ISO_8859_1));
            } else {
                out.write(bytes, from, count);
            }
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }
    }

    /** Keeps the first bytes that come. */
    private static final class Recorder extends FilterInputStream {
        private static final int MOST = 1 << 14;
        private final ByteArrayOutputStream first = new ByteArrayOutputStream();

        Recorder(InputStream in) {
            super(in);
        }

        @Override
        public int read(byte[] bytes, int from, int count) throws IOException {
            int n = super.read(bytes, from, count);
            if (n > 0) {
                first.write(bytes, from, Math.min(n, MOST - first.size()));
            }
            return n;
        }
    }

    /** The stream below, for a test that sends its own value back. */
    static OutputStream raw(OutputStream out) {
        return ((Echo) out).out;
    }

    static boolean write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        return true;
    }

    private static void start(Runnable task) {
        Thread thread = new Thread(task, "fake-server");
        thread.setDaemon(true);
        thread.start();
    }

    /** An answer of the API with JSON. */
    static String json(String text) {
        return json("", text);
    }

    static String json(String id, String text) {
        return answer(200, "application/json", id.isEmpty() ? "" : "Lobster-Request-Id: " + id + "\r\n", text);
    }

    static String text(String text) {
        return answer(200, "text/plain; charset=utf-8", "", text);
    }

    /** An answer of the API. Each of the other headers ends with a new line. */
    static String answer(int status, String type, String headers, String text) {
        return "HTTP/1.1 " + status + " Some reason\r\nLobster-Api-Version: 1\r\nContent-Type: " + type + "\r\n"
                + headers + "Content-Length: " + text.length() + "\r\n\r\n" + text;
    }

    int port() {
        return listener.getLocalPort();
    }

    String address() {
        return "http://127.0.0.1:" + port();
    }

    private void accept() {
        while (true) {
            Socket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                return;
            }
            connections.incrementAndGet();
            open.add(socket);
            start(() -> talk(socket));
        }
    }

    private void talk(Socket socket) {
        Recorder recorder = null;
        try (socket) {
            recorder = new Recorder(socket.getInputStream());
            InputStream in = new BufferedInputStream(recorder);
            Echo out = new Echo(socket.getOutputStream());
            boolean isOpen = true;
            while (isOpen) {
                Request request = read(in);
                out.check = request.header(CHECK.toLowerCase(Locale.ROOT));
                if (hidesInfo && request.target().equals("/v1/info")) {
                    write(out, json(KeysTest.WITHOUT_KEYS));
                    continue;
                }
                requests.incrementAndGet();
                isOpen = handler.answer(request, out);
            }
        } catch (IOException e) {
            // The client closed the connection, or it refused the certificate.
        } finally {
            open.remove(socket);
            if (recorder != null) {
                firstBytes.add(recorder.first.toByteArray());
            }
            ended.release();
        }
    }

    /** Reads one request. Bytes that are not HTTP, such as those of TLS, are an error and not a request. */
    static Request read(InputStream in) throws IOException {
        String start = line(in);
        if (!START.matcher(start).matches()) {
            throw new IOException("not HTTP");
        }
        String[] first = start.split(" ");
        Map<String, String> headers = new HashMap<>();
        for (String line = line(in); !line.isEmpty(); line = line(in)) {
            String[] parts = line.split(": ", 2);
            // Two headers with one name show in the text.
            if (parts.length < 2) {
                throw new IOException("not HTTP");
            }
            headers.merge(parts[0].toLowerCase(Locale.ROOT), parts[1], (a, b) -> a + " AND " + b);
        }
        int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
        byte[] body = in.readNBytes(length);
        if (body.length < length) {
            throw new EOFException();
        }
        return new Request(first[0], first[1], headers, body);
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int b = in.read(); b != '\n'; b = in.read()) {
            if (b < 0) {
                throw new EOFException();
            }
            line.append((char) b);
        }
        if (line.isEmpty() || line.charAt(line.length() - 1) != '\r') {
            throw new IOException("not HTTP");
        }
        return line.substring(0, line.length() - 1);
    }

    /** Sends each request to another port of this computer and each answer back, both with one text changed. */
    static final class Relay implements AutoCloseable {
        private final ServerSocket listener = listen("127.0.0.1", 0);

        Relay(int port, String from, String to) throws IOException {
            FakeServer.start(() -> {
                while (true) {
                    try {
                        Socket client = listener.accept();
                        Socket server = new Socket("127.0.0.1", port);
                        FakeServer.start(() -> copy(client, server, from, to));
                        FakeServer.start(() -> copy(server, client, from, to));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        private static void copy(Socket from, Socket to, String text, String other) {
            byte[] buffer = new byte[1 << 16];
            try (from; to) {
                InputStream in = from.getInputStream();
                for (int n = in.read(buffer); n > 0; n = in.read(buffer)) {
                    String part = new String(buffer, 0, n, StandardCharsets.ISO_8859_1);
                    write(to.getOutputStream(), part.replace(text, other));
                }
            } catch (IOException e) {
                // One side closed the connection.
            }
        }

        String address() {
            return "http://127.0.0.1:" + listener.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            listener.close();
        }
    }

    /** Two listeners with the same port, on 127.0.0.1 and on ::1. */
    static List<ServerSocket> listenOnBoth(Opener opener) throws Exception {
        for (int i = 0; i < 50; i++) {
            ServerSocket second = opener.listen("::1", 0);
            try {
                return List.of(opener.listen("127.0.0.1", second.getLocalPort()), second);
            } catch (IOException e) {
                second.close();
            }
        }
        throw new IOException("no port is free on both addresses");
    }

    /**
     * Stops and keeps the port, so no other program can answer there. Each connection to it is refused. The port must
     * belong to a connection for that: macOS does not answer at all for a port that is only bound.
     */
    Socket refuse() throws IOException {
        SocketAddress address = listener.getLocalSocketAddress();
        stop();
        Socket holder = new Socket();
        try (ServerSocket other = listen(listener.getInetAddress().getHostAddress(), 0)) {
            // The port can have closed connections that the system still remembers.
            holder.setReuseAddress(true);
            bind(holder, address);
            holder.connect(other.getLocalSocketAddress());
        }
        return holder;
    }

    /** Waits for the port. A process that another test just started can hold a copy of the closed listener. */
    private static void bind(Socket socket, SocketAddress address) throws IOException {
        for (int i = 0; ; i++) {
            try {
                socket.bind(address);
                return;
            } catch (BindException e) {
                if (i == 200) {
                    throw e;
                }
                LockSupport.parkNanos(5_000_000);
            }
        }
    }

    @Override
    public void close() throws IOException {
        stop();
    }

    void stop() throws IOException {
        listener.close();
        for (Socket socket : open) {
            socket.close();
        }
    }
}
