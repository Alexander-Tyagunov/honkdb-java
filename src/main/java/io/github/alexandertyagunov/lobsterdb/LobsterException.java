package io.github.alexandertyagunov.lobsterdb;

import java.util.StringJoiner;

/**
 * Each error of the client. A subclass tells what a program can do about it.
 *
 * <p>The message has the operation, the status, the code and a fixed reason of this package. It never has a
 * value, a token, an address or a text of the server. There is no cause, because the text of an exception of
 * the Java library can have a part of an answer or of a certificate.
 *
 * <p>"Nothing was saved" is not certain after a write with a {@link #code()} that this version of the client does not
 * know. The message then says: look at what is saved.
 *
 * <p>The names can change until the first release.
 */
public abstract sealed class LobsterException extends RuntimeException {
    private static final long serialVersionUID = 1;

    private final String operation;
    private final int status;
    private final String code;
    private final String requestId;
    private final String reason;
    // Serialization must not copy the text of the server to a file or to another computer.
    private transient ServerText details = ServerText.NONE;

    /** Text of the server, which can have data. */
    record ServerText(String message, String hint, int start, int end, int position) {
        static final ServerText NONE = new ServerText("", "", -1, -1, 0);

        @Override
        public String toString() {
            return "ServerText";
        }
    }

    /** What an answer tells about an error. The code and the ID are empty when the API did not send them. */
    record Facts(String operation, int status, String code, String requestId, ServerText text) {
        static Facts of(String operation) {
            return new Facts(operation, 0, "", "", ServerText.NONE);
        }

        @Override
        public String toString() {
            return "Facts";
        }
    }

    private LobsterException(Facts facts, String reason) {
        super(text(facts, reason));
        operation = facts.operation;
        status = facts.status;
        code = facts.code;
        requestId = facts.requestId;
        this.reason = reason;
        details = facts.text;
    }

    private static String text(Facts facts, String reason) {
        StringJoiner text = new StringJoiner(": ");
        if (!facts.operation.isEmpty()) {
            text.add(facts.operation);
        }
        if (facts.status != 0) {
            text.add("status " + facts.status);
        }
        if (!facts.code.isEmpty()) {
            text.add(facts.code);
        }
        if (!reason.isEmpty()) {
            text.add(reason);
        }
        return text.toString();
    }

    /** The call, such as "query". It is empty when nothing was sent. */
    public String operation() {
        return operation;
    }

    /** The HTTP status, or 0 when no answer with an error is the reason. */
    public int status() {
        return status;
    }

    /**
     * The reason for programs, such as "not_unique". It is empty when the answer does not come from the API. The
     * server can have codes that are not in its documentation yet. Four codes come only from the client:
     * "repeated_name" for an answer with an object that has a name twice, "answer_too_large" for an answer over a
     * limit of this client, "request_check_failed" for an answer that has no proof that it is for this request, and
     * "file_hash_mismatch" for a file whose content does not have the hash that the server sent.
     * {@link Client#edit} also makes "record_not_found" itself, with
     * the status 0, when its query finds no record.
     */
    public String code() {
        return code;
    }

    /** Finds the call in the log of the server. It can be empty. */
    public String requestId() {
        return requestId;
    }

    /**
     * The text of the server. It can have names of collections, fields and choices, and names from the
     * request. Do not log it or show it to other persons.
     */
    public String serverMessage() {
        return text().message;
    }

    /** How to correct the input. It can have names, as {@link #serverMessage()}. */
    public String serverHint() {
        return text().hint;
    }

    /** The index in the text of the query where the wrong part starts, or -1. */
    public int start() {
        return text().start;
    }

    /** The index in the text of the query after the wrong part, or -1. */
    public int end() {
        return text().end;
    }

    /**
     * The number of the change that is the reason, starting with 1. It is 0 when no single change is. For
     * {@link Client#load}, it is the number of the line, so 2 is the first change.
     */
    public int position() {
        return text().position;
    }

    private ServerText text() {
        // It is null after serialization.
        return details == null ? ServerText.NONE : details;
    }

    /** The server counts bytes of UTF-8. Java counts chars. */
    LobsterException locateIn(String query) {
        ServerText text = text();
        if (text.start >= 0) {
            details = new ServerText(
                    text.message, text.hint, charIndex(query, text.start), charIndex(query, text.end),
                    text.position);
        }
        return this;
    }

    private static int charIndex(String text, int bytes) {
        int index = 0;
        while (index < text.length() && bytes > 0) {
            int c = text.codePointAt(index);
            bytes -= c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4;
            index += Character.charCount(c);
        }
        return index;
    }

    /** The error for a write that was sent, with the same facts and reason. */
    UnknownOutcome asUnknownOutcome() {
        if (this instanceof UnknownOutcome unknown) {
            return unknown;
        }
        return new UnknownOutcome(new Facts(operation, status, code, requestId, text()), reason);
    }

    /** Adds this fact to an error that does not tell it. */
    LobsterException withNothingSaved() {
        String all = reason + (reason.isEmpty() ? "" : ", ") + "nothing was saved";
        if (this instanceof Timeout) {
            return new Timeout(new Facts(operation, status, code, requestId, text()), all);
        }
        return this instanceof Connection ? new Connection(operation, all) : this;
    }

    /** The error of a write, made from that of the question before it. It is a new object, for its own thread. */
    LobsterException asNotSent(String write) {
        Facts facts = new Facts(write, status, code, requestId, text());
        String all = reason + (reason.isEmpty() ? "" : ": ")
                + "the client could not ask the server about keys, nothing was sent";
        if (this instanceof Auth) {
            return new Auth(facts, all);
        } else if (this instanceof Busy) {
            return new Busy(facts, all);
        } else if (this instanceof Connection) {
            return new Connection(write, all);
        } else if (this instanceof Server) {
            return new Server(facts, all);
        } else if (this instanceof Timeout) {
            return new Timeout(facts, all);
        } else if (this instanceof Protocol) {
            return new Protocol(facts, all);
        }
        return this instanceof Config ? new Config(all) : new Request(facts, all);
    }

    static Request refuse(String reason) {
        return new Request(Facts.of(""), reason);
    }

    /** Two programs can read such an answer in two ways, so the client does not use any part of it. */
    static Protocol repeatedName(Facts facts) {
        return new Protocol(new Facts(facts.operation, facts.status, "repeated_name", facts.requestId, ServerText.NONE),
                "an object in the answer has a name twice");
    }

    /** An answer over a limit of this client. The text has only the limit, and nothing of the answer. */
    static Protocol tooLarge(String operation, String reason) {
        return new Protocol(new Facts(operation, 0, "answer_too_large", "", ServerText.NONE), reason);
    }

    /** The answer can be for another request, so the error has no part of it. */
    static Protocol wrongCheck(String operation) {
        return new Protocol(new Facts(operation, 0, "request_check_failed", "", ServerText.NONE),
                "the answer has no proof that it is for this request. This needs a server that "
                        + "sends the header " + Transport.CHECK + " back, as LobsterDB 0.2.0 and later versions do");
    }

    /** The content of a download is not that of the file, or the server told the hash of another one. */
    static Protocol wrongFile() {
        return new Protocol(new Facts("download", 0, "file_hash_mismatch", "", ServerText.NONE),
                "the content of the file does not have the hash that the server sent");
    }

    static Protocol notLobster(String operation) {
        return new Protocol(Facts.of(operation), "the answer is not one of a LobsterDB server");
    }

    /** An option, the address or the token is not valid. */
    public static final class Config extends LobsterException {
        private static final long serialVersionUID = 1;

        Config(String reason) {
            super(Facts.of(""), reason);
        }
    }

    /** There is no connection, or it broke. A write was not sent. */
    public static final class Connection extends LobsterException {
        private static final long serialVersionUID = 1;

        Connection(String operation, String reason) {
            super(Facts.of(operation), reason);
        }
    }

    /** There was no answer in time, or the thread of the caller was interrupted. No write was saved. */
    public static final class Timeout extends LobsterException {
        private static final long serialVersionUID = 1;

        Timeout(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /** The server does not accept the token, or its role does not permit the call. */
    public static final class Auth extends LobsterException {
        private static final long serialVersionUID = 1;

        Auth(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /** The client or the server refused the input. Nothing was saved. */
    public static sealed class Request extends LobsterException {
        private static final long serialVersionUID = 1;

        Request(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /**
     * Roles of the database would see or write a new field. Nothing was saved. A person decides if they can, see
     * {@link Types.Change#rolesCanUse}.
     */
    public static final class RolesCanUse extends Request {
        private static final long serialVersionUID = 1;

        RolesCanUse(Facts facts) {
            super(facts, "roles of the database would see or write the new field. A person decides if they can");
        }
    }

    /**
     * The topic of a note has another text. Nothing was saved. Read the note with {@link Client#recall}, decide, and
     * send its version with {@link Memory.NewNote#replaces}.
     */
    public static final class NoteExists extends Request {
        private static final long serialVersionUID = 1;

        NoteExists(Facts facts) {
            super(facts, "the topic has another text. Read it with recall, decide, and send its version with replaces");
        }
    }

    /**
     * A record no longer has the values or the file that the write expects. Nothing was saved. Read the record again
     * before you decide what to write.
     */
    public static final class RecordChanged extends LobsterException {
        private static final long serialVersionUID = 1;

        RecordChanged(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /** The server has no place for the call now. Nothing was saved. */
    public static final class Busy extends LobsterException {
        private static final long serialVersionUID = 1;

        Busy(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /** The server failed. After a write, this is only a full disk, and nothing was saved. */
    public static final class Server extends LobsterException {
        private static final long serialVersionUID = 1;

        Server(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /** The answer is not one of a LobsterDB server, or it is too large. */
    public static final class Protocol extends LobsterException {
        private static final long serialVersionUID = 1;

        Protocol(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /**
     * A write was sent, but there is no clear answer. It can be saved. Look at the data before you send it
     * again. This is not a {@link Timeout} or a {@link Connection}, so a program that repeats after those does
     * not repeat a write.
     */
    public static final class UnknownOutcome extends LobsterException {
        private static final long serialVersionUID = 1;

        UnknownOutcome(Facts facts, String reason) {
            super(facts, reason);
        }
    }

    /**
     * An earlier try of this call saved the write, but the server cannot show its answer any more, for example because
     * the token has fewer rights now. Do not send the write again. This is not a {@link Request} or an
     * {@link UnknownOutcome}. It comes only with {@link Client.Builder#writeKeys}.
     */
    public static final class SavedAnswerUnavailable extends LobsterException {
        private static final long serialVersionUID = 1;

        SavedAnswerUnavailable(Facts facts) {
            super(facts, "the write is saved, but its answer cannot be shown. Do not send it again");
        }
    }
}
