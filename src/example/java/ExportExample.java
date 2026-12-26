import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.Export;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

final class ExportExample {
    private ExportExample() {}

    public static void main(String[] args) throws IOException {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            // Only its owner can read this file.
            Path part = Files.createTempFile(Path.of("").toAbsolutePath(), "customers-", ".part");
            try (Export export = db.export("customers | select id, name");
                    BufferedWriter file = Files.newBufferedWriter(part)) {
                // An error here means that rows are missing. Then customers.txt does not change.
                for (var row = export.next(); row.isPresent(); row = export.next()) {
                    file.write(row.get().get(0) + "\t" + row.get().get(1) + "\n");
                }
            }
            // Only here, all rows are in the file.
            Files.move(part, Path.of("customers.txt"), StandardCopyOption.REPLACE_EXISTING);
            System.out.print("customers.txt is complete\n");
        }
    }
}
