<p align="center">
  <a href="https://honkdb.com/sdk/java"><img src="docs/banner.webp" width="880" alt="HonkDB for Java, with the HonkDB goose"></a>
</p>

# HonkDB for Java

<p align="center">
  <a href="https://honkdb.com/sdk/java"><b>Website</b></a> ·
  <a href="docs/guide.md"><b>Guide</b></a> ·
  <a href="https://honkdb.com/docs/honkquery"><b>Query language</b></a> ·
  <a href="https://github.com/Alexander-Tyagunov/HonkDB"><b>HonkDB</b></a> ·
  <a href="CHANGELOG.md"><b>Changes</b></a> ·
  <a href="SECURITY.md"><b>Security</b></a>
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/com.honkdb/honkdb"><img src="https://img.shields.io/badge/Maven%20Central-com.honkdb%3Ahonkdb-2f8f5b" alt="Maven Central: com.honkdb:honkdb"></a>
  <a href="#compatibility"><img src="https://img.shields.io/badge/state-before%201.0-d98a1f" alt="State: before version 1.0"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/licence-Apache%202.0-3f70f2" alt="Licence: Apache 2.0"></a>
  <a href="#compatibility"><img src="https://img.shields.io/badge/Java-17%20or%20later-9c6b43" alt="Java 17 or later"></a>
  <a href="#install"><img src="https://img.shields.io/badge/other%20libraries-none-262b42" alt="other libraries: none"></a>
</p>

The client connects a Java program to a [HonkDB](https://honkdb.com) server. It uses only the Java library, and is a
module of its own.

## Install

With Maven, add this to the `dependencies` in `pom.xml`:

```xml
<dependency>
  <groupId>com.honkdb</groupId>
  <artifactId>honkdb</artifactId>
  <version>0.1.0</version>
</dependency>
```

With Gradle, add this to the `dependencies` in `build.gradle.kts`:

```kotlin
implementation("com.honkdb:honkdb:0.1.0")
```

The package is on [Maven Central](https://central.sonatype.com/artifact/com.honkdb/honkdb). To use the source code
instead, you need only a JDK. Get it, and run the other two commands in its folder. They make `honkdb.jar` beside it:

```bash
git clone https://github.com/Alexander-Tyagunov/honkdb-java.git
```

```bash
javac --release 17 -encoding UTF-8 -d ../honkdb-classes $(find src/main/java -name '*.java')
```

```bash
jar --create --file ../honkdb.jar -C ../honkdb-classes .
```

## Start a server

The examples work with the demo shop. Make it with the program `honk` from
[honkdb.com/download](https://honkdb.com/download):

```bash
honk demo shop.honk
```

Make a token that can only read, and put it into the variable `HONK_TOKEN` of this terminal. It is not on the screen and
not in the history of the shell:

```bash
HONK_TOKEN="$(honk user add shop.honk my-app --role read)" && export HONK_TOKEN
```

Start the server in a second terminal:

```bash
honk serve shop.honk
```

## Query

This prints the name and the price of each product that costs more than 5.00:

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    Result result = db.query("products | where price > $least | sort -price | select name, price",
            Map.of("least", new BigDecimal("5.00")));
    for (List<Object> row : result.rows()) {
        System.out.println(row.get(0) + " " + row.get(1));
    }
}
```

`Client` is in the package of the SDK, and `Result` is in its class `Types`. A `BigDecimal` keeps each digit of an
amount.

## Change a record

`edit` reads the fields that you name, gives them to your function and saves what it returns. When another program
changed one of these fields in the meantime, the client reads them again and runs the function again, so no change gets
lost. This needs a token with the role `write`. **This example changes item 2** of the demo shop.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    // Warning: this changes item 2. Try it with the demo shop.
    db.edit("items", 2, List.of("quantity"), item -> Map.of("quantity", item.getLong("quantity") + 1));
} catch (HonkException.UnknownOutcome e) {
    System.err.println("The change can be saved or not. Look before you make it again.");
    System.exit(1);
}
```

**The function can run up to 5 times.** So it must not send a mail, charge money or do anything else outside the
database. The [guide](docs/guide.md#change-a-record) has the rules.

### When the answer is lost

When a connection breaks after a write was sent, the error is `UnknownOutcome`: the changes can be saved or not. With
`writeKeys(true)` of `Client.builder`, the client can send the write again, and the server saves it only one time.
**HonkDB 0.1.0 cannot open the database after the first such write.** Read the
[details](docs/guide.md#repeat-a-write-safely) before you use it.

## What the client can do

| Task | In Java | Guide |
| --- | --- | --- |
| Ask a query, with values apart from the text | `query` | [Query](docs/guide.md#query) |
| Change a record without a lost change | `edit` | [Change a record](docs/guide.md#change-a-record) |
| Insert, update and delete in one transaction, or try it first | `write`, `dryRun` | [Write](docs/guide.md#write) |
| Get all rows of a large query | `export` | [Export](docs/guide.md#export) |
| Load many records in one transaction | `load`, `dryRunLoad` | [Load](docs/guide.md#load) |
| Save and read files | `uploadFile`, `downloadFile` | [Files](docs/guide.md#files) |
| Add fields to a collection | `Change.addFields` | [New fields](docs/guide.md#add-a-field) |
| Rename a field or a collection | `Change.renameField`, `Change.renameCollection` | [New names](docs/guide.md#rename-a-field-or-a-collection) |
| Look at the collections and fields | `schema`, `describe` | [Schema](docs/guide.md#schema) |
| Try a regular expression on your data | `tryPattern` | [Patterns](docs/guide.md#try-a-pattern) |
| Keep notes for agents and people | `remember`, `recall`, `forget` | [Memory](docs/guide.md#memory) |
| Read and publish the content of a website | `content`, `write` | [Website content](docs/guide.md#content-of-a-website) |

The server marks some of these parts as drafts, so their form can still change: new fields, renames, loads, exports,
patterns, memory and website content. [COMPATIBILITY.md](COMPATIBILITY.md) says what an older server does with them.

## Keep the token and the data safe

- Give each value as a parameter, and never put it into the text of the query.
- For another computer, the address needs `https`. The client always checks the certificate, and no option turns this
  off.
- Use plain http only on the same computer, and start the server before the client. On a computer that other people use,
  don't leave a client running while the server is stopped.
- Give the client a token with the smallest role that is sufficient, and never write the token into code.
- A connection that you saved in the app of HonkDB or with `honk connection` is only for the programs of HonkDB. Make a
  token of its own for your program, so that you can remove one without the other.
- After a lost answer to a write, the change can be saved or not. Catch `HonkException.UnknownOutcome`, and
  look at the data before you send it again.
- Do not set `-Djavax.net.debug` where real tokens are in use. Java can then print the token and the values.

[SECURITY.md](SECURITY.md) says how to report a problem.

## Compatibility

The client needs Java 17 or later. Use the newest patch, because the client uses the TLS of the JDK.
[COMPATIBILITY.md](COMPATIBILITY.md) has the versions in the tests, and what is not tested.

The client needs HonkDB 0.2.0 or later. It checks the header `Honk-Request-Check` of each answer, and refuses a server
that does not send it back. The names in the client can change before its version 1.0.

## Documents

- [Guide](docs/guide.md): each call with its rules, limits and errors. A test compares its examples with programs that
  the tests build.
- [honkdb.com/sdk/java](https://honkdb.com/sdk/java): the short page, with the command to install a release.
- [The server](https://honkdb.com/docs/server) and [People and apps](https://honkdb.com/docs/users): tokens, roles and TLS.
- [HonkQuery](https://honkdb.com/docs/honkquery): the query language.
- [HTTP API](https://honkdb.com/docs/api): what the client sends.
- The other SDKs: [Python](https://github.com/Alexander-Tyagunov/honkdb-python), [JavaScript and TypeScript](https://github.com/Alexander-Tyagunov/honkdb-js), [Go](https://github.com/Alexander-Tyagunov/honkdb-go), [Rust](https://github.com/Alexander-Tyagunov/honkdb-rust).

## Tests

This needs the program `honk`, which `cargo build --release -p honk-cli` makes in the repository of HonkDB. It runs all
checks and downloads nothing:

```bash
scripts/check.sh "$JAVA_HOME" ../HonkDB/target/release/honk
```

## Licence

[Apache 2.0](LICENSE)
