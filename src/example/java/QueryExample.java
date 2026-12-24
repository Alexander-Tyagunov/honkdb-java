import io.github.alexandertyagunov.lobsterdb.Client;
import io.github.alexandertyagunov.lobsterdb.Types.Result;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

final class QueryExample {
    private QueryExample() {}

    public static void main(String[] args) {
        try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
            Result result = db.query("products | where price > $least | sort -price | select name, price",
                    Map.of("least", new BigDecimal("5.00")));
            for (List<Object> row : result.rows()) {
                System.out.println(row.get(0) + " " + row.get(1));
            }
        }
    }
}
