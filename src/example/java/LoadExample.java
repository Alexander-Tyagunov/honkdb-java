import io.github.alexandertyagunov.honkdb.Client;
import io.github.alexandertyagunov.honkdb.Loads.LoadOptions;
import io.github.alexandertyagunov.honkdb.HonkException;
import io.github.alexandertyagunov.honkdb.Types.Change;
import io.github.alexandertyagunov.honkdb.Types.Ref;
import java.util.List;
import java.util.Map;

final class LoadExample {
    private LoadExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
            // Warning: this adds an order. Try it with the demo shop.
            try {
                var saved = db.load(List.of(
                        Change.insert("orders", Map.of("customer", 1, "status", "open")).ref("first"),
                        Change.insert("items", Map.of("order", new Ref("first"), "product", 1, "quantity", 3))),
                        new LoadOptions().reason("import"));
                System.out.print(saved.inserted() + " " + saved.refs().isPresent() + "\n");
            } catch (HonkException.UnknownOutcome e) {
                System.err.println("The load can be saved or not. Look before you send it again.");
            }
        }
    }
}
