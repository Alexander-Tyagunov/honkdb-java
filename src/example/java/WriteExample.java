import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.LobsterException;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

final class WriteExample {
    private WriteExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            // Warning: this changes product 1 and deletes item 1. Try it with the demo shop.
            BigDecimal price = new BigDecimal("24.50");
            List<Change> changes = List.of(
                    Change.insert("products", Map.of("name", "Lamp", "price", price)),
                    Change.update("products", 1, Map.of("price", price)),
                    Change.delete("items", 1));
            System.out.println(db.dryRun(changes).records().size());
            System.out.println(db.write(changes, "new prices").insertedIds().size());
        } catch (LobsterException.UnknownOutcome e) {
            System.err.println("The changes can be saved or not. Look before you send them again.");
            System.exit(1);
        }
    }
}
