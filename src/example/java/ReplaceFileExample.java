import io.github.alexandertyagunov.honkdb.Client;
import io.github.alexandertyagunov.honkdb.HonkException;
import io.github.alexandertyagunov.honkdb.Types.ExpectedFile;
import io.github.alexandertyagunov.honkdb.Types.FilePlace;
import io.github.alexandertyagunov.honkdb.Types.NewFile;
import java.nio.charset.StandardCharsets;

final class ReplaceFileExample {
    private ReplaceFileExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
            FilePlace place = new FilePlace("documents", 1, "scan");
            var read = db.downloadFile(place);
            String paid = new String(read.content(), StandardCharsets.UTF_8) + "paid\n";
            NewFile file = new NewFile("march.txt", "", paid.getBytes(StandardCharsets.UTF_8));
            db.uploadFile(place, file, ExpectedFile.hash(read.sha256().orElseThrow()));
        } catch (HonkException.RecordChanged e) {
            System.err.println("Another client changed the file. Read it again.");
            System.exit(1);
        }
    }
}
