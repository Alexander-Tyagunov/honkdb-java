import com.honkdb.Client;
import com.honkdb.Patterns.PatternFit;
import com.honkdb.Patterns.PatternRequest;
import java.util.List;

final class PatternExample {
    private PatternExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
            var got = db.tryPattern(new PatternRequest("[A-Z][A-Za-z ]*")
                    .values(List.of("Lamp", "lamp")).field("products", "name"));
            for (PatternFit text : got.values()) {
                System.out.print(text.fits() + "\n");
            }
            System.out.print(got.column().orElseThrow().breaks() + " names do not fit\n");
        }
    }
}
