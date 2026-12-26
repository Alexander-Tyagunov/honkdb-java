import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.Loads.LoadOptions;
import io.github.alexandertyagunov.lobsterdb.LobsterException;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.Ref;
import java.util.List;
import java.util.Map;

final class LoadExample {
    private LoadExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            // Warning: this adds an order. Try it with the demo shop.
            try {
                var saved = db.load(List.of(
                        Change.insert("orders", Map.of("customer", 1, "status", "new")).ref("first"),
                        Change.insert("items", Map.of("order", new Ref("first"), "product", 1, "quantity", 3))),
                        new LoadOptions().reason("import"));
                System.out.print(saved.inserted() + " " + saved.refs().isPresent() + "\n");
            } catch (LobsterException.UnknownOutcome e) {
                System.err.println("The load can be saved or not. Look before you send it again.");
            }
        }
    }
}
