package io.github.alexandertyagunov.honkdb;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Reads JSON as RFC 8259 defines it, and makes only plain data. It refuses two equal names in an object, text
 * that is not UTF-8, and too many levels. Only a value of the type json can have two equal names.
 */
final class JsonReader {
    /** The limit of the server for a request. */
    static final int MAX_REQUEST_DEPTH = 64;
    /**
     * This is for a value of the type json in a history or a dry run. An import can save a value with more levels than
     * a request: at most 127. The answer has 4 levels around it.
     */
    static final int MAX_ANSWER_DEPTH = 127 + 4;
    /** The names of an object must be in memory to find two equal ones. The server permits 2,000. */
    private static final int MAX_NAMES = 10_000;
    /**
     * The most characters of a number. In a value of the type json, the server permits 1,000 digits, with the ones of
     * the exponent. A sign, a point, an E and the sign of the exponent come to them. A float is shorter.
     */
    private static final int MAX_NUMBER = 1_010;
    /**
     * The server permits an exponent from -400 to 400 in a value of the type json. A program can need much memory for
     * a number with a larger one.
     */
    private static final int MAX_EXPONENT = 400;

    /** The text is not the JSON that the caller expects. It never tells why, because that can show data. */
    static final class Wrong extends RuntimeException {
        private static final long serialVersionUID = 1;

        private final boolean isRepeatedName;
        /** What the answer has too many of for this client, or an empty text. */
        final String things;
        /** The most of them that the client reads. */
        final int most;

        Wrong() {
            this(false, "", 0);
        }

        private Wrong(boolean isRepeatedName, String things, int most) {
            super("not the expected JSON", null, false, false);
            this.isRepeatedName = isRepeatedName;
            this.things = things;
            this.most = most;
        }

        /** The answer goes over a limit of this client. */
        static Wrong tooMany(String things, int most) {
            return new Wrong(false, things, most);
        }
    }

    private final byte[] text;
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
    private int at;
    /** The number of levels that can still start. */
    private int levels;
    /** True inside a value that this reader does not read itself. */
    private boolean allowsRepeats;

    private JsonReader(byte[] text, int levels) {
        this.text = text;
        this.levels = levels;
    }

    /** Reads one complete text. */
    static <T> T read(byte[] text, int levels, Function<JsonReader, T> read) {
        JsonReader reader = new JsonReader(text, levels);
        T value = read.apply(reader);
        if (reader.next() != 0) {
            throw new Wrong();
        }
        return value;
    }

    /** Tells if an object of a wrong answer has a name twice. This is only for the reason in the error. */
    static boolean hasRepeatedNames(byte[] text) {
        try {
            read(text, MAX_ANSWER_DEPTH, in -> {
                in.skip();
                return null;
            });
            return false;
        } catch (Wrong e) {
            return e.isRepeatedName;
        } catch (StackOverflowError e) {
            // The answer is wrong already, and the reason is not known.
            return false;
        }
    }

    /**
     * Moves past the next value and returns a reader for it, for a value that needs the types of the answer. Only
     * that reader finds two equal names, so the caller must use it.
     */
    JsonReader later() {
        JsonReader reader = new JsonReader(text, levels);
        reader.at = at;
        pass();
        return reader;
    }

    /** Moves past the next value as {@link #skip}, but permits two equal names in an object. */
    void pass() {
        boolean before = allowsRepeats;
        allowsRepeats = true;
        skip();
        allowsRepeats = before;
    }

    /** The first byte of the next token, or 0 at the end. A real 0 is also not JSON. */
    private byte next() {
        while (at < text.length) {
            byte b = text[at];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') {
                return b;
            }
            at++;
        }
        return 0;
    }

    private void take(char wanted) {
        if (next() != wanted) {
            throw new Wrong();
        }
        at++;
    }

    private boolean takeIf(char wanted) {
        boolean isNext = next() == wanted;
        at += isNext ? 1 : 0;
        return isNext;
    }

    /** Reads an object. The member must read or skip the value of the name that it gets. */
    void object(Consumer<String> member) {
        object(MAX_NAMES, member);
    }

    /** Reads an object with at most this many names. */
    void object(int most, Consumer<String> member) {
        take('{');
        enter();
        if (!takeIf('}')) {
            Set<String> names = new HashSet<>();
            do {
                String name = string();
                if (!allowsRepeats && !names.add(name)) {
                    throw new Wrong(true, "", 0);
                }
                if (names.size() > most) {
                    throw Wrong.tooMany("names in an object", most);
                }
                take(':');
                member.accept(name);
            } while (takeIf(','));
            take('}');
        }
        levels++;
    }

    /**
     * Reads an object of the API, whose names have only small letters. A known name with a capital letter is an
     * error: another reader could take it for the real one. Names of collections and fields need {@link #object}.
     */
    void members(Set<String> known, Consumer<String> member) {
        object(name -> {
            String small = name.toLowerCase(Locale.ROOT);
            if (!small.equals(name) && known.contains(small)) {
                throw new Wrong();
            }
            member.accept(name);
        });
    }

    /** Reads an array. The item must read or skip one value. */
    void items(Runnable item) {
        take('[');
        enter();
        if (!takeIf(']')) {
            do {
                item.run();
            } while (takeIf(','));
            take(']');
        }
        levels++;
    }

    /** Reads an array with at most max items, for a number that the answer or the request tells. */
    <T> List<T> array(int max, Function<JsonReader, T> item) {
        return array(max, item, Wrong::new);
    }

    /** Reads an array up to a limit of this client. */
    <T> List<T> array(String things, int most, Function<JsonReader, T> item) {
        return array(most, item, () -> Wrong.tooMany(things, most));
    }

    private <T> List<T> array(int max, Function<JsonReader, T> item, Supplier<Wrong> wrong) {
        List<T> items = new ArrayList<>();
        items(() -> {
            if (items.size() == max) {
                throw wrong.get();
            }
            items.add(item.apply(this));
        });
        return items;
    }

    private void enter() {
        if (--levels < 0) {
            throw new Wrong();
        }
    }

    /** Reads null if it is next. */
    boolean isNull() {
        if (next() != 'n') {
            return false;
        }
        word("null");
        return true;
    }

    /** Tells if a text is next. */
    boolean isText() {
        return next() == '"';
    }

    /** Tells if an array is next. */
    boolean isArray() {
        return next() == '[';
    }

    /** Tells if an object is next. */
    boolean isObject() {
        return next() == '{';
    }

    /** Tells if true or false is next. */
    boolean isBool() {
        return next() == 't' || next() == 'f';
    }

    boolean bool() {
        boolean isTrue = next() == 't';
        word(isTrue ? "true" : "false");
        return isTrue;
    }

    private void word(String word) {
        for (int i = 0; i < word.length(); i++, at++) {
            if (at == text.length || text[at] != word.charAt(i)) {
                throw new Wrong();
            }
        }
    }

    /** Reads a number as its text, so no digit is lost. */
    String number() {
        next();
        int start = at;
        at += peek('-') ? 1 : 0;
        if (peek('0')) {
            at++;
        } else {
            digits();
        }
        if (peek('.')) {
            at++;
            digits();
        }
        if (peek('e') || peek('E')) {
            at++;
            at += peek('+') || peek('-') ? 1 : 0;
            exponent();
        }
        if (at - start > MAX_NUMBER) {
            throw new Wrong();
        }
        return new String(text, start, at - start, StandardCharsets.ISO_8859_1);
    }

    private void exponent() {
        int start = at;
        digits();
        int value = 0;
        for (int i = start; i < at; i++) {
            value = value * 10 + text[i] - '0';
            // Inside the loop, so the value never overflows.
            if (value > MAX_EXPONENT) {
                throw new Wrong();
            }
        }
    }

    private boolean peek(char wanted) {
        return at < text.length && text[at] == wanted;
    }

    private void digits() {
        int start = at;
        while (at < text.length && text[at] >= '0' && text[at] <= '9') {
            at++;
        }
        if (at == start) {
            throw new Wrong();
        }
    }

    /** Reads a number of things, which is a JSON number. null is 0. */
    long count() {
        try {
            long count = isNull() ? 0 : Long.parseLong(number());
            if (count >= 0) {
                return count;
            }
        } catch (NumberFormatException e) {
            // The same error as for a negative number.
        }
        throw new Wrong();
    }

    /** Reads an integer, which is a string in an answer: many languages lose digits of a JSON number. */
    long integer() {
        return integer(string());
    }

    /** Accepts only the one form that the server writes: no plus, and no zero in front. */
    static long integer(String digits) {
        try {
            long number = Long.parseLong(digits);
            if (Long.toString(number).equals(digits)) {
                return number;
            }
        } catch (NumberFormatException e) {
            // The same error as for another form.
        }
        throw new Wrong();
    }

    /** Reads the id of a record. */
    long id() {
        long id = idOrZero();
        if (id == 0) {
            throw new Wrong();
        }
        return id;
    }

    /** Reads an id in a place where the server can also send 0, which is never the id of a record. */
    long idOrZero() {
        long id = integer();
        if (id < 0) {
            throw new Wrong();
        }
        return id;
    }

    /** Reads a text. null is an empty one. */
    String text() {
        return isNull() ? "" : string();
    }

    String string() {
        take('"');
        StringBuilder built = null;
        int start = at;
        boolean isAscii = true;
        while (true) {
            if (at == text.length) {
                throw new Wrong();
            }
            byte b = text[at];
            if (b == '"') {
                String part = decode(start, isAscii);
                at++;
                if (built == null) {
                    return part;
                }
                String all = built.append(part).toString();
                checkSurrogates(all);
                return all;
            }
            if (b == '\\') {
                built = built == null ? new StringBuilder() : built;
                built.append(decode(start, isAscii));
                at++;
                built.append(escape());
                start = at;
                isAscii = true;
            } else if (b >= 0 && b < ' ') {
                throw new Wrong();
            } else {
                isAscii &= b > 0;
                at++;
            }
        }
    }

    private String decode(int start, boolean isAscii) {
        if (isAscii) {
            return new String(text, start, at - start, StandardCharsets.ISO_8859_1);
        }
        try {
            return decoder.decode(ByteBuffer.wrap(text, start, at - start)).toString();
        } catch (CharacterCodingException e) {
            throw new Wrong();
        }
    }

    private char escape() {
        if (at == text.length) {
            throw new Wrong();
        }
        byte b = text[at++];
        return switch (b) {
            case '"', '\\', '/' -> (char) b;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> {
                int code = 0;
                for (int i = 0; i < 4; i++) {
                    int digit = at < text.length && text[at] > 0 ? Character.digit(text[at++], 16) : -1;
                    if (digit < 0) {
                        throw new Wrong();
                    }
                    code = code << 4 | digit;
                }
                yield (char) code;
            }
            default -> throw new Wrong();
        };
    }

    private static void checkSurrogates(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isSurrogate(c)) {
                if (Character.isLowSurrogate(c) || ++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) {
                    throw new Wrong();
                }
            }
        }
    }

    /** Checks the next value and moves past it. */
    void skip() {
        switch (next()) {
            case '{' -> object(name -> skip());
            case '[' -> items(this::skip);
            case '"' -> string();
            case 't', 'f' -> bool();
            case 'n' -> isNull();
            default -> number();
        }
    }

    /** Checks the next value and returns its text. */
    Types.Json json() {
        return text(this::skip);
    }

    /** Returns the text of a value of the type json. The server keeps what a person wrote, also two equal names. */
    Types.Json storedJson() {
        return text(this::pass);
    }

    private Types.Json text(Runnable move) {
        next();
        int start = at;
        move.run();
        return new Types.Json(new String(text, start, at - start, StandardCharsets.UTF_8));
    }
}
