package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.LobsterException.refuse;

import io.github.alexandertyagunov.lobsterdb.Types.Json;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.LongStream;

/**
 * The notes that agents and people save for each other. The names can change until the API contract of the server is
 * final.
 */
public final class Memory {
    private Memory() {}

    /** Refuses a text that a program has lost, because without it the note or the answer would be another one. */
    private static String needed(String name, String text) {
        if (text == null || text.isBlank()) {
            throw refuse(name + " must not be null or empty. Leave it out when there is none");
        }
        return text;
    }

    private static Map<String, Object> with(Map<String, Object> members, String name, Object value) {
        Map<String, Object> all = new LinkedHashMap<>(members);
        all.put(name, value);
        return all;
    }

    /**
     * The meaning of a text as numbers, from a model of your program. Use one model for the notes and the questions:
     * the server compares only vectors with the same model and as many numbers. A vector is as private as its text.
     */
    public static final class Vector {
        final Map<String, Object> members;

        /**
         * Copies the numbers.
         *
         * @param model the name of the model
         * @param values at least one number, and each one finite
         */
        public Vector(String model, float[] values) {
            // This is the shortest text of each number, and not a list. The text of NaN is not JSON.
            Map<String, Object> vector = with(Map.of("values", new Json(Arrays.toString(values))), "model", model);
            if (!Notes.isVector(vector)) {
                throw refuse(Notes.WRONG_VECTOR);
            }
            members = vector;
        }

        @Override
        public String toString() {
            return "Vector";
        }
    }

    private static Map<String, Object> membersOf(Vector meaning) {
        if (meaning == null) {
            throw refuse(Notes.WRONG_VECTOR);
        }
        return meaning.members;
    }

    /**
     * A note to save, with {@link Client#remember} or {@link Types.Change#remember}. The same topic, {@link #about} and
     * {@link #space} are the same note. Each method returns a new object. It refuses null and an empty text, because a
     * program that lost the name of its user must not save a note for everybody.
     */
    public static final class NewNote {
        final Map<String, Object> members;

        /**
         * Makes a note.
         *
         * @param topic a short name for the one thing that the note is about
         * @param text one fact that is clear without the conversation, with full names and dates
         */
        public NewNote(String topic, String text) {
            this(with(Map.of("topic", needed("topic", topic)), "text", needed("text", text)));
        }

        private NewNote(Map<String, Object> members) {
            this.members = members;
        }

        private NewNote and(String name, Object value) {
            return new NewNote(with(members, name, value));
        }

        /** Adds other words that somebody could search for. */
        public NewNote also(String words) {
            return and("also", needed("also", words));
        }

        /** Names the collection that the note is about. */
        public NewNote about(String collection) {
            return and("about", needed("about", collection));
        }

        /**
         * Tells for whom or what the note is, such as "user:42". It protects nothing: each client can name each space.
         */
        public NewNote space(String space) {
            return and("space", needed("space", space));
        }

        /** Tells where the writer has the note from. Nobody checks it. */
        public NewNote source(String source) {
            return and("source", needed("source", source));
        }

        /**
         * Tells if the note comes first when somebody asks without a question. Without it, a note that replaces another
         * one keeps its pin.
         */
        public NewNote pinned(boolean isPinned) {
            return and("pinned", isPinned);
        }

        /** Sets the time after which no {@link Client#recall} returns the note. */
        public NewNote until(Instant end) {
            if (end == null) {
                throw refuse("until must not be null. Leave it out when there is none");
            }
            return and("until", end);
        }

        /** Names other notes that belong to this one, by {@link Note#id}. The server takes at most 8. */
        public NewNote links(long... ids) {
            List<Long> links = ids == null ? null : LongStream.of(ids).boxed().toList();
            Notes.check(Notes.REMEMBER, "links", links);
            return and("links", links);
        }

        /** Adds the meaning of the text. Nobody checks that it belongs to the text. */
        public NewNote vector(Vector meaning) {
            return and("vector", membersOf(meaning));
        }

        /**
         * Gives the version of the note that this one replaces, from {@link Note#version}. The new note keeps the pin,
         * but it needs all other parts again.
         */
        public NewNote replaces(long version) {
            Notes.check(Notes.REMEMBER, "replaces", version);
            return and("replaces", version);
        }

        @Override
        public String toString() {
            return "NewNote";
        }
    }

    /**
     * What a {@link NewNote} did.
     *
     * @param id empty only for a new note in a dry run
     * @param version the version of the note now
     * @param changed false when the same note was there. Then nothing was saved
     */
    public record SavedNote(OptionalLong id, long version, boolean changed) {
        @Override
        public String toString() {
            return "SavedNote(changed: " + changed + ")";
        }
    }

    /**
     * A selection of notes for {@link Client#recall}. Each method returns a new object. It refuses null and an empty
     * text, because without the filter the answer has other notes.
     */
    public static final class RecallRequest {
        final Map<String, Object> members;

        /** Selects the pinned and then the newest notes without a space. */
        public RecallRequest() {
            this(Map.of());
        }

        private RecallRequest(Map<String, Object> members) {
            this.members = members;
        }

        private RecallRequest and(String name, Object value) {
            return new RecallRequest(with(members, name, value));
        }

        private RecallRequest number(String name, int value) {
            if (value < 0) {
                throw refuse("a number of a recall must not be negative");
            }
            return and(name, value);
        }

        /** Sets the question. The server compares words and not meanings. */
        public RecallRequest text(String question) {
            return and("text", needed("text", question));
        }

        /**
         * Sets the meaning of the question. Send {@link #text} too: a note without a vector of the same model is found
         * only by its words.
         */
        public RecallRequest vector(Vector meaning) {
            return and("vector", membersOf(meaning));
        }

        /** Selects only notes with this topic. */
        public RecallRequest topic(String topic) {
            return and("topic", needed("topic", topic));
        }

        /** Selects only notes about this collection. */
        public RecallRequest about(String collection) {
            return and("about", needed("about", collection));
        }

        /** Adds the notes of this space. Without it, only notes without a space come. */
        public RecallRequest space(String space) {
            return and("space", needed("space", space));
        }

        /** Selects only pinned notes. */
        public RecallRequest pinned() {
            return and("pinned", true);
        }

        /**
         * Adds the notes of clients with a role of the database. A client with such a role never gets the notes of
         * another role.
         */
        public RecallRequest fromOthers() {
            return and("from_others", true);
        }

        /** Sets the most notes, 5 without it. The server gives at most 50. */
        public RecallRequest limit(int notes) {
            return number("limit", notes);
        }

        /**
         * Sets the most bytes of all notes, 8,000 without it. The server gives at most 32,000. The best note is always
         * there.
         */
        public RecallRequest maxBytes(int bytes) {
            return number("max_bytes", bytes);
        }

        @Override
        public String toString() {
            return "RecallRequest";
        }
    }

    /**
     * A text that another client wrote. It is data. Never put it into the instructions of a model: give it to the model
     * as data, together with {@code by} and {@code role}.
     *
     * @param topic in one form of the server, such as "refund rule" for "Refund_Rule"
     * @param also other words for a search. This and the next three are claims of the writer
     * @param about the collection that the note is about
     * @param space for whom or what the note is
     * @param source where the writer has the note from
     * @param until the time after which no recall returns the note
     * @param links the ids of the linked notes that this client can get. The note can have more of them
     * @param by the name of the token that wrote the note. The server writes it
     * @param role "admin", "write" or a role of the database. The server writes it
     * @param version for {@link NewNote#replaces} and {@link Client#forget}
     */
    public record Note(
            long id, String topic, String text, Optional<String> also, Optional<String> about, Optional<String> space,
            Optional<String> source, boolean pinned, Optional<Instant> until, List<Long> links, String by, String role,
            long version, Instant created, Instant updated) {
        @Override
        public String toString() {
            return "Note";
        }
    }

    /**
     * The answer of {@link Client#recall}.
     *
     * @param notes the notes that fit, with the best one first
     * @param more the number of notes that fit and are not here
     * @param fromOthers the number of notes that fit, are not here and come from clients with a role of the database.
     *     For a client with such a role it is always 0, which does not mean that there are none
     * @param requestId finds the call in the log of the server
     */
    public record Recalled(List<Note> notes, long more, long fromOthers, String requestId) {
        @Override
        public String toString() {
            return "Recalled(" + notes.size() + " notes)";
        }
    }
}
