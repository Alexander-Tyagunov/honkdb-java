import io.github.alexandertyagunov.honkdb.Client;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class PagesExample {
    private PagesExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
            Optional<Map<String, Object>> next = Optional.of(Map.of());
            while (next.isPresent()) {
                var part = db.content("pages", next.get());
                for (Object one : (List<?>) part.answer().get("pages")) {
                    var page = (Map<?, ?>) one;
                    System.out.print(page.get("address") + " " + (page.get("html") instanceof String) + "\n");
                }
                next = part.next().map(place -> {
                    // All parts must be of one version, also when somebody publishes in between.
                    Map<String, Object> members = new HashMap<>(place);
                    members.put("version", part.answer().get("version"));
                    return members;
                });
            }
        }
    }
}
