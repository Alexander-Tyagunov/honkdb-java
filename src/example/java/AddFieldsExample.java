import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.LobsterException;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import java.util.List;
import java.util.Map;

final class AddFieldsExample {
    private AddFieldsExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            // Warning: this adds a field to products, so it works one time with a database. Try it with the demo shop.
            Change country = Change.addFields("products", List.of(Map.of("name", "country", "type", "string")))
                    .filling(Map.of("country", "DE"));
            for (var field : db.dryRun(List.of(country)).addedFields()) {
                System.out.println(field.field() + " " + field.filled() + " " + field.visibleToRoles().names());
            }
            db.write(List.of(country));
        } catch (LobsterException.RolesCanUse e) {
            System.err.println("Roles of the database would see or write the new field. Ask who decides about them.");
            System.exit(1);
        }
    }
}
