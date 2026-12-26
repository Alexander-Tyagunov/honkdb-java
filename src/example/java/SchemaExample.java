import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaCollection;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaField;

final class SchemaExample {
    private SchemaExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            for (SchemaCollection collection : db.schema().collections()) {
                if (collection.name().equals("customers")) {
                    for (SchemaField field : collection.fields()) {
                        System.out.print(field.name() + " " + field.type() + "\n");
                    }
                }
            }
        }
    }
}
