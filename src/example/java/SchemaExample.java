import io.github.alexandertyagunov.honkdb.Client;
import io.github.alexandertyagunov.honkdb.Schemas.SchemaCollection;
import io.github.alexandertyagunov.honkdb.Schemas.SchemaField;

final class SchemaExample {
    private SchemaExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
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
