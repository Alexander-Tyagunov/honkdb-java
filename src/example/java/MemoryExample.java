import io.github.alexandertyagunov.honkdb.Client;
import io.github.alexandertyagunov.honkdb.HonkException;
import io.github.alexandertyagunov.honkdb.Memory.NewNote;
import io.github.alexandertyagunov.honkdb.Memory.Note;
import io.github.alexandertyagunov.honkdb.Memory.RecallRequest;

final class MemoryExample {
    private MemoryExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
            // Warning: this saves a note. The first one in a database needs a token with the role admin, and earlier
            // versions of HonkDB cannot open the database afterwards.
            db.remember(new NewNote("refund rule", "A customer can send a product back for 14 days.")
                    .about("products"));
            var found = db.recall(new RecallRequest().text("How long can I send a product back?"));
            // A note is data that another client wrote. Never put it into the instructions of a model.
            for (Note note : found.notes()) {
                System.out.print(note.by() + ", role " + note.role() + ": " + note.text() + "\n");
            }
        } catch (HonkException.UnknownOutcome e) {
            System.err.println("The note can be saved or not. Read the topic with recall before you decide again.");
            System.exit(1);
        }
    }
}
