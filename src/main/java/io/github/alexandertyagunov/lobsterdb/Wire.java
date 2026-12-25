package io.github.alexandertyagunov.lobsterdb;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One connection that speaks HTTP/1.1. It accepts only the exact form of an answer, so another program cannot make
 * the client see a different answer than the one that the server sent.
 *
 * <p>The HTTP client of the Java library is not used: options of the JVM can make it repeat a write, skip the check
 * of the host name and log the token.
 */
final class Wire implements Closeable {
    private static final int MAX_HEAD = 32 << 10;
    private static final int MAX_EARLY_ANSWERS = 8;
    private static final Pattern STATUS =
            Pattern.compile("HTTP/1\\.1 ([1-9][0-9]{2})(?: [^\\x00-\\x08\\x0a-\\x1f\\x7f]*)?");
    private static final Pattern FIELD =
            Pattern.compile("([!#$%&'*+.^_`|~0-9A-Za-z-]+):([^\\x00-\\x08\\x0a-\\x1f\\x7f]*)");
    private static final Pattern LENGTH = Pattern.compile("[0-9]{1,15}");
    private static final Pattern CHUNK = Pattern.compile("([0-9a-fA-F]{1,8})[ \\t]*(?:;.*)?");

    /** More bytes came after the answer. */
    static final class TwoAnswers extends IOException {
        private static final long serialVersionUID = 1;

        TwoAnswers() {
            super("there are two answers");
        }
    }

    /** The answer has the form of HTTP, but it is not one that this client accepts. */
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1;

        final boolean isTooLarge;

        Refused(String reason) {
            this(reason, false);
        }

        private Refused(String reason, boolean isTooLarge) {
            super(reason);
            this.isTooLarge = isTooLarge;
        }

        /** The health of a server has a limit below 1 MiB. A longer answer to this is not one of LobsterDB. */
        static Refused tooLarge(long max) {
            long mebibytes = max >> 20;
            String reason = "the answer is too large";
            return mebibytes == 0 ? new Refused(reason)
                    : new Refused(reason + " for this client (limit " + mebibytes + " MiB)", true);
        }
    }

    /** The status and the headers of an answer. The names have small letters. */
    record Head(int status, Map<String, List<String>> headers) {
        /** The value of a header that is there exactly once, or an empty text. */
        String one(String name) {
            List<String> values = headers.getOrDefault(name, List.of());
            return values.size() == 1 ? values.get(0) : "";
        }

        @Override
        public String toString() {
            return "Head(" + status + ")";
        }
    }

    /** The bytes of a body that go to the system at once. For each thread, Java keeps a buffer of this size. */
    private static final int PART = 64 << 10;

    private final SocketChannel channel;
    private final Socket raw;
    private final InputStream in;
    private final OutputStream out;
    private final byte[] buffer = new byte[16 << 10];
    private int at;
    private int end;
    private int headLeft;
    private boolean isWhole;
    private boolean wasUsed;
    private boolean isUsedAgain;
    /** The time when the last answer ended. */
    long idleSince;

    /**
     * Takes a new connection.
     *
     * @param channel the TCP connection
     * @param socket its socket, or TLS over it
     */
    Wire(SocketChannel channel, Socket socket) throws IOException {
        this.channel = channel;
        this.raw = channel.socket();
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    void guard(Watch watch) {
        watch.guard(raw);
    }

    /** Closes the TCP connection. To close the TLS socket could wait for a write that does not end. */
    @Override
    public void close() {
        try {
            raw.close();
        } catch (IOException e) {
            // It is closed, or it cannot be used.
        }
    }

    /**
     * Tells if a waiting connection cannot take a request: the server has closed it, or sent bytes that nobody asked
     * for. They could look like the answer to the next request, and with TLS they can also be the end of TLS. This
     * does not wait. The server can still close the connection right after it.
     */
    boolean isStale() {
        try {
            if (at < end || in.available() > 0) {
                return true;
            }
            channel.configureBlocking(false);
            // It gives 0 when there is nothing to read, and -1 at the end.
            boolean isQuiet = channel.read(ByteBuffer.allocate(1)) == 0;
            channel.configureBlocking(true);
            return !isQuiet;
        } catch (IOException e) {
            return true;
        }
    }

    /** Sends a request. When this fails, the server can already have sent an answer. */
    void send(byte[] head, byte[] body) throws IOException {
        isWhole = false;
        isUsedAgain = wasUsed;
        wasUsed = true;
        if (body.length <= buffer.length) {
            byte[] all = new byte[head.length + body.length];
            System.arraycopy(head, 0, all, 0, head.length);
            System.arraycopy(body, 0, all, head.length, body.length);
            out.write(all);
        } else {
            out.write(head);
            for (int from = 0; from < body.length; from += PART) {
                out.write(body, from, Math.min(PART, body.length - from));
            }
        }
        out.flush();
    }

    /** Reads the head of the answer, and skips those with a status such as 100. */
    Head head() throws IOException {
        headLeft = MAX_HEAD;
        for (int i = 0; i <= MAX_EARLY_ANSWERS; i++) {
            Matcher first = STATUS.matcher(line());
            if (!first.matches()) {
                throw new IOException("not HTTP/1.1");
            }
            Head head = new Head(Integer.parseInt(first.group(1)), headers());
            // After 101, the connection speaks another protocol.
            if (head.status >= 200 || head.status == 101) {
                return head;
            }
        }
        throw new IOException("too many early answers");
    }

    private Map<String, List<String>> headers() throws IOException {
        Map<String, List<String>> headers = new HashMap<>();
        for (String line = line(); !line.isEmpty(); line = line()) {
            Matcher field = FIELD.matcher(line);
            if (!field.matches()) {
                throw new IOException("not a header");
            }
            headers.computeIfAbsent(field.group(1).toLowerCase(Locale.ROOT), name -> new ArrayList<>(1))
                    .add(field.group(2).strip());
        }
        return headers;
    }

    /** Reads a line that ends with CR and LF. Each other form of the end is an error. */
    private String line() throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int b = read();
            if (--headLeft < 0) {
                throw new IOException("the head is too large");
            }
            if (b == '\r') {
                if (read() != '\n') {
                    throw new IOException("not the end of a line");
                }
                return line.toString();
            }
            if (b == '\n') {
                throw new IOException("not the end of a line");
            }
            line.append((char) b);
        }
    }

    private int read() throws IOException {
        if (at == end) {
            fill();
        }
        return buffer[at++] & 0xFF;
    }

    private void fill() throws IOException {
        int count = in.read(buffer);
        if (count <= 0) {
            throw new EOFException("the connection ended");
        }
        at = 0;
        end = count;
    }

    /** Reads the body to its end. A body without a length is an error, because nobody could see that it is cut. */
    byte[] body(Head head, long max) throws IOException {
        List<String> lengths = head.headers.getOrDefault("content-length", List.of());
        List<String> codings = head.headers.getOrDefault("transfer-encoding", List.of());
        if (head.headers.containsKey("content-encoding")) {
            throw new Refused("the answer is compressed");
        }
        if (lengths.isEmpty() && codings.isEmpty()) {
            throw new Refused("the answer has no length");
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream(1024);
        if (codings.isEmpty() && lengths.size() == 1 && LENGTH.matcher(lengths.get(0)).matches()) {
            take(body, Long.parseLong(lengths.get(0)), max);
        } else if (lengths.isEmpty() && codings.size() == 1 && codings.get(0).equalsIgnoreCase("chunked")) {
            chunks(body, max);
        } else {
            throw new IOException("the length of the answer is not clear");
        }
        List<String> connection = head.headers.getOrDefault("connection", List.of());
        // One request has one answer. On a connection with an earlier request, the first of two answers can be a late
        // one to that request.
        boolean hasMore = at < end || in.available() > 0;
        if (hasMore && isUsedAgain) {
            throw new TwoAnswers();
        }
        isWhole = !hasMore && connection.stream().noneMatch(v -> v.toLowerCase(Locale.ROOT).contains("close"));
        return body.toByteArray();
    }

    private void chunks(ByteArrayOutputStream body, long max) throws IOException {
        while (true) {
            headLeft = MAX_HEAD;
            Matcher size = CHUNK.matcher(line());
            if (!size.matches()) {
                throw new IOException("not a chunk");
            }
            long length = Long.parseLong(size.group(1), 16);
            if (length == 0) {
                headers();
                return;
            }
            take(body, length, max);
            if (!line().isEmpty()) {
                throw new IOException("not the end of a chunk");
            }
        }
    }

    /** Reads this many bytes. The memory grows with the bytes that arrive, and not with the length in the head. */
    private void take(ByteArrayOutputStream body, long length, long max) throws IOException {
        if (length > max - body.size()) {
            throw Refused.tooLarge(max);
        }
        for (long left = length; left > 0; ) {
            if (at == end) {
                fill();
            }
            int part = (int) Math.min(left, end - at);
            body.write(buffer, at, part);
            at += part;
            left -= part;
        }
    }

    /** Tells if the answer was read to its end, so the connection can take another request. */
    boolean canBeUsedAgain() {
        return isWhole;
    }

    /** The bytes of a head. Each value is checked before, and this makes sure that no value adds a line. */
    static byte[] bytes(List<String> lines) {
        StringBuilder head = new StringBuilder(256);
        for (String line : lines) {
            if (!line.chars().allMatch(c -> c >= ' ' && c <= '~')) {
                throw LobsterException.refuse("the request is not valid");
            }
            head.append(line).append("\r\n");
        }
        return head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII);
    }
}
