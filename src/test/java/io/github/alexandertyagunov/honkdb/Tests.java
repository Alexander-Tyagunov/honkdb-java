package io.github.alexandertyagunov.honkdb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringWriter;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Runs the tests without a library. The names of the tests have the IDs of the rules in docs/security/rules.md.
 */
final class Tests {
    static final String TOKEN = "MARKTOKEN-0123456789";
    static final String VALUE = "MARKVALUE-9876543210";
    static final String ID = "0123456789abcdef0123456789abcdef";

    private static final List<Class<?>> CLASSES = List.of(
            CallerTest.class, CheckTest.class, ConformanceTest.class, ConnectionTest.class, ContractTest.class,
            EditServerTest.class, EditTest.class, ExportTest.class, FileHashTest.class, HttpTest.class, IdsTest.class,
            KeysServerTest.class, KeysTest.class, LimitsTest.class, LoadTest.class, MemoryTest.class, NamesTest.class,
            PatternsTest.class, ProcessTest.class, RenameTest.class, SchemaTest.class, SchemasTest.class,
            SecurityTest.class, ServerTest.class, StackTest.class, TlsTest.class, ValuesTest.class, WaitingTest.class,
            WebsiteTest.class);

    private Tests() {}

    /** Marks a test, which is a static method without parameters. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @interface Test {}

    /** The test cannot run here. */
    static final class Skipped extends RuntimeException {
        private static final long serialVersionUID = 1;

        Skipped(String reason) {
            super(reason);
        }
    }

    interface Action {
        void run() throws Exception;
    }

    interface Call {
        void run(Client client) throws Exception;
    }

    /** Runs all tests, or those whose names have one of the given texts. */
    public static void main(String[] only) throws Exception {
        // The JDK refuses old versions of TLS itself. Without this, no test shows that the client does too.
        Security.setProperty("jdk.tls.disabledAlgorithms", "");
        // These tests wait for an approval. They never start, also when somebody gives their name.
        List<String> held = Files.readAllLines(Path.of("held-tests.txt"));
        held.forEach(name -> System.out.println("HELD " + name));
        ExecutorService pool = Executors.newFixedThreadPool(6);
        Map<String, Future<String>> results = new TreeMap<>();
        for (Class<?> owner : CLASSES) {
            for (Method method : owner.getDeclaredMethods()) {
                String name = owner.getSimpleName() + "." + method.getName();
                if (method.isAnnotationPresent(Test.class) && !held.contains(name)
                        && (only.length == 0 || Arrays.stream(only).anyMatch(name::contains))) {
                    results.put(name, pool.submit(() -> run(method)));
                }
            }
        }
        int[] counts = new int[3];
        for (Map.Entry<String, Future<String>> result : results.entrySet()) {
            String text = result.getValue().get(5, TimeUnit.MINUTES);
            counts[text.startsWith("ok") ? 0 : text.startsWith("FAIL") ? 1 : 2]++;
            System.out.println(result.getKey() + ": " + text);
        }
        pool.shutdown();
        System.out.printf("%d passed, %d failed, %d skipped, %d held, Java %s%n",
                counts[0], counts[1], counts[2], held.size(), Runtime.version());
        System.exit(counts[1] == 0 && counts[0] > 0 ? 0 : 1);
    }

    private static String run(Method method) {
        long start = System.nanoTime();
        try {
            method.invoke(null);
            return "ok, " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms";
        } catch (InvocationTargetException e) {
            return e.getCause() instanceof Skipped skipped
                    ? "SKIP, " + skipped.getMessage() : "FAIL\n" + trace(e.getCause());
        } catch (IllegalAccessException e) {
            return "FAIL\n" + trace(e);
        }
    }

    static String trace(Throwable error) {
        StringWriter text = new StringWriter();
        error.printStackTrace(new PrintWriter(text, true));
        return text.toString();
    }

    static void isTrue(String name, boolean condition) {
        if (!condition) {
            throw new AssertionError(name);
        }
    }

    static void equal(String name, Object want, Object got) {
        if (!Objects.equals(want, got)) {
            throw new AssertionError(name + "\nwant " + want + "\ngot  " + got);
        }
    }

    /** Runs an action that must end with exactly this error, and looks for the token and the value in it. */
    static <T extends HonkException> T fails(Class<T> kind, String name, Action action) {
        try {
            action.run();
        } catch (Exception e) {
            if (e.getClass() != kind) {
                throw new AssertionError(name + ": want " + kind.getSimpleName() + ", got " + trace(e));
            }
            noMarks(name, e);
            isTrue(name + " has a cause", e.getCause() == null && e.getSuppressed().length == 0);
            return kind.cast(e);
        }
        throw new AssertionError(name + ": want " + kind.getSimpleName() + ", and there was no error");
    }

    /** Looks for the token and the value in each text that an object gives. */
    static void noMarks(String name, Object object) {
        List<String> texts = new ArrayList<>(List.of(object.toString(), String.valueOf(List.of(object))));
        if (object instanceof Throwable error) {
            texts.add(trace(error));
        }
        if (object instanceof Serializable) {
            texts.add(new String(serialized(object), StandardCharsets.ISO_8859_1));
        }
        for (String text : texts) {
            isTrue(name + " shows a mark: " + text, !text.contains(TOKEN) && !text.contains(VALUE));
        }
    }

    static byte[] serialized(Object object) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(object);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return bytes.toByteArray();
    }

    /** A program of the JDK that runs the tests. */
    static String program(String name) {
        return Path.of(System.getProperty("java.home"), "bin", name).toString();
    }

    /**
     * Runs a program with only the given environment, and returns what it writes.
     *
     * @param command the first part is a full path
     */
    static String execute(Path folder, Map<String, String> environment, List<String> command) throws Exception {
        return execute(folder, environment, command, null);
    }

    /**
     * Is {@link #execute(Path, Map, List)}, but the result has only the standard output.
     *
     * @param errors the file for the standard error, or null to have it in the result
     */
    static String execute(Path folder, Map<String, String> environment, List<String> command, Path errors)
            throws Exception {
        isTrue("a full path", Path.of(command.get(0)).isAbsolute());
        ProcessBuilder builder = new ProcessBuilder(command).directory(folder.toFile());
        if (errors == null) {
            builder.redirectErrorStream(true);
        } else {
            builder.redirectError(errors.toFile());
        }
        builder.environment().clear();
        builder.environment().putAll(environment);
        Process process = builder.start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError(command.get(0) + " did not end");
        }
        String all = errors == null ? out : out + Files.readString(errors);
        equal(command.get(0) + " wrote: " + all, 0, process.exitValue());
        return out;
    }

    /** Runs the main method of a class of the tests in a new JVM. */
    static String executeJava(Class<?> main, List<String> options, List<String> arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(program("java")));
        command.addAll(options);
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), main.getName()));
        command.addAll(arguments);
        return execute(Path.of("").toAbsolutePath(), Map.of(), command);
    }
}
