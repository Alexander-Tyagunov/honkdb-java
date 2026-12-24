import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.LobsterException;
import java.util.List;
import java.util.Map;

final class EditExample {
    private EditExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            // Warning: this changes item 2. Try it with the demo shop.
            db.edit("items", 2, List.of("quantity"), item -> Map.of("quantity", item.getLong("quantity") + 1));
        } catch (LobsterException.UnknownOutcome e) {
            System.err.println("The change can be saved or not. Look before you make it again.");
            System.exit(1);
        }
    }
}
