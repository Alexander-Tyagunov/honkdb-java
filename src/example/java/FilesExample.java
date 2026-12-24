import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.FilePlace;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import io.github.alexandertyagunov.lobsterdb.Types.StoredFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

final class FilesExample {
    private FilesExample() {}

    public static void main(String[] args) throws IOException {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            // This makes the collection documents, so it works one time with a database.
            var fields = List.of(Map.of("name", "title", "type", "string"), Map.of("name", "scan", "type", "file"));
            Change documents = Change.operation("create_collection",
                    Map.of("collection", "documents", "fields", fields));
            NewFile scan = new NewFile("march.txt", "", "24.50 EUR\n".getBytes(StandardCharsets.UTF_8));
            Change bill = Change.insert("documents", Map.of("title", "Bill of March", "scan", scan));
            long id = db.write(List.of(documents, bill)).insertedIds().get(0).orElseThrow();
            StoredFile file = db.downloadFile(new FilePlace("documents", id, "scan"));
            // CREATE_NEW does not replace a file that exists.
            Files.write(Path.of("bill.txt"), file.content(), StandardOpenOption.CREATE_NEW);
        }
    }
}
