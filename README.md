# LobsterDB for Java

A client for a [LobsterDB](https://github.com/Alexander-Tyagunov/LobsterDB) server.
It uses only the Java library, and needs Java 17 or later.

There is no release yet, and the names can change until then.

## Change a record

`edit` reads the fields that you name, calls your function with them, and saves the result. When another client changed
one of these fields in the meantime, `edit` reads again and calls the function again. So no change is lost.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("LOBSTER_TOKEN"))) {
    // Warning: this changes item 2. Try it with the demo shop.
    db.edit("items", 2, List.of("quantity"), item -> Map.of("quantity", item.getLong("quantity") + 1));
} catch (LobsterException.UnknownOutcome e) {
    System.err.println("The change can be saved or not. Look before you make it again.");
    System.exit(1);
}
```

The function can run up to 5 times. It must only calculate, and not send mail, charge money or do anything else outside
the database. The [guide](docs/guide.md#change-a-record) has the details, and the start of a server for this example.

## When the answer is lost

When a connection breaks after a write was sent, the error is `UnknownOutcome`: the changes can be saved or not. With
`writeKeys(true)` of `Client.builder`, the client can send the write again, and the server saves it only one time.
**LobsterDB 0.1.0 cannot open the database after the first such write.** Read the
[details](docs/guide.md#repeat-a-write-safely) before you use it.

## More

- [Add a field](docs/guide.md#add-a-field) to a collection that has records, with a dry run first.
- [Memory](docs/guide.md#memory): short notes that agents and people save for each other.
- [Try a pattern](docs/guide.md#try-a-pattern) on texts and on a field.
- [Schema](docs/guide.md#schema): the collections, fields and rules as values for a program.
- [Export](docs/guide.md#export) all rows of a query, and [load](docs/guide.md#load) many changes in one transaction.
- [Replace only the file that you read](docs/guide.md#replace-only-the-file-that-you-read).
- [Guide](docs/guide.md): queries, values, changes, writes, files, errors, connections and limits, with examples that a
  test runs.
- [COMPATIBILITY.md](COMPATIBILITY.md): the versions in the tests, and what is not tested.
- [SECURITY.md](SECURITY.md): how to report a problem.
- [CHANGELOG.md](CHANGELOG.md): what changed.

This runs all checks and downloads nothing:

```bash
scripts/check.sh "$JAVA_HOME" /path/to/lobster
```
