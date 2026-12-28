package io.github.alexandertyagunov.honkdb;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Reads, sends and compares the cases of HonkDB. The file conformance/cases/README.md has their form. */
final class Cases {
    static final Path FOLDER = Path.of("conformance/cases");
    private static final Set<String> MEMBERS =
            Set.of("name", "method", "path", "token", "signed", "json", "parts", "headers", "raw", "times",
                    "answer");
    private static final Set<String> ANSWERS =
            Set.of("status", "code", "json", "has", "lacks", "headers", "text", "same_as");
    private static final Set<String> ERRORS =
            Set.of("code", "message", "hint", "start", "end", "position", "detail");

    private Cases() {}

    /** A number as the text has it. */
    record Num(String text) {}

    /** A small reader that keeps the text of each object and list. */
    static final class Json {
        private final String text;
        private final Map<Object, String> sources = new IdentityHashMap<>();
        private int at;

        Json(String text) {
            this.text = text;
        }

        Object read() {
            Object value = value();
            space();
            if (at != text.length()) {
                throw wrong();
            }
            return value;
        }

        String source(Object value) {
            return sources.get(value);
        }

        private AssertionError wrong() {
            return new AssertionError("wrong JSON at " + at);
        }

        private void space() {
            while (at < text.length() && " \n\r\t".indexOf(text.charAt(at)) >= 0) {
                at++;
            }
        }

        private boolean takeIf(char wanted) {
            space();
            boolean isNext = at < text.length() && text.charAt(at) == wanted;
            at += isNext ? 1 : 0;
            return isNext;
        }

        private void take(char wanted) {
            if (!takeIf(wanted)) {
                throw wrong();
            }
        }

        private Object value() {
            space();
            int start = at;
            Object value;
            if (takeIf('{')) {
                Map<String, Object> object = new LinkedHashMap<>();
                while (!takeIf('}')) {
                    if (!object.isEmpty()) {
                        take(',');
                    }
                    take('"');
                    String name = string();
                    take(':');
                    if (object.containsKey(name)) {
                        throw wrong();
                    }
                    object.put(name, value());
                }
                value = object;
            } else if (takeIf('[')) {
                List<Object> list = new ArrayList<>();
                while (!takeIf(']')) {
                    if (!list.isEmpty()) {
                        take(',');
                    }
                    list.add(value());
                }
                value = list;
            } else if (takeIf('"')) {
                return string();
            } else {
                return word();
            }
            sources.put(value, text.substring(start, at));
            return value;
        }

        private Object word() {
            int start = at;
            while (at < text.length() && ",]} \n\r\t".indexOf(text.charAt(at)) < 0) {
                at++;
            }
            String word = text.substring(start, at);
            if (word.matches("-?[0-9].*")) {
                return new Num(word);
            } else if (word.equals("null")) {
                return null;
            } else if (word.equals("true") || word.equals("false")) {
                return word.equals("true");
            }
            throw wrong();
        }

        private String string() {
            StringBuilder out = new StringBuilder();
            for (char c = text.charAt(at++); c != '"'; c = text.charAt(at++)) {
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escaped = text.charAt(at++);
                int index = "nrtbf".indexOf(escaped);
                if (escaped == 'u') {
                    out.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
                    at += 4;
                } else {
                    out.append(index < 0 ? escaped : "\n\r\t\b\f".charAt(index));
                }
            }
            return out.toString();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }

    static List<?> list(Object value) {
        return value == null ? List.of() : (List<?>) value;
    }

    static Json open(String name) throws IOException {
        return new Json(Files.readString(FOLDER.resolve(name)));
    }

    /** Reads a file, and refuses a member that is not known, because a case would be weaker without it. */
    static Map<String, Object> file(Json json, Set<String> known) {
        Map<String, Object> file = object(json.read());
        Tests.isTrue("members: " + file.keySet(), known.containsAll(file.keySet()));
        for (Object one : list(file.get("cases"))) {
            Set<String> names = object(one).keySet();
            Set<String> answers = object(object(one).get("answer")).keySet();
            Tests.isTrue("members: " + names + answers, MEMBERS.containsAll(names) && ANSWERS.containsAll(answers));
        }
        return file;
    }

    /** An answer. Two headers with one name show in the value. */
    record Got(int status, Map<String, String> headers, String body) {
        /** Leaves out what is different each time. */
        Got stable() {
            Map<String, String> stable = new TreeMap<>(headers);
            stable.remove("date");
            stable.remove("honk-request-id");
            return new Got(status, stable, body);
        }
    }

    /** Sends the bytes of a case on a new connection, also those that no HTTP library sends. */
    static Got send(int port, Map<String, String> tokens, Json json, Map<String, Object> one) throws IOException {
        StringBuilder body = new StringBuilder(one.get("json") == null ? "" : json.source(one.get("json")));
        for (Object part : list(one.get("parts"))) {
            if (part instanceof String text) {
                body.append(text);
            } else {
                int times = Integer.parseInt(((Num) object(part).get("times")).text());
                body.append(((String) object(part).get("repeat")).repeat(times));
            }
        }
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        Map<String, String> usual = new LinkedHashMap<>();
        usual.put("Host", "127.0.0.1:" + port);
        usual.put("Content-Length", String.valueOf(bytes.length));
        StringBuilder given = new StringBuilder();
        for (Object header : list(one.get("headers"))) {
            String name = (String) list(header).get(0);
            usual.remove(name);
            if (list(header).get(1) instanceof String value) {
                given.append(name + ": " + fill(value, port, tokens) + "\r\n");
            }
        }
        StringBuilder head = new StringBuilder(one.getOrDefault("method", "POST") + " "
                + fill((String) one.get("path"), port, tokens) + " HTTP/1.1\r\nConnection: close\r\n");
        if (one.get("json") != null) {
            head.append("Content-Type: application/json\r\n");
        }
        if (one.get("token") != null) {
            head.append("Authorization: Bearer " + tokens.get(one.get("token")) + "\r\n");
        }
        usual.forEach((name, value) -> head.append(name + ": " + value + "\r\n"));
        head.append(given).append("\r\n");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(40_000);
            try {
                socket.getOutputStream().write(head.toString().getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().write(bytes);
            } catch (IOException e) {
                // The server can answer before it has all of the body.
            }
            return read(new BufferedInputStream(socket.getInputStream()));
        }
    }

    private static String fill(String text, int port, Map<String, String> tokens) {
        String filled = text.replace("$PORT", String.valueOf(port));
        for (Map.Entry<String, String> token : tokens.entrySet()) {
            filled = filled.replace("$TOKEN(" + token.getKey() + ")", token.getValue());
        }
        return filled;
    }

    private static Got read(InputStream in) throws IOException {
        int status = Integer.parseInt(line(in).split(" ")[1]);
        Map<String, String> headers = new TreeMap<>();
        for (String line = line(in); !line.isEmpty(); line = line(in)) {
            String[] parts = line.split(": ?", 2);
            headers.merge(parts[0].toLowerCase(Locale.ROOT), parts[1], (a, b) -> a + " AND " + b);
        }
        StringBuilder body = new StringBuilder();
        if ("chunked".equals(headers.get("transfer-encoding"))) {
            for (int size = Integer.parseInt(line(in), 16); size > 0; size = Integer.parseInt(line(in), 16)) {
                body.append(new String(in.readNBytes(size), StandardCharsets.ISO_8859_1));
                line(in);
            }
        } else {
            int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            body.append(new String(in.readNBytes(length), StandardCharsets.ISO_8859_1));
            Tests.equal("bytes of the body", length, body.length());
        }
        byte[] bytes = body.toString().getBytes(StandardCharsets.ISO_8859_1);
        return new Got(status, headers, new String(bytes, StandardCharsets.UTF_8));
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int b = in.read(); b != '\n'; b = in.read()) {
            if (b < 0) {
                throw new EOFException("the answer ends in its head");
            }
            line.append((char) b);
        }
        return line.toString().stripTrailing();
    }

    /** Compares with the marks $count, $text and $any. With isPart, objects can have more members. */
    static boolean fits(Object want, Object got, boolean isPart) {
        if (want instanceof String text) {
            return switch (text) {
                case "$any" -> true;
                case "$count" -> got instanceof Num number && number.text().matches("[0-9]+");
                case "$text" -> got instanceof String found && !found.isEmpty();
                default -> text.equals(got);
            };
        } else if (want instanceof Map<?, ?> object) {
            return got instanceof Map<?, ?> other && (isPart || object.size() == other.size())
                    && object.entrySet().stream().allMatch(member -> other.containsKey(member.getKey())
                            && fits(member.getValue(), other.get(member.getKey()), isPart));
        } else if (want instanceof List<?> items) {
            boolean isRight = got instanceof List<?> others && items.size() == others.size();
            for (int i = 0; isRight && i < items.size(); i++) {
                isRight = fits(items.get(i), ((List<?>) got).get(i), isPart);
            }
            return isRight;
        }
        if (want instanceof Num number) {
            // All digits count. The server writes 1.7e308 without an exponent.
            return got instanceof Num other
                    && new BigDecimal(number.text()).compareTo(new BigDecimal(other.text())) == 0;
        }
        return want == null ? got == null : want.equals(got);
    }

    private static boolean hasPath(Object value, String path) {
        Object now = value;
        for (String name : path.split("\\.")) {
            if (now instanceof List<?> items && name.matches("[0-9]+") && Integer.parseInt(name) < items.size()) {
                now = items.get(Integer.parseInt(name));
            } else if (now instanceof Map<?, ?> object && object.containsKey(name)) {
                now = object.get(name);
            } else {
                return false;
            }
        }
        return true;
    }

    /** Tells what is wrong with an answer. */
    static List<String> problems(Map<String, Object> want, Got got) {
        Map<String, Boolean> checks = new LinkedHashMap<>();
        Map<String, String> headers = got.headers();
        checks.put("status", want.get("status").equals(new Num(String.valueOf(got.status()))));
        checks.put("header cache-control", "no-store".equals(headers.get("cache-control")));
        checks.put("header x-content-type-options", "nosniff".equals(headers.get("x-content-type-options")));
        checks.put("header honk-api-version", "1".equals(headers.get("honk-api-version")));
        checks.put("header honk-request-id",
                headers.getOrDefault("honk-request-id", "").matches("[0-9a-f]{32}"));
        checks.put("no CORS header", headers.keySet().stream().noneMatch(name -> name.startsWith("access-control")));
        Object body = null;
        try {
            body = new Json(got.body()).read();
        } catch (AssertionError | IndexOutOfBoundsException e) {
            // Not each answer is JSON. A case that wants JSON finds nothing here.
        }
        if (got.status() >= 400) {
            Map<String, Object> error = body instanceof Map<?, ?> object && object.size() == 1
                    && object.get("error") instanceof Map<?, ?> ? object(object.get("error")) : Map.of();
            checks.put("the form of the error", error.get("message") != null && ERRORS.containsAll(error.keySet()));
            checks.put("code", want.get("code") == null || want.get("code").equals(error.get("code")));
        }
        checks.put("json", want.get("json") == null || fits(want.get("json"), body, false));
        checks.put("has", want.get("has") == null || fits(want.get("has"), body, true));
        checks.put("text", want.get("text") == null || want.get("text").equals(got.body()));
        for (Object path : list(want.get("lacks"))) {
            checks.put("lacks " + path, !hasPath(body, (String) path));
        }
        object(want.get("headers")).forEach((name, value) -> checks.put("wanted header " + name,
                value == null ? !headers.containsKey(name) : fits(value, headers.get(name), false)));
        return new ArrayList<>(checks.keySet().stream().filter(name -> !checks.get(name)).toList());
    }

    /** For the answers of two servers. Each server has another version of the schema for a role. */
    static Got withoutVersion(Map<String, Object> one, Got got) {
        Got same = got.stable();
        String mark = "\"version\":\"";
        int start = same.body().indexOf(mark) + mark.length();
        int end = same.body().indexOf('"', start);
        if (!((String) one.get("path")).startsWith("/v1/schema") || start < mark.length() || end <= start) {
            return same;
        }
        return new Got(same.status(), same.headers(),
                same.body().substring(0, start) + "$version" + same.body().substring(end));
    }

    /** Puts a mark in place of the id that the case sent. An error can repeat it. */
    static Got withoutId(Map<String, Object> one, Got got) {
        String id = "";
        List<?> changes = one.get("json") instanceof Map<?, ?> body ? list(body.get("changes")) : List.of();
        String path = (String) one.get("path");
        List<?> parts = list(one.get("parts"));
        String mark = "\"id\": \"";
        if (!changes.isEmpty() && object(changes.get(0)).get("id") instanceof String text) {
            id = text;
        } else if (path.contains("id=")) {
            id = path.substring(path.indexOf("id=") + 3).split("&", 2)[0];
        } else if (!parts.isEmpty() && parts.get(0) instanceof String text && text.contains(mark)) {
            id = text.substring(text.lastIndexOf(mark) + mark.length()).split("\"", 2)[0];
        }
        return id.isEmpty() ? got : new Got(got.status(), got.headers(),
                got.body().replace("record " + id, "record $id").replace("orders " + id, "orders $id"));
    }
}
