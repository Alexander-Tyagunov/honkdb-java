import io.github.alexandertyagunov.honkdb.Client;
import io.github.alexandertyagunov.honkdb.Memory.NewNote;
import io.github.alexandertyagunov.honkdb.Memory.RecallRequest;

final class MemoryRecordExample {
    private MemoryRecordExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
            var row = db.query("orders | sort id | take 1 | select id, customer").rows().get(0);
            long order = (Long) row.get(0);
            long customer = (Long) row.get(1);
            db.remember(new NewNote("habit", "Pays each invoice after the first reminder.")
                    .about("customers").record(customer).cites("orders/" + order));
            // An agent that works on the order finds the note about its customer, without a word of it.
            var found = db.recall(new RecallRequest().about("orders").record(order).limit(1).steps());
            for (var note : found.notes()) {
                System.out.print(note.text() + " " + note.cites() + "\n");
            }
            for (var step : found.steps()) {
                System.out.print(step.record().orElse("a note") + " " + step.by() + "\n");
            }
        }
    }
}
