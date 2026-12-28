import io.github.alexandertyagunov.honkdb.Client;
import io.github.alexandertyagunov.honkdb.HonkException;
import io.github.alexandertyagunov.honkdb.Types.Change;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class PublishExample {
    private PublishExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
            Map<String, Object> publish = new HashMap<>();
            publish.put("expected", db.content("versions").answer().get("live"));
            var outline = db.content("outline", Map.of("path", "index")).answer();
            publish.put("documents", List.of(outline.get("document")));
            var tried = db.dryRun(List.of(Change.operation("publish", publish))).content().orElseThrow().get(0);
            for (Object one : (List<?>) tried.get("changes")) {
                var page = (Map<?, ?>) one;
                System.out.print(page.get("path") + " " + page.get("change") + "\n");
            }
            // Show the changes to a person here. The hash stops the publish when a draft changed since then.
            publish.put("sha256", tried.get("sha256"));
            var done = db.write(List.of(Change.operation("publish", publish))).content().orElseThrow().get(0);
            System.out.print("version " + done.get("version") + "\n");
        } catch (HonkException.UnknownOutcome e) {
            System.err.println("Published or not: ask for the versions first.");
            System.exit(1);
        }
    }
}
