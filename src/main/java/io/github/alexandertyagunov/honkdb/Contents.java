package io.github.alexandertyagunov.honkdb;

import static io.github.alexandertyagunov.honkdb.HonkException.refuse;

import io.github.alexandertyagunov.honkdb.Answers.Asked;
import io.github.alexandertyagunov.honkdb.JsonReader.Wrong;
import io.github.alexandertyagunov.honkdb.Types.Content;
import io.github.alexandertyagunov.honkdb.Types.Json;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Checks the questions about the content of a website and reads the answers. */
final class Contents {
    /** The operations with a result in "content". */
    static final Set<String> OPERATIONS = Set.of("set_type", "delete_type", "add_document", "move_document",
            "delete_document", "restore_document", "add_blocks", "set_block", "move_block", "delete_block", "publish",
            "go_back", "erase_version");
    /** Their "expected" is a version or a hash, and null has a meaning. */
    static final Set<String> EXPECT_NO_RECORD = Set.of("publish", "go_back", "set_type");
    /** Java needs very long for a number with many more digits. */
    private static final int MAX_DIGITS = 1000;

    /** Counts the values of one answer. */
    private int count;

    private Contents() {}

    static Map<String, Object> request(String question, Map<String, ?> members) {
        if (Values.isBlank(question)) {
            throw refuse("a question about the content needs its name");
        } else if (members == null) {
            throw refuse("the members of a question must not be null. Leave them out when there are none");
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("ask", question);
        members.forEach((name, value) -> {
            if ("ask".equals(name)) {
                throw refuse("a member cannot have the name ask");
            } else if (isLost(value)) {
                throw refuse("a member must not be null or blank, and not an empty list. To ask without it, leave it "
                        + "out");
            }
            request.put(name, value);
        });
        return request;
    }

    private static boolean isLost(Object value) {
        return Values.isBlank(value) || value instanceof List<?> list && list.isEmpty()
                || value instanceof Json json && json.text().replaceAll("\\s", "").equals("[]");
    }

    static Content read(byte[] body, String requestId) {
        Contents contents = new Contents();
        Map<String, Object> answer = new LinkedHashMap<>();
        Answers.object(body, in -> name -> answer.put(name, contents.value(in)));
        return new Content(Collections.unmodifiableMap(answer), next(answer.get("next")), requestId);
    }

    /** Refuses a place without a value. With it, a program would read the first part again and again. */
    private static Optional<Map<String, Object>> next(Object value) {
        if (value == null) {
            return Optional.empty();
        } else if (!(value instanceof Map<?, ?> place) || place.values().stream().allMatch(Values::isNull)) {
            throw new Wrong();
        } else {
            Map<String, Object> next = new LinkedHashMap<>();
            place.forEach((name, one) -> next.put((String) name, one));
            return Optional.of(Collections.unmodifiableMap(next));
        }
    }

    static List<Map<String, Object>> results(JsonReader in, Asked asked) {
        Contents contents = new Contents();
        return in.array(asked.changes(), contents::object);
    }

    /**
     * Returns the results of an answer. It must have one for each operation that the client knows, and can have one for
     * each other. Without them, the write can still be saved, so this is not an error.
     */
    static Optional<List<Map<String, Object>>> told(List<Map<String, Object>> results, Asked asked) {
        if (results == null) {
            return asked.content() > 0 ? Optional.empty() : Optional.of(List.of());
        } else if (results.size() < asked.content()) {
            throw new Wrong();
        }
        return Optional.of(results);
    }

    private Map<String, Object> object(JsonReader in) {
        Map<String, Object> object = new LinkedHashMap<>();
        in.object(name -> object.put(name, value(in)));
        return Collections.unmodifiableMap(object);
    }

    private Object value(JsonReader in) {
        if (++count > Answers.MAX_VALUES) {
            throw Wrong.tooMany("values", Answers.MAX_VALUES);
        }
        if (in.isNull()) {
            return null;
        } else if (in.isText()) {
            return in.string();
        } else if (in.isArray()) {
            List<Object> list = new ArrayList<>();
            in.items(() -> list.add(value(in)));
            return Collections.unmodifiableList(list);
        } else if (in.isObject()) {
            return object(in);
        }
        return in.isBool() ? in.bool() : number(in.number());
    }

    private static Number number(String text) {
        if (text.contains(".") || text.contains("e") || text.contains("E")) {
            double number = Double.parseDouble(text);
            if (Double.isInfinite(number)) {
                throw new Wrong();
            }
            return number;
        } else if (text.length() > MAX_DIGITS) {
            throw new Wrong();
        }
        BigInteger number = new BigInteger(text);
        // Not in a conditional expression, which would make a long of both.
        if (number.bitLength() > 63) {
            return number;
        }
        return number.longValue();
    }
}
