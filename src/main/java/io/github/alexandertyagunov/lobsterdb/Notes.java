package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.Answers.needed;
import static io.github.alexandertyagunov.lobsterdb.Answers.sent;
import static io.github.alexandertyagunov.lobsterdb.LobsterException.refuse;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.Memory.Note;
import io.github.alexandertyagunov.lobsterdb.Memory.Recalled;
import io.github.alexandertyagunov.lobsterdb.Memory.SavedNote;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/** Checks the notes of a request and reads those of an answer. */
final class Notes {
    static final String REMEMBER = "remember";
    static final String FORGET = "forget";
    static final String WRONG_VECTOR =
            "a vector needs the name of a model and at least one number, and each number must be finite";
    private static final int MAX_NOTES = 10_000;

    private Notes() {}

    /** Refuses parts of a "remember" or a "forget" that a program has lost. */
    static void check(String operation, Map<String, ?> members) {
        members.forEach((name, value) -> check(operation, name, value));
        if (operation.equals(FORGET) && !members.containsKey("version")) {
            check(operation, "version", null);
        }
    }

    static void check(String operation, String name, Object value) {
        switch (name) {
            case "version", "replaces" -> {
                boolean isText = value instanceof String
                        || value instanceof Json json && json.text().strip().startsWith("\"");
                if (isText || !Values.isId(value)) {
                    throw refuse(name + " must be the number that recall gave. Read the note again with recall");
                }
            }
            case "also", "about", "space", "source", "until" -> {
                if (operation.equals(REMEMBER) && Values.isBlank(value)) {
                    throw refuse(name + " of a note must not be empty. Leave it out when the note has none");
                }
            }
            case "pinned" -> {
                if (Values.isNull(value)) {
                    throw refuse("pinned must be true or false. Leave it out to keep the pin");
                }
            }
            case "links" -> {
                if (!areLinks(value)) {
                    throw refuse("links of a note must be a list of the ids of notes. Leave it out when the note has "
                            + "none");
                }
            }
            case "vector" -> {
                if (!isVector(value)) {
                    throw refuse(WRONG_VECTOR);
                }
            }
            case "reason" -> throw refuse("a note in a write cannot have a reason. Give it to the write");
            default -> { }
        }
    }

    private static boolean areLinks(Object value) {
        return value instanceof List<?> list ? list.stream().allMatch(Values::isId)
                : Values.fits(value, in -> areLinks(in.array(Integer.MAX_VALUE, JsonReader::json)));
    }

    static boolean isVector(Object value) {
        if (!(value instanceof Map<?, ?> vector)) {
            return Values.fits(value, in -> {
                Map<String, Object> members = new HashMap<>();
                in.object(name -> members.put(name, in.json()));
                return isVector(members);
            });
        }
        return isName(vector.get("model")) && (vector.get("values") instanceof List<?> list
                ? !list.isEmpty() && list.stream().allMatch(Notes::isNumber)
                : Values.fits(vector.get("values"), in -> !in.array(Integer.MAX_VALUE, JsonReader::number).isEmpty()));
    }

    private static boolean isName(Object value) {
        return (value instanceof String || value instanceof Json) && !Values.isBlank(value);
    }

    private static boolean isNumber(Object value) {
        return value instanceof Number number && !(value instanceof BigDecimal) && Double.isFinite(number.doubleValue())
                || Values.fits(value, in -> in.number() != null);
    }

    static SavedNote saved(JsonReader in, boolean isDryRun) {
        var read = new Object() {
            OptionalLong id;
            long version;
            Boolean isChanged;
        };
        in.members(Answers.NAMES, name -> {
            switch (name) {
                case "id" -> read.id = isDryRun && in.isNull() ? OptionalLong.empty() : OptionalLong.of(in.id());
                case "version" -> read.version = in.count();
                case "changed" -> read.isChanged = in.bool();
                default -> in.skip();
            }
        });
        if (read.version == 0) {
            throw new Wrong();
        }
        return new SavedNote(needed(read.id), read.version, needed(read.isChanged));
    }

    /** Returns the notes of an answer, one for each "remember" of the request. A repeated answer has none. */
    static Optional<List<SavedNote>> told(List<SavedNote> notes, int asked, boolean isReplayed) {
        if (notes == null && asked > 0 && isReplayed) {
            return Optional.empty();
        }
        List<SavedNote> all = notes == null ? List.of() : notes;
        if (all.size() != asked) {
            throw new Wrong();
        }
        return Optional.of(all);
    }

    static Recalled recalled(byte[] body, String requestId) {
        var read = new Object() {
            List<Note> notes;
            Long more;
            Long fromOthers;
        };
        Answers.object(body, in -> name -> {
            switch (name) {
                case "notes" -> read.notes = in.array("notes", MAX_NOTES, Notes::note);
                case "more" -> read.more = in.isNull() ? null : in.count();
                case "from_others" -> read.fromOthers = in.isNull() ? null : in.count();
                default -> in.skip();
            }
        });
        return new Recalled(needed(read.notes), needed(read.more), needed(read.fromOthers), requestId);
    }

    private static Note note(JsonReader in) {
        var read = new Object() {
            long id;
            String topic = "";
            String text = "";
            String also = "";
            String about = "";
            String space = "";
            String source = "";
            boolean isPinned;
            Instant until;
            List<Long> links = List.of();
            String by = "";
            String role = "";
            long version;
            Instant created;
            Instant updated;
        };
        in.members(Answers.NAMES, name -> {
            switch (name) {
                case "id" -> read.id = in.id();
                case "topic" -> read.topic = in.string();
                case "text" -> read.text = in.string();
                case "also" -> read.also = in.text();
                case "about" -> read.about = in.text();
                case "space" -> read.space = in.text();
                case "source" -> read.source = in.text();
                case "pinned" -> read.isPinned = in.bool();
                case "until" -> read.until = in.isNull() ? null : time(in);
                case "links" -> read.links = in.array("links", MAX_NOTES, JsonReader::id);
                case "by" -> read.by = in.string();
                case "role" -> read.role = in.string();
                case "version" -> read.version = in.count();
                case "created" -> read.created = time(in);
                case "updated" -> read.updated = time(in);
                default -> in.skip();
            }
        });
        if (read.id == 0 || read.version == 0 || List.of(read.topic, read.text, read.by, read.role).contains("")) {
            throw new Wrong();
        }
        return new Note(read.id, read.topic, read.text, sent(read.also), sent(read.about), sent(read.space),
                sent(read.source), read.isPinned, Optional.ofNullable(read.until), read.links, read.by, read.role,
                read.version, needed(read.created), needed(read.updated));
    }

    private static Instant time(JsonReader in) {
        return Values.time(in.string(), Instant::parse);
    }
}
