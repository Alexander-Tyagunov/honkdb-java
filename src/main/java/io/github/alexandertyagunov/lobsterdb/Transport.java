package io.github.alexandertyagunov.lobsterdb;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.LobsterException.Facts;
import io.github.alexandertyagunov.lobsterdb.LobsterException.ServerText;
import io.github.alexandertyagunov.lobsterdb.Watch.End;
import io.github.alexandertyagunov.lobsterdb.Wire.Head;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Sends calls to the one server of a client, and tells what an answer or a broken connection means. */
final class Transport implements AutoCloseable {
    static final String JSON = "application/json";
    static final String BYTES = "application/octet-stream";
    static final String TEXT = "text/plain";
    static final String LINES = "application/x-ndjson";

    private static final int MAX_ERROR = 64 << 10;
    static final int MAX_ATTEMPTS = 3;
    /** The server asks for 5 s. A wrong value must not hold the caller for long. */
    private static final long MAX_RETRY_AFTER = TimeUnit.SECONDS.toMillis(10);
    /** In milliseconds. */
    static final long FIRST_DELAY = 200;
    static final long NEVER = -1;
    /** The client can try one time more, but not on a connection that had another request. */
    private static final long ON_NEW_CONNECTION = -2;
    /**
     * This header has a random value in each request, and the server sends it back. So an answer to another request,
     * from a server or a proxy with a defect, is found. It does not show who the server is: TLS does that.
     */
    static final String CHECK = "Lobster-Request-Check";
    /** The question if the server is busy, so this answer is not a reason for another try. */
    static final String READY = "/readyz";
    private static final String NOT_FROM_API = "the answer does not come from the API of LobsterDB";
    private static final String LOOK_AT_DATA = "this version of the client does not know the code. Look at what is "
            + "saved before you send the write again";

    /**
     * The codes in the API contract after which a write saved nothing. After a code of a later server, the
     * write can be saved.
     */
    static final Set<String> KNOWN_CODES = Set.of(
            "backup_running", "broken_link", "busy", "check_failed", "cursor_expired", "disk_full", "forbidden",
            "id_exists", "invalid_input", "invalid_query", "invalid_request", "invalid_value", "key_reused",
            "method_not_allowed", "name_retired", "no_backup_dir", "not_allowed", "not_found", "not_unique",
            "note_exists", "owner_only", "query_timeout", "query_too_large", "rate_limited", "record_changed",
            "record_not_found", "request_timeout", "request_too_large", "required", "result_too_large",
            "roles_can_use", "same_name", "too_many_renames", "unauthorized", "unknown_name", "write_too_large",
            "wrong_host");
    /** It is not in the list, because the write is saved. It counts only for a write with a key. */
    static final String SAVED_CODE = "saved_answer_unavailable";

    /**
     * One request, and what the client can do when it fails.
     *
     * @param fileHash the hash of the file that an upload replaces, or an empty text
     * @param isRead it changes nothing, so a lost answer is not an unknown outcome
     * @param canRepeat the client can send it again itself
     * @param isPublic it needs no token
     */
    record Call(
            String operation, String method, String target, byte[] body, String sends, String fileName,
            String fileHash, String wants, long max, boolean isFile, boolean isRead, boolean canRepeat,
            boolean isPublic) {
        /** The caller gets the first line of the answer, and reads the others itself. */
        boolean isStream() {
            return wants.equals(LINES);
        }

        @Override
        public String toString() {
            return "Call(" + operation + ")";
        }
    }

    sealed interface Outcome permits Answer, Failure {}

    /**
     * The status is 200.
     *
     * @param isReplayed the server repeats the answer to an earlier write with the same key
     * @param lines the lines after body, or null when body has all. The caller must close it
     */
    record Answer(Head head, byte[] body, boolean isReplayed, Lines lines) implements Outcome {
        String requestId() {
            return idOf(head);
        }

        @Override
        public String toString() {
            return "Answer(" + body.length + " bytes)";
        }
    }

    /** Another try can help after this time in milliseconds, or ON_NEW_CONNECTION, or NEVER. */
    record Failure(LobsterException error, long again) implements Outcome {}

    private final Address address;
    /** Only this function has the token, so no text of an object can show it. */
    private final Supplier<String> authorization;
    final long callLimit;
    private final long fileLimit;
    /**
     * A little more than the 10 minutes after which the server ends an export. Its first bytes come only after 32 KiB
     * of rows, so a query that finds few of them is quiet for a long time. A test can set another one.
     */
    long exportLimit = TimeUnit.MINUTES.toNanos(11);
    final Connections connections;
    /** A test can set another one. */
    SecureRandom random = new SecureRandom();

    Transport(Address address, String token, long callLimit, long fileLimit, Connections connections) {
        this.address = address;
        this.authorization = () -> "Authorization: Bearer " + token;
        this.callLimit = callLimit;
        this.fileLimit = fileLimit;
        this.connections = connections;
    }

    @Override
    public void close() {
        connections.close();
    }

    @Override
    public String toString() {
        return "Transport";
    }

    /** Sends a call, and sends a read again after an error that can go away. */
    Answer send(Call call) {
        return send(call, limitOf(call));
    }

    /** The time limit of a call in nanoseconds. */
    long limitOf(Call call) {
        return call.isStream() ? exportLimit : call.isFile ? fileLimit : callLimit;
    }

    /** Does the same with another limit in nanoseconds. */
    Answer send(Call call, long limit) {
        Watch watch = connections.watch(limit);
        boolean isOpen = false;
        try {
            boolean isNew = false;
            for (int attempt = 1; ; attempt++) {
                Outcome outcome = once(call, "", watch, isNew, () -> false);
                if (outcome instanceof Answer answer) {
                    isOpen = answer.lines != null;
                    return answer;
                }
                Failure failure = (Failure) outcome;
                boolean isWrong = failure.again == ON_NEW_CONNECTION;
                if (!call.canRepeat || failure.again == NEVER || isWrong && isNew || attempt == MAX_ATTEMPTS) {
                    throw failure.error;
                }
                isNew |= isWrong;
                // Many clients of one busy server must not come back at the same moment.
                long delay = Math.max(failure.again, 0) + ThreadLocalRandom.current().nextLong(FIRST_DELAY << attempt);
                if (TimeUnit.NANOSECONDS.toMillis(watch.left()) <= delay) {
                    throw failure.error;
                }
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw failure.error;
                }
            }
        } finally {
            if (!isOpen) {
                watch.close();
            }
        }
    }

    /**
     * Tries a write one time. It returns each error, because an earlier try can have saved the write.
     *
     * @param key the key of the write, or an empty text
     * @param limit the time in nanoseconds
     * @param isNew no other request used the connection
     * @param isLate runs before the first byte. When it returns true, nothing is sent
     */
    Outcome attempt(Call call, String key, long limit, boolean isNew, BooleanSupplier isLate) {
        try (Watch watch = connections.watch(limit)) {
            try {
                return once(call, key, watch, isNew, isLate);
            } catch (OutOfMemoryError | LobsterException e) {
                throw e;
            } catch (RuntimeException | Error e) {
                Failure failure = new Failure(defect(call.operation, e), NEVER);
                return watch.isSent ? sent(call, failure) : failure;
            }
        } catch (LobsterException e) {
            return new Failure(e, NEVER);
        }
    }

    /** Sends a call one time. */
    private Outcome once(Call call, String key, Watch watch, boolean isNew, BooleanSupplier isLate) {
        if (isLate.getAsBoolean()) {
            return timeIsOver(call);
        }
        String check = HexFormat.of().formatHex(randomBytes(16));
        byte[] head = head(call, check, key);
        final Wire wire;
        try {
            wire = connections.take(watch, isNew);
        } catch (IOException e) {
            // Nothing was sent, so this is clear also for a write.
            return lost(call, watch, e);
        }
        // Nothing can stand between take and this try, so each connection comes back.
        boolean isOpen = false;
        try {
            // The computer can sleep while a connection opens.
            if (isLate.getAsBoolean()) {
                return timeIsOver(call);
            }
            // From here, the server can have a part of the request.
            watch.isSent = true;
            Outcome outcome = guarded(call, () -> exchange(call, key, watch, wire, head, check));
            isOpen = outcome instanceof Answer answer && answer.lines != null;
            return outcome;
        } finally {
            if (!isOpen) {
                connections.give(wire, watch);
            }
        }
    }

    private static Failure timeIsOver(Call call) {
        return new Failure(new LobsterException.Timeout(
                Facts.of(call.operation), "the time is over, nothing was sent"), NEVER);
    }

    byte[] randomBytes(int count) {
        byte[] value = new byte[count];
        try {
            random.nextBytes(value);
        } catch (RuntimeException e) {
            throw new LobsterException.Config("the random source of this computer failed, nothing was sent");
        }
        return value;
    }

    /**
     * Makes an error of this package from a defect, so a write that was sent never ends with another one. An
     * OutOfMemoryError passes, because the program must see it.
     */
    static Outcome guarded(Call call, Supplier<Outcome> exchange) {
        try {
            return exchange.get();
        } catch (OutOfMemoryError e) {
            throw e;
        } catch (RuntimeException | Error e) {
            return sent(call, new Failure(defect(call.operation, e), NEVER));
        }
    }

    /** The error for a defect of the client. The message of a defect can have a value, so only its class is shown. */
    static LobsterException.Protocol defect(String operation, Throwable error) {
        return new LobsterException.Protocol(
                Facts.of(operation), "the client failed with the answer: " + error.getClass().getName());
    }

    private Outcome exchange(Call call, String key, Watch watch, Wire wire, byte[] head, String check) {
        IOException broken = null;
        try {
            wire.send(head, call.body);
        } catch (IOException e) {
            // A server that refuses a request can answer and close before it has read all of it.
            broken = e;
        }
        Head answer;
        try {
            answer = wire.head();
        } catch (IOException e) {
            return sent(call, lost(call, watch, broken == null ? e : broken));
        }
        // This comes before each other look at the answer, also at its status.
        if (!answer.one(CHECK.toLowerCase(Locale.ROOT)).equals(check)) {
            connections.dropIdle();
            return sent(call, new Failure(LobsterException.wrongCheck(call.operation), ON_NEW_CONNECTION));
        }
        if (answer.status() != 200) {
            return refused(call, key, wire, answer);
        }
        if (broken != null) {
            return last(call, sent(call, lost(call, watch, broken)));
        }
        try {
            if (call.isStream()) {
                Lines lines = new Lines(this, call, wire, wire.new Body(answer, call.max), watch);
                return checked(call, "", answer, lines.line(), lines);
            }
            return checked(call, key, answer, wire.body(answer, call.max), null);
        } catch (Wire.TwoAnswers e) {
            return last(call, sent(call, lost(call, watch, e)));
        } catch (IOException e) {
            return sent(call, lost(call, watch, e));
        }
    }

    /** The answer had the right check value and was not cut, so a write is not sent again after it. */
    private static Failure last(Call call, Failure failure) {
        return call.isRead ? failure : new Failure(failure.error, NEVER);
    }

    private byte[] head(Call call, String check, String key) {
        List<String> lines = new ArrayList<>();
        lines.add(call.method + " " + call.target + " HTTP/1.1");
        lines.add("Host: " + address.authority());
        lines.add("User-Agent: lobsterdb-java");
        lines.add(CHECK + ": " + check);
        lines.add("Accept: " + call.wants);
        if (!connections.keepsConnections()) {
            lines.add("Connection: close");
        }
        if (!call.isPublic) {
            lines.add(authorization.get());
        }
        if (!key.isEmpty()) {
            lines.add(WriteKeys.HEADER + ": " + key);
        }
        if (!call.sends.isEmpty()) {
            lines.add("Content-Type: " + call.sends);
        }
        if (!call.fileName.isEmpty()) {
            lines.add("Lobster-File-Name: " + call.fileName);
        }
        if (!call.fileHash.isEmpty()) {
            // Not in the address, because a proxy can write that to its log.
            lines.add("Lobster-File-Expected: " + call.fileHash);
        }
        if (!call.method.equals("GET")) {
            lines.add("Content-Length: " + call.body.length);
        }
        return Wire.bytes(lines);
    }

    private static Outcome checked(Call call, String key, Head head, byte[] body, Lines lines) {
        String reason = "";
        if (!isFromApi(head)) {
            reason = NOT_FROM_API;
        } else if (!head.one("content-type").split(";", 2)[0].strip().equalsIgnoreCase(call.wants)) {
            reason = "the answer has the wrong media type";
        }
        // Without a key, no answer is a repeated one, whatever it says.
        boolean isReplayed = !key.isEmpty() && head.one("lobster-replayed").equals("yes");
        return reason.isEmpty() ? new Answer(head, body, isReplayed, lines)
                : sent(call, new Failure(new LobsterException.Protocol(Facts.of(call.operation), reason), NEVER));
    }

    /** False for an answer of a proxy, and of the HTTP library of the server. */
    private static boolean isFromApi(Head head) {
        return head.one("lobster-api-version").equals("1");
    }

    /** Returns nothing for a text of another form, because it can come into a log. */
    private static String idOf(Head head) {
        String id = head.one("lobster-request-id");
        return id.matches("[0-9a-f]{32}") ? id : "";
    }

    /** After a part of a write was sent, a failure is an unknown outcome. Only {@link WriteKeys} can try again. */
    private static Failure sent(Call call, Failure failure) {
        return call.isRead ? failure : new Failure(failure.error.asUnknownOutcome(), failure.again);
    }

    /** The error for a call without a complete answer. */
    Failure lost(Call call, Watch watch, IOException cause) {
        Facts facts = Facts.of(call.operation);
        End end = watch.look();
        if (end == End.INTERRUPT) {
            return new Failure(new LobsterException.Timeout(facts, "the thread was interrupted"), NEVER);
        }
        // Only the messages of these two classes are from this package. Others can have an address or a part of a
        // certificate.
        if (cause instanceof Wire.Refused refused) {
            return new Failure(refused.isTooLarge ? LobsterException.tooLarge(call.operation, refused.getMessage())
                    : new LobsterException.Protocol(facts, refused.getMessage()), NEVER);
        }
        if (end == End.TIME) {
            return new Failure(new LobsterException.Timeout(facts, "there was no answer in time"), NEVER);
        }
        if (cause instanceof Connections.Failed failed) {
            return new Failure(new LobsterException.Connection(
                    call.operation, failed.getMessage()), failed.canRepeat ? 0 : NEVER);
        }
        connections.dropIdle();
        return new Failure(new LobsterException.Connection(call.operation, "the connection broke"), 0);
    }

    /** The error for a status other than 200. */
    private static Failure refused(Call call, String key, Wire wire, Head head) {
        int status = head.status();
        Facts facts = new Facts(call.operation, status, "", "", ServerText.NONE);
        // Below 400 there is no error in the body. After 101, the body is the connection itself, without an end.
        if (status >= 400 && isFromApi(head)) {
            facts = new Facts(call.operation, status, "", idOf(head), ServerText.NONE);
            byte[] body = {};
            try {
                body = wire.body(head, MAX_ERROR);
                facts = withDetails(facts, body);
            } catch (IOException | Wrong e) {
                if (JsonReader.hasRepeatedNames(body)) {
                    return sent(call, new Failure(LobsterException.repeatedName(facts), NEVER));
                }
                // Without a code, the error is not one of the API.
            }
        }
        // Only an answer of the API with a known code tells that a write saved nothing. A proxy can send each of
        // these after it passed the request on.
        String code = facts.code();
        if (!key.isEmpty() && status == 409 && code.equals(SAVED_CODE)) {
            return new Failure(new LobsterException.SavedAnswerUnavailable(facts), NEVER);
        }
        boolean isKnown = KNOWN_CODES.contains(code);
        boolean savedNothing = isKnown && (status < 500 || status == 503 || status == 507);
        boolean isLater = !call.isRead && !isKnown && !code.equals("internal");
        LobsterException error = error(facts, code.isEmpty() ? NOT_FROM_API : isLater ? LOOK_AT_DATA : "");
        if (!savedNothing && !call.isRead) {
            return new Failure(error.asUnknownOutcome(), NEVER);
        }
        boolean isBusy = (status == 429 || status == 503) && !call.target.equals(READY);
        return new Failure(error, isBusy ? retryAfter(head) : NEVER);
    }

    private static LobsterException error(Facts facts, String reason) {
        int status = facts.status();
        if (status == 409 && facts.code().equals("record_changed")) {
            // The text of the server could tell what the other client wrote, so only the position stays.
            ServerText text = new ServerText("", "", -1, -1, facts.text().position());
            return new LobsterException.RecordChanged(
                    new Facts(facts.operation(), status, facts.code(), facts.requestId(), text), reason);
        } else if (status == 409 && facts.code().equals("roles_can_use")) {
            return new LobsterException.RolesCanUse(facts);
        } else if (status == 409 && facts.code().equals("note_exists")) {
            return new LobsterException.NoteExists(facts);
        } else if (status == 401 || status == 403) {
            return new LobsterException.Auth(facts, reason);
        } else if (status == 408) {
            return new LobsterException.Timeout(facts, reason);
        } else if (status == 429 || status == 503) {
            return new LobsterException.Busy(facts, reason);
        } else if (status >= 500) {
            return new LobsterException.Server(facts, reason);
        } else if (status >= 400) {
            return new LobsterException.Request(facts, reason);
        }
        return new LobsterException.Protocol(facts, reason);
    }

    /** The time that the server asks for. Without one, the server does not ask for another try. */
    static long retryAfter(Head head) {
        String seconds = head.one("retry-after");
        return seconds.matches("[0-9]{1,5}")
                ? Math.min(TimeUnit.SECONDS.toMillis(Long.parseLong(seconds)), MAX_RETRY_AFTER) : NEVER;
    }

    /** Adds the error of the API. Without a code it is not one, and nothing changes. */
    static Facts withDetails(Facts facts, byte[] body) {
        var read = new Object() {
            String code = "";
            String message = "";
            String hint = "";
            long start = -1;
            long end = -1;
            long position;
        };
        JsonReader.read(body, JsonReader.MAX_ANSWER_DEPTH, in -> {
            in.members(Answers.NAMES, outer -> {
                if (!outer.equals("error")) {
                    in.skip();
                    return;
                }
                in.members(Answers.NAMES, name -> {
                    switch (name) {
                        case "code" -> read.code = in.text();
                        case "message" -> read.message = in.text();
                        case "hint" -> read.hint = in.text();
                        case "start" -> read.start = in.count();
                        case "end" -> read.end = in.count();
                        case "position" -> read.position = in.count();
                        default -> in.skip();
                    }
                });
            });
            return null;
        });
        // The code is in the text of the error, so it has only letters and _.
        if (!read.code.matches("[a-z_]{1,40}")) {
            return facts;
        }
        boolean hasSpan = read.start >= 0 && read.end >= read.start && read.end <= Client.MAX_REQUEST;
        ServerText text = new ServerText(read.message, read.hint, hasSpan ? (int) read.start : -1,
                hasSpan ? (int) read.end : -1, (int) Math.min(read.position, Integer.MAX_VALUE));
        return new Facts(facts.operation(), facts.status(), read.code, facts.requestId(), text);
    }
}
