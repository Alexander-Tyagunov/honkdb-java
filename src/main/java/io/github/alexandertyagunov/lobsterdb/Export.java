package io.github.alexandertyagunov.lobsterdb;

import io.github.alexandertyagunov.lobsterdb.LobsterException.Facts;
import io.github.alexandertyagunov.lobsterdb.LobsterException.ServerText;
import io.github.alexandertyagunov.lobsterdb.Transport.Answer;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The rows of a query while they arrive, from {@link Client#export}. The server says that this part of its API is a
 * draft.
 *
 * <p><b>The rows are complete only when {@link #next} returns an empty value.</b> A program that saves the rows must
 * wait for this before it uses them. One thread at a time can use an export.
 */
public final class Export implements AutoCloseable {
    private static final String OPERATION = "export";

    private final Lines lines;
    private final String requestId;
    private final List<String> columns;
    private final List<String> types;
    private final List<Function<JsonReader, Object>> readers;
    private long count;
    private boolean isOver;

    /** Reads the first line. The caller closes the answer after an error. */
    Export(Answer answer) {
        lines = answer.lines();
        requestId = answer.requestId();
        List<List<String>> head = Client.read(OPERATION, answer.body(), () -> Answers.head(answer.body()));
        columns = head.get(0);
        types = head.get(1);
        readers = Answers.readers(types);
        lines.stay();
    }

    /** The names of the columns. */
    public List<String> columns() {
        return columns;
    }

    /** The types of the columns, as in {@link Types.Result}. */
    public List<String> types() {
        return types;
    }

    /** Finds the call in the log of the server. */
    public String requestId() {
        return requestId;
    }

    /**
     * Returns the next row, with the values of a row of {@link Types.Result}. It is empty when all rows were there.
     * Each other end is an error: a broken connection, a wrong number of rows, or an error of the server. After the
     * end or an error, another call is an error too.
     */
    public Optional<List<Object>> next() {
        Client.needStack();
        if (isOver) {
            throw LobsterException.refuse("the rows of an export can be read one time. Make a new export");
        }
        boolean isRow = false;
        try {
            byte[] line = lines.line();
            if (line.length == 0) {
                throw LobsterException.notLobster(OPERATION);
            }
            if (line[0] == '[') {
                List<Object> row = Client.read(OPERATION, line, () -> JsonReader.read(
                        line, JsonReader.MAX_ANSWER_DEPTH, in -> Answers.row(in, readers)));
                count++;
                isRow = true;
                return Optional.of(row);
            }
            checkEnd(line);
            lines.end();
            return Optional.empty();
        } catch (IOException e) {
            throw lines.failure(e);
        } finally {
            if (!isRow) {
                close();
            }
        }
    }

    private void checkEnd(byte[] line) {
        var read = new Object() {
            boolean isEnd;
            long rows = -1;
            boolean isError;
        };
        LobsterException failed = Client.read(OPERATION, line, () -> {
            Answers.object(line, in -> name -> {
                switch (name) {
                    case "end" -> read.isEnd = in.bool();
                    case "rows" -> read.rows = in.count();
                    case "error" -> {
                        read.isError = true;
                        in.skip();
                    }
                    default -> in.skip();
                }
            });
            // The status was 200, so the error has none.
            Facts facts = new Facts(OPERATION, 0, "", requestId, ServerText.NONE);
            return read.isError ? new LobsterException.Server(Transport.withDetails(facts, line), "") : null;
        });
        if (failed != null) {
            throw failed;
        }
        if (!read.isEnd || read.rows != count) {
            throw LobsterException.notLobster(OPERATION);
        }
    }

    /** Ends the export. After an early end, the connection is closed too. */
    @Override
    public void close() {
        isOver = true;
        lines.close();
    }

    @Override
    public String toString() {
        return "Export(" + columns.size() + " columns)";
    }
}
