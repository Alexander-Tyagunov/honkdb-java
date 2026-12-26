package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.Answers.needed;
import static io.github.alexandertyagunov.lobsterdb.LobsterException.refuse;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * The types of {@link Client#tryPattern}. The names can change: the server says that this part of its API is a draft.
 *
 * <p>Each place is a number of bytes in UTF-8, and not of {@code char}.
 */
public final class Patterns {
    private static final int MAX_ENTRIES = 10_000;

    private Patterns() {}

    /** A pattern with the texts and the field to try. Each method returns a new object. */
    public static final class PatternRequest {
        final String pattern;
        final List<String> values;
        final Map<String, String> column;

        /** Asks only for an explanation of the pattern. */
        public PatternRequest(String pattern) {
            this(pattern, List.of(), Map.of());
        }

        private PatternRequest(String pattern, List<String> values, Map<String, String> column) {
            if (pattern == null) {
                throw refuse("a pattern must not be null");
            }
            this.pattern = pattern;
            this.values = values;
            this.column = column;
        }

        /** Sets the texts to try. The server takes at most 20 with 64 KiB together. */
        public PatternRequest values(List<String> texts) {
            if (texts == null || texts.stream().anyMatch(text -> text == null)) {
                throw refuse("a text to try must not be null");
            }
            return new PatternRequest(pattern, List.copyOf(texts), column);
        }

        /**
         * Tries the pattern on all values of a field with the type string or choice. It refuses null and an empty name,
         * because without the field the answer looks as if nothing breaks the pattern.
         */
        public PatternRequest field(String collection, String field) {
            if (Values.isBlank(collection) || Values.isBlank(field)) {
                throw refuse("a pattern needs the name of a collection and of a field. Without a field, leave it out");
            }
            return new PatternRequest(pattern, values, new TreeMap<>(Map.of("collection", collection, "field", field)));
        }

        Map<String, Object> members() {
            Map<String, Object> members = new LinkedHashMap<>();
            members.put("pattern", pattern);
            members.put("values", values);
            if (!column.isEmpty()) {
                members.put("column", column);
            }
            return members;
        }

        @Override
        public String toString() {
            return "PatternRequest";
        }
    }

    /**
     * The answer of {@link Client#tryPattern}.
     *
     * @param parts explains the pattern, with one entry for each part
     * @param values one entry for each text of the request, in the same order
     * @param column empty without {@link PatternRequest#field}
     * @param requestId finds the call in the log of the server
     */
    public record PatternResult(
            List<PatternPart> parts, List<PatternFit> values, Optional<PatternColumn> column, String requestId) {
        @Override
        public String toString() {
            return "PatternResult(" + parts.size() + " parts, " + values.size() + " values)";
        }
    }

    /**
     * Explains the bytes from {@code start} to {@code end} of the pattern.
     *
     * @param level a part with a higher level is inside the one before it
     */
    public record PatternPart(long start, long end, long level, String text) {
        @Override
        public String toString() {
            return "PatternPart(" + start + " to " + end + ")";
        }
    }

    /**
     * Tells if a complete text fits a pattern.
     *
     * @param stopsAt the byte of the first character that does not fit. It is empty when the text fits, and when it
     *     ends too early
     */
    public record PatternFit(boolean fits, OptionalLong stopsAt) {}

    /**
     * The numbers of the records that this client can see. For a client with a role of the database, others can still
     * have a value that breaks the pattern.
     *
     * @param empty the number of records without a value
     * @param examples the first values that do not fit, at most 20
     * @param condition the text for a check with this pattern
     */
    public record PatternColumn(
            long fits, long breaks, long empty, List<PatternExample> examples, String condition) {
        @Override
        public String toString() {
            return "PatternColumn(" + fits + " fit, " + breaks + " break it, " + empty + " empty)";
        }
    }

    /**
     * The value of a record that does not fit.
     *
     * @param cut true when {@code value} is only the start of the text in the record. {@code stopsAt} can then be
     *     after its end
     */
    public record PatternExample(long id, String value, boolean cut, boolean fits, OptionalLong stopsAt) {
        @Override
        public String toString() {
            return "PatternExample";
        }
    }

    static PatternResult read(byte[] body, PatternRequest request, String requestId) {
        var read = new Object() {
            List<PatternPart> parts;
            List<PatternFit> values;
            Optional<PatternColumn> column = Optional.empty();
        };
        long length = bytes(request.pattern);
        Answers.object(body, in -> name -> {
            switch (name) {
                case "parts" -> read.parts = in.array("parts", MAX_ENTRIES, part -> part(part, length));
                case "values" -> read.values = in.array(request.values.size(), Patterns::fit);
                case "column" -> read.column = Optional.of(column(in));
                default -> in.skip();
            }
        });
        if (needed(read.values).size() != request.values.size()
                || read.column.isPresent() == request.column.isEmpty()) {
            throw new Wrong();
        }
        for (int i = 0; i < read.values.size(); i++) {
            // A program can cut its text at this place.
            if (read.values.get(i).stopsAt.orElse(0) > bytes(request.values.get(i))) {
                throw new Wrong();
            }
        }
        return new PatternResult(needed(read.parts), read.values, read.column, requestId);
    }

    private static long bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Reads a number that must be there. */
    private static Long count(JsonReader in) {
        return needed(in.isNull() ? null : in.count());
    }

    private static PatternPart part(JsonReader in, long length) {
        var read = new Object() {
            Long start;
            Long end;
            Long level;
            String text;
        };
        in.members(Answers.NAMES, name -> {
            switch (name) {
                case "start" -> read.start = count(in);
                case "end" -> read.end = count(in);
                case "level" -> read.level = count(in);
                case "text" -> read.text = in.string();
                default -> in.skip();
            }
        });
        if (needed(read.start) > needed(read.end) || read.end > length) {
            throw new Wrong();
        }
        return new PatternPart(read.start, read.end, needed(read.level), needed(read.text));
    }

    private static PatternFit fit(JsonReader in) {
        PatternExample read = example(in, false);
        return new PatternFit(read.fits, read.stopsAt);
    }

    private static PatternExample example(JsonReader in, boolean hasRecord) {
        var read = new Object() {
            Long id;
            String value;
            Boolean isCut;
            Boolean fits;
            OptionalLong stopsAt = OptionalLong.empty();
        };
        in.members(Answers.NAMES, name -> {
            switch (name) {
                case "id" -> read.id = in.id();
                case "value" -> read.value = in.string();
                case "cut" -> read.isCut = in.bool();
                case "fits" -> read.fits = in.bool();
                case "stops_at" -> read.stopsAt = OptionalLong.of(count(in));
                default -> in.skip();
            }
        });
        if (needed(read.fits) && read.stopsAt.isPresent()) {
            throw new Wrong();
        }
        return hasRecord
                ? new PatternExample(needed(read.id), needed(read.value), needed(read.isCut), read.fits, read.stopsAt)
                : new PatternExample(0, "", false, read.fits, read.stopsAt);
    }

    private static PatternColumn column(JsonReader in) {
        var read = new Object() {
            Long fits;
            Long breaks;
            Long empty;
            List<PatternExample> examples;
            String condition;
        };
        in.members(Answers.NAMES, name -> {
            switch (name) {
                case "fits" -> read.fits = count(in);
                case "breaks" -> read.breaks = count(in);
                case "empty" -> read.empty = count(in);
                case "examples" -> read.examples = in.array("examples", MAX_ENTRIES, one -> example(one, true));
                case "condition" -> read.condition = in.string();
                default -> in.skip();
            }
        });
        return new PatternColumn(needed(read.fits), needed(read.breaks), needed(read.empty), needed(read.examples),
                needed(read.condition));
    }
}
