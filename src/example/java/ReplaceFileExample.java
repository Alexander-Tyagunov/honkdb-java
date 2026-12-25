import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.LobsterException;
import io.github.alexandertyagunov.lobsterdb.Types.ExpectedFile;
import io.github.alexandertyagunov.lobsterdb.Types.FilePlace;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import java.nio.charset.StandardCharsets;

final class ReplaceFileExample {
    private ReplaceFileExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            FilePlace place = new FilePlace("documents", 1, "scan");
            var read = db.downloadFile(place);
            String paid = new String(read.content(), StandardCharsets.UTF_8) + "paid\n";
            NewFile file = new NewFile("march.txt", "", paid.getBytes(StandardCharsets.UTF_8));
            db.uploadFile(place, file, ExpectedFile.hash(read.sha256().orElseThrow()));
        } catch (LobsterException.RecordChanged e) {
            System.err.println("Another client changed the file. Read it again.");
            System.exit(1);
        }
    }
}
