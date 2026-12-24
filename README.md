# LobsterDB for Java

A client for a [LobsterDB server](https://github.com/Alexander-Tyagunov/LobsterDB/blob/main/docs/server.md). It uses only the Java library.

It needs Java 17 or later. The protection of TLS comes from the JDK, and older patches have known defects there. So
run your program with 17.0.21, 21.0.13, 25.0.5 or 27.0.1, or a later patch of one of them.

There is no release yet, and the names can change until then. It follows version 1 of the
[API contract](https://github.com/Alexander-Tyagunov/LobsterDB/blob/main/docs/api/README.md), and it refuses the answers of an older server.

All examples work with the demo shop. `lobster demo shop.lobster` makes it, and the
[server documentation](https://github.com/Alexander-Tyagunov/LobsterDB/blob/main/docs/server.md) tells how to start a server with it.

## Query

Make a token with the role `read`, and put it into the variable `LOBSTER_TOKEN` from your secret store. The client
does not read the variable itself.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
    Result result = db.query("products | where price > $least | sort -price | select name, price",
            Map.of("least", new BigDecimal("5.00")));
    for (List<Object> row : result.rows()) {
        System.out.println(row.get(0) + " " + row.get(1));
    }
}
```

Give each value as a parameter, and never put one into the text. The server puts it in the place of its `$name` after
it has read the query, so a value cannot change the query.

`result.records()` gives maps from the name of a column to its value. `result.stats().truncated()` is true when the
limit of rows removed some. `result.requestId()` finds the call in the log of the server.

The types for data, such as `Result`, are in the class `Types`.

## Values

| Type of LobsterDB | In a result and a record | As a parameter |
| --- | --- | --- |
| `string`, `choice` | `String` | `String`, or `Param.choice("new")` |
| `bool` | `Boolean` | `Boolean` |
| `int` | `Long` | each integer of Java |
| `float` | `Double` | `Double` |
| `decimal` | `BigDecimal` | `BigDecimal` |
| `money EUR` | `BigDecimal`. The currency is in `result.types()` | `Param.money("EUR", amount)` |
| `link customers` | `Long`, the id | `Param.link("customers", id)` |
| `date` | `LocalDate` | `LocalDate` |
| `timestamp` | `Instant` | `Instant` |
| `appointment` | `Appointment` | `Appointment` |
| `file` | `FileInfo`. `NewFile` in a write | not possible |
| `json` | `Json` | not possible |
| no value | `null` | `null` |

`BigDecimal` and `Long` keep each digit. Do not make a `double` from an amount of money. `equals` of `BigDecimal` sees
a difference between `24.5` and `24.50`, so compare amounts with `compareTo`. For `in $name`, give a `List`.

`Map.of` does not accept `null`. Use a `HashMap` for a record with a field that has no value.

## Write

All changes of one call are saved, or none. This needs a token with the role `write`.

**Warning: this example changes product 1 and deletes item 1.** Try it with the demo shop.

```java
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
```

`dryRun` saves nothing and shows each record before and after.

A defect of the client after it sent a write also ends with `UnknownOutcome`. Only an `OutOfMemoryError` passes through
as it is, because the program must see it. After a write, handle it like `UnknownOutcome`.

After `UnknownOutcome`, the changes can be saved or not. Find out with a query for something that only this write has,
such as the number of an order. Send the changes again only when it is not there.

## Files

`downloadFile` returns the bytes and does not write to the disk. The name of the file comes from the person who saved
it, so choose the path yourself.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
    // This makes the collection documents, so it works one time with a database.
    var fields = List.of(Map.of("name", "title", "type", "string"), Map.of("name", "scan", "type", "file"));
    Change documents = Change.operation("create_collection",
            Map.of("collection", "documents", "fields", fields));
    NewFile scan = new NewFile("march.txt", "", "24.50 EUR\n".getBytes(StandardCharsets.UTF_8));
    Change bill = Change.insert("documents", Map.of("title", "Bill of March", "scan", scan));
    long id = db.write(List.of(documents, bill)).insertedIds().get(0);
    StoredFile file = db.downloadFile(new FilePlace("documents", id, "scan"));
    // CREATE_NEW does not replace a file that exists.
    Files.write(Path.of("bill.txt"), file.content(), StandardOpenOption.CREATE_NEW);
}
```

`uploadFile` sends the name of the file in a header and not in the address, because a proxy can write addresses to its
log. It refuses a name that could be a path, and one with characters that nobody sees.

## Errors

Each error is a `LobsterException`, which no method must declare. Its class tells what a program can do:

| Class | Meaning |
| --- | --- |
| `Config` | The address, the token or an option is not valid. Nothing was sent |
| `Request` | The client or the server refused the input. Nothing was saved |
| `Auth` | The token is not valid, or its role does not permit the call |
| `Connection` | There is no connection, or it broke. A write was not sent |
| `Timeout` | There was no answer in time, or the thread was interrupted. No write was saved |
| `Busy` | The server has no place for the call now. Nothing was saved |
| `Server` | The server failed. After a write, this is only a full disk, and nothing was saved |
| `Protocol` | The answer is not one of a LobsterDB server, or it is too large |
| `UnknownOutcome` | A write was sent, and there is no clear answer. It can be saved |

The text of an error has no value and no token. `code()` is the reason for programs, such as `not_unique`, and
`requestId()` finds the call in the log of the server. `start()` and `end()` mark the wrong part of a query, and
`position()` is the number of the wrong change. `serverMessage()` returns the text of the server. Do not log it: it can
have names from your request.

After a write, only an answer of the server itself with a code tells that nothing was saved. Each other answer, such as
a `503` of a proxy, is `UnknownOutcome`.

`toString` of each type of this client shows only a summary, also inside a record of your own. The lists and maps that
you take out of a result, such as `rows()`, print their values. A library that writes the parts of an object as JSON
or reads them by reflection shows the values too.

## Connection

Plain `http` works only for `127.0.0.0/8`, `[::1]` and `localhost`. Each other server needs `https`. For a private
certificate, give its authority to `rootCertificates` of `Client.builder`. No option turns the check of a certificate
off.

The client connects to `localhost` as 127.0.0.1, never ::1.

Use plain http only on the same computer, and start the server before the client. On a computer that other people use,
don't leave a client running while the server is stopped.

Many threads can use one `Client`, and it has at most 64 connections. Make one for the life of the program, and close
it at the end. An interruption of a thread stops its call, and the thread stays interrupted.

Each request has a new random value in the header `Lobster-Request-Check`, and the server sends it back. The client
refuses an answer without this value, because it can belong to another request. The error has the code
`request_check_failed`. An older server does not send the value, so the client does not work with it. The value does not
show who the server is. The certificate of `https` does that.

The client uses a connection again. With `reuseConnections(false)` of `Client.builder`, each request gets a new
one, which is slower.

The client ignores the proxy settings of the JVM, such as `https.proxyHost`, and has no option for a proxy.

## Limits

| Limit | Value |
| --- | --- |
| A new connection, and again its TLS handshake | 5 s, or `connectTimeout` |
| A call with its repetitions | 40 s, or `timeout` |
| A call with a file | 150 s, or `timeout` |
| A request | 4 MiB |
| A file | 25 MiB |
| Parameters of a query, and values of a list | 1000, and 10,000 |
| Levels of lists and objects in a request | 64 |
| An answer | 17 MiB, 100,000 rows and 4,000,000 values |

The client repeats `describe`, `query`, `history`, `downloadFile` and `health` at most twice after a broken connection
or a busy server. It never repeats a write or a dry run.

## Tests

The script needs only a JDK. The second argument is the `lobster` program for the tests with a real server. Without it,
they are skipped.

```bash
scripts/check.sh "$JAVA_HOME" /path/to/lobster
```
