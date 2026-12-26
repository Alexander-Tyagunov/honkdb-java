package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.LobsterException.refuse;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.Types.Appointment;
import io.github.alexandertyagunov.lobsterdb.Types.FileInfo;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import io.github.alexandertyagunov.lobsterdb.Types.Param;
import io.github.alexandertyagunov.lobsterdb.Types.Ref;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Values as JSON, without a loss. An error has the name of a class and never the value. */
final class Values {
    private static final int MAX_NAME = 255;
    private static final int MAX_PARAMS = 1000;
    private static final int MAX_LIST = 10_000;
    private static final HexFormat HEX = HexFormat.of().withUpperCase();
    private static final Pattern DOWNLOAD =
            Pattern.compile("attachment; filename\\*=UTF-8''((?:[A-Za-z0-9._-]|%[0-9A-F]{2}){1,765})");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DECIMAL = Pattern.compile("-?[0-9]{1,29}(\\.[0-9]{1,9})?");

    private Values() {}

    /** Writes a request. */
    static byte[] write(Object value) {
        StringBuilder out = new StringBuilder(256);
        write(out, value, 0);
        byte[] bytes = utf8(out);
        if (bytes == null) {
            throw refuse("a text is not valid Unicode");
        }
        return bytes;
    }

    /** The bytes of a text, or null for a half of a surrogate pair, which Java would replace with "?". */
    private static byte[] utf8(CharSequence text) {
        try {
            ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
            byte[] all = new byte[bytes.remaining()];
            bytes.get(all);
            return all;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static void write(StringBuilder out, Object value, int depth) {
        if (depth == JsonReader.MAX_REQUEST_DEPTH && (value instanceof Map || value instanceof List)) {
            throw refuse("a value has too many levels");
        }
        if (value == null || value instanceof Boolean || value instanceof Long || value instanceof Integer
                || value instanceof Short || value instanceof Byte) {
            out.append(value);
        } else if (value instanceof String text) {
            quote(out, text);
        } else if (value instanceof BigInteger number) {
            if (number.bitLength() > 63) {
                throw refuse("an integer does not fit in 64 bits with a sign");
            }
            out.append(number);
        } else if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            if (!Double.isFinite(number)) {
                throw refuse("a float must be finite");
            }
            out.append(number);
        } else if (value instanceof BigDecimal number) {
            // The server reads a JSON number as a float, which loses digits.
            quote(out, plain(number));
        } else if (value instanceof LocalDate date) {
            checkYear(date.getYear());
            quote(out, date.toString());
        } else if (value instanceof Instant time) {
            checkYear(time.atOffset(ZoneOffset.UTC).getYear());
            quote(out, time.truncatedTo(ChronoUnit.MICROS).toString());
        } else if (value instanceof Appointment appointment) {
            checkYear(appointment.local().getYear());
            quote(out, text(appointment));
        } else if (value instanceof Json json) {
            out.append(checked(json, depth));
        } else if (value instanceof Ref ref) {
            write(out, Map.of("ref", ref.label()), depth);
        } else if (value instanceof NewFile file) {
            writeFile(out, file);
        } else if (value instanceof Map<?, ?> map) {
            String comma = "{";
            Set<String> names = new HashSet<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                // Some maps, such as IdentityHashMap, can have two equal names.
                if (!(entry.getKey() instanceof String name) || !names.add(name)) {
                    throw refuse("a name must be a String, and only once in a Map");
                }
                out.append(comma);
                quote(out, name);
                out.append(':');
                write(out, entry.getValue(), depth + 1);
                comma = ",";
            }
            out.append(map.isEmpty() ? "{}" : "}");
        } else if (value instanceof List<?> list) {
            String comma = "[";
            for (Object item : list) {
                out.append(comma);
                write(out, item, depth + 1);
                comma = ",";
            }
            out.append(list.isEmpty() ? "[]" : "]");
        } else {
            throw refuse("a value cannot have the class " + value.getClass().getName());
        }
    }

    /** True for null and for an object without members. */
    static boolean isEmpty(Object value) {
        if (value instanceof Json json) {
            String text = json.text().replaceAll("[ \\t\\r\\n]", "");
            return text.equals("null") || text.equals("{}");
        }
        return value == null || value instanceof Map<?, ?> map && map.isEmpty();
    }

    /** The text of a value, or an empty one for another value. */
    static String textOf(Object value) {
        byte[] bytes = value instanceof Json json ? utf8(json.text()) : null;
        if (bytes != null) {
            try {
                return JsonReader.read(bytes, JsonReader.MAX_REQUEST_DEPTH, JsonReader::string);
            } catch (Wrong e) {
                return "";
            }
        }
        return value instanceof String text ? text : "";
    }

    /** True for a fill of new fields without a value, and for one with a null. */
    static boolean isWrongFill(Object fill) {
        if (isEmpty(fill)) {
            return true;
        } else if (fill instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(Values::isNull);
        }
        byte[] bytes = fill instanceof Json json ? utf8(json.text()) : null;
        if (bytes == null) {
            return false;
        }
        boolean[] hasNull = {false};
        try {
            JsonReader.read(bytes, JsonReader.MAX_REQUEST_DEPTH, in -> {
                in.object(name -> {
                    if (in.isNull()) {
                        hasNull[0] = true;
                    } else {
                        in.skip();
                    }
                });
                return null;
            });
        } catch (Wrong e) {
            // The writer refuses a wrong text, and the server a fill that is not an object.
        }
        return hasNull[0];
    }

    /** True for a list with at least one name, and no other value. It is for names to use again. */
    static boolean hasNames(Object value) {
        return fits(value, in -> hasNames(in.array(Integer.MAX_VALUE, JsonReader::string)))
                || value instanceof List<?> list && !list.isEmpty()
                        && list.stream().allMatch(name -> name instanceof String text && !text.isBlank());
    }

    static boolean isNull(Object value) {
        return value == null || value instanceof Json json && json.text().strip().equals("null");
    }

    /** True for null and for a text without a visible character. */
    static boolean isBlank(Object value) {
        if (isNull(value) || value instanceof String text && text.isBlank()) {
            return true;
        }
        return fits(value, in -> in.string().isBlank());
    }

    /** Tests a Json. It is false for another value and for a text that the test cannot read. */
    static boolean fits(Object value, Predicate<JsonReader> test) {
        byte[] bytes = value instanceof Json json ? utf8(json.text()) : null;
        try {
            return bytes != null && JsonReader.read(bytes, JsonReader.MAX_REQUEST_DEPTH, test::test);
        } catch (Wrong e) {
            return false;
        }
    }

    /** Accepts only the form of the server for a SHA-256. */
    static boolean isHash(String text) {
        return HASH.matcher(text).matches();
    }

    static String hashOf(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            // Each Java platform has it.
            throw new IllegalStateException(e);
        }
    }

    /** Tells if a value is the number of a record or a change. A caller can give each value to an operation. */
    static boolean isId(Object value) {
        String text = "";
        if (value instanceof String || value instanceof Long || value instanceof Integer || value instanceof Short
                || value instanceof Byte || value instanceof BigInteger) {
            text = value.toString();
        } else if (value instanceof Json json) {
            text = json.text().strip();
            boolean isQuoted = text.length() > 2 && text.startsWith("\"") && text.endsWith("\"");
            text = isQuoted ? text.substring(1, text.length() - 1) : text;
        }
        try {
            return JsonReader.integer(text) > 0;
        } catch (Wrong e) {
            return false;
        }
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < ' ') {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    private static String text(Appointment appointment) {
        LocalDateTime local = appointment.local().truncatedTo(ChronoUnit.MICROS);
        // toString of LocalDateTime leaves out seconds that are 0.
        return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(local) + "[" + appointment.zone() + "]";
    }

    /** Parameters of a query. A value whose type the JSON does not show gets it beside it. */
    static Map<String, Object> params(Map<String, ?> params) {
        if (params.size() > MAX_PARAMS) {
            throw refuse("a query can have at most 1000 parameters");
        }
        Map<String, Object> written = new LinkedHashMap<>();
        params.forEach((name, value) -> {
            if (!isPlain(name) || name.startsWith("$")) {
                throw refuse("the name of a parameter is empty, too long or starts with $");
            }
            if (value instanceof List<?> list) {
                if (list.size() > MAX_LIST) {
                    throw refuse("a list can have at most 10,000 values");
                }
                List<Object> items = new ArrayList<>(list.size());
                list.forEach(item -> items.add(param(item)));
                written.put(name, items);
            } else {
                written.put(name, param(value));
            }
        });
        return written;
    }

    private static Object param(Object value) {
        if (value instanceof Param param) {
            return typed(param.type, param.value);
        } else if (value instanceof BigDecimal) {
            return typed("decimal", value);
        } else if (value instanceof Double || value instanceof Float) {
            return typed("float", value);
        } else if (value instanceof LocalDate) {
            return typed("date", value);
        } else if (value instanceof Instant) {
            return typed("timestamp", value);
        } else if (value instanceof Appointment) {
            return typed("appointment", value);
        } else if (value == null || value instanceof Boolean || value instanceof String || value instanceof Long
                || value instanceof Integer || value instanceof Short || value instanceof Byte
                || value instanceof BigInteger) {
            return value;
        }
        throw refuse("a parameter cannot have the class " + value.getClass().getName());
    }

    private static Map<String, Object> typed(String type, Object value) {
        Map<String, Object> typed = new LinkedHashMap<>();
        typed.put("type", type);
        typed.put("value", value);
        return typed;
    }

    private static String plain(BigDecimal number) {
        BigDecimal shortest = number.stripTrailingZeros();
        // Compare before toPlainString: 1E+1000000000 would fill the memory.
        if (shortest.scale() > 9 || (long) shortest.precision() - shortest.scale() > 29) {
            throw refuse("a decimal has at most 29 digits before the point and 9 after it");
        }
        return shortest.toPlainString();
    }

    private static void checkYear(int year) {
        if (year < 1 || year > 9999) {
            throw refuse("a year must be from 1 to 9999");
        }
    }

    private static String checked(Json json, int depth) {
        byte[] bytes = utf8(json.text());
        try {
            if (bytes != null) {
                JsonReader.read(bytes, JsonReader.MAX_REQUEST_DEPTH - depth, JsonReader::json);
                return json.text();
            }
        } catch (Wrong e) {
            // The same error as for a wrong char.
        }
        throw refuse("a Json is not valid JSON, has too many levels or a number that is too long, or an object in it "
                + "has a name twice");
    }

    private static void writeFile(StringBuilder out, NewFile file) {
        checkFileName(file.name());
        if (file.content().length > Client.MAX_REQUEST) {
            throw refuse("a request can have at most 4 MiB. Use uploadFile for a larger file");
        }
        out.append("{\"name\":");
        quote(out, file.name());
        if (!file.type().isEmpty()) {
            out.append(",\"type\":");
            quote(out, file.type());
        }
        out.append(",\"content\":\"").append(Base64.getEncoder().encodeToString(file.content())).append("\"}");
    }

    static void checkFileName(String name) {
        // Nobody sees some characters, and others change the direction of the text: they can hide the real ending
        // of a name. An old file can have such a name, so a download permits it.
        if (!isFileName(name) || name.codePoints().anyMatch(Values::isHidden)) {
            throw refuse("the name of the file is not valid");
        }
    }

    /** The bytes of a text as in a part of an address. */
    static String encode(String text) {
        StringBuilder out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            if (b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9' || "-._~".indexOf(b) >= 0) {
                out.append((char) b);
            } else {
                out.append('%').append(HEX.toHexDigits(b));
            }
        }
        return out.toString();
    }

    /** The name in Content-Disposition, which must have exactly the form of the server. */
    static String downloadName(String header) {
        Matcher parts = DOWNLOAD.matcher(header);
        if (!parts.matches()) {
            throw new Wrong();
        }
        String encoded = parts.group(1);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < encoded.length(); i++) {
            if (encoded.charAt(i) == '%') {
                bytes.write(HexFormat.fromHexDigits(encoded, i + 1, i + 3));
                i += 2;
            } else {
                bytes.write(encoded.charAt(i));
            }
        }
        try {
            String name = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
            if (isFileName(name)) {
                return name;
            }
        } catch (CharacterCodingException e) {
            // The same error as for a name that could be a path.
        }
        throw new Wrong();
    }

    private static boolean isHidden(int c) {
        int type = Character.getType(c);
        return type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
    }

    /** Refuses names that could be a path when somebody saves the file. */
    static boolean isFileName(String name) {
        return isPlain(name) && name.chars().noneMatch(c -> c == '/' || c == '\\' || c == ':')
                && name.chars().anyMatch(c -> c != ' ' && c != '.');
    }

    /** Accepts a name of 1 to 255 bytes without control characters. */
    static boolean isPlain(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_NAME) {
            return false;
        }
        byte[] bytes = utf8(text);
        return bytes != null && bytes.length <= MAX_NAME && text.chars().noneMatch(Character::isISOControl);
    }

    /** Reads values of one column. The form of a value does not tell its type: 1 can be a float. */
    static Function<JsonReader, Object> reader(String type) {
        int space = type.indexOf(' ');
        return switch (space < 0 ? type : type.substring(0, space)) {
            case "int" -> JsonReader::integer;
            case "link" -> JsonReader::id;
            case "float" -> in -> {
                double number = Double.parseDouble(in.number());
                if (!Double.isFinite(number)) {
                    throw new Wrong();
                }
                return number;
            };
            case "decimal", "money" -> in -> decimal(in.string());
            case "bool" -> JsonReader::bool;
            case "string", "choice" -> JsonReader::string;
            case "date" -> in -> time(in.string(), LocalDate::parse);
            case "timestamp" -> in -> time(in.string(), Instant::parse);
            case "appointment" -> in -> time(in.string(), Values::appointment);
            case "file" -> Values::file;
            case "json" -> JsonReader::storedJson;
            default -> JsonReader::json;
        };
    }

    private static BigDecimal decimal(String text) {
        // BigDecimal also reads an exponent, which could name a number that fills the memory.
        if (!DECIMAL.matcher(text).matches()) {
            throw new Wrong();
        }
        return new BigDecimal(text);
    }

    static <T> T time(String text, Function<String, T> parse) {
        try {
            return parse.apply(text);
        } catch (DateTimeException e) {
            throw new Wrong();
        }
    }

    private static Appointment appointment(String text) {
        int zone = text.indexOf('[');
        if (zone < 0 || !text.endsWith("]") || zone + 2 >= text.length()) {
            throw new Wrong();
        }
        return new Appointment(
                LocalDateTime.parse(text.substring(0, zone)), text.substring(zone + 1, text.length() - 1));
    }

    private static FileInfo file(JsonReader in) {
        String[] texts = {"", "", null};
        long[] size = {-1};
        in.members(Answers.NAMES, name -> {
            switch (name) {
                case "name" -> texts[0] = in.string();
                case "type" -> texts[1] = in.string();
                case "size" -> size[0] = in.count();
                case "sha256" -> texts[2] = in.string();
                default -> in.skip();
            }
        });
        if (texts[0].isEmpty() || size[0] < 0 || texts[2] != null && !isHash(texts[2])) {
            throw new Wrong();
        }
        return new FileInfo(texts[0], texts[1], size[0], Optional.ofNullable(texts[2]));
    }
}
