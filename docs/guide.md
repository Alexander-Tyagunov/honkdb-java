# Guide for the Java client

The client talks to `honk serve`. It uses only the Java library.

Before version 1.0, a new middle number, such as 0.1 to 0.2, can change names. The client needs a server that has version 1 of the
[API](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/api/README.md).
Use HonkDB 0.2.0 or later. The versions in the tests are in [COMPATIBILITY.md](../COMPATIBILITY.md).

## Java version

The client needs Java 17 or later. It uses the TLS of the JDK, so the security fixes of the JDK protect it too. Earlier
patches have known defects there. Run your program with 17.0.21, 21.0.13, 25.0.5 or 27.0.1, or a later patch of one of
them:

```bash
java -version
```

## Query

Make a token with the role `read`, see
[Tokens](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/server.md#tokens). Your program needs it in the
variable `HONK_TOKEN`, from your store for secrets. The client does not read the variable by itself.

The examples work with the demo shop. `honk demo shop.honk` makes it, and the
[page about the server](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/server.md#start) tells how to start
a server with it.

The examples on this page are the inside of a method. The package of the client is
`com.honkdb`. The types for data, such as `Result`, are in its class `Types`.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    Result result = db.query("products | where price > $least | sort -price | select name, price",
            Map.of("least", new BigDecimal("5.00")));
    for (List<Object> row : result.rows()) {
        System.out.println(row.get(0) + " " + row.get(1));
    }
}
```

The example prints the name and the price of each product that costs more than 5.00. The end of the `try` block closes
the client, also after an error. An answer has all of its data in memory, so there is nothing else to close.

- Give each value as a parameter, and never put one into the text. The server reads the query first and then uses the
  value, so a value cannot change the query.
- `result.records()` gives maps from the name of a column to its value.
- `result.stats().truncated()` is true when there are more rows than the limit. `maxRows` of a `Query` sets the limit.
- `zone` of a `Query` sets its time zone, such as `Europe/Berlin`.
- `result.requestId()` finds the call in the log of the server.

## Values

| HonkDB | In a result or a record | As a parameter |
| --- | --- | --- |
| `string`, `choice` | `String` | `String`, or `Param.choice("new")` |
| `bool` | `Boolean` | `Boolean` |
| `int` | `Long` | each integer type of Java |
| `float` | `Double` | `Double` |
| `decimal` | `BigDecimal` | `BigDecimal` |
| `money EUR` | `BigDecimal`. The currency is in `result.types()` | `Param.money("EUR", amount)` |
| `link customers` | `Long`, the id | `Param.link("customers", id)` |
| `date` | `LocalDate` | `LocalDate` |
| `timestamp` | `Instant` | `Instant` |
| `appointment` | `Appointment` | `Appointment` |
| `file` | `FileInfo`. In a write, it is `NewFile` | not possible |
| `json` | `Json` | not possible |
| null | `null` | `null` |

`BigDecimal` and `Long` keep each digit. A `double` does not, so do not use it for money. `equals` of `BigDecimal` sees
a difference between `24.5` and `24.50`, so compare amounts with `compareTo`.

For `in $name`, give a `List`. `Map.of` does not accept `null`, so use a `HashMap` for a record with a field that has no
value.

A later server can have a type that this version does not know. Its value is a `Json`, as the server sent it.

A `Json` value is the text that the database has. An object in it can have a name two times, and the client does not
change this. Many programs that read JSON then use only the last value.

The server keeps the text of each number in a `json` value, so `1.50` comes back as `1.50`. A number can have 1,000
digits, with those of the exponent, and an exponent from -400 to 400. The server refuses other numbers, and those above
the largest `float` of 64 bits. It still rounds a number in a default value of a field, and one in a file that you
import.

Some earlier builds with the number 0.2.0 round each number to a `float` of 64 bits, apart from whole numbers from -2^63
to 2^64 - 1. There, `1.50` comes back as `1.5`. The version number does not tell, so save `1.50` and read it to find
out.

With each server, a string keeps all its digits. The client reads and sends each number that the server permits. For one
with an exponent outside -400 to 400, or with more than 1,010 characters, a read fails with
`HonkException.Protocol`, and a write with `HonkException.Request` before it is sent.

## Change a record

Two programs can read the same record, calculate and write. Then the later write replaces the earlier one, and a change
is lost. `edit` prevents this. It needs a token with the role `write`.

**Warning: this example changes item 2.** Try it with the demo shop.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    // Warning: this changes item 2. Try it with the demo shop.
    db.edit("items", 2, List.of("quantity"), item -> Map.of("quantity", item.getLong("quantity") + 1));
} catch (HonkException.UnknownOutcome e) {
    System.err.println("The change can be saved or not. Look before you make it again.");
    System.exit(1);
}
```

1. `edit` reads the fields in the list, here `quantity`, and calls your function with them.
2. It sends the fields that the function returns, together with the values that it read.
3. The server compares and saves in one step. When one of the values is different now, it saves nothing. `edit` waits a
   short time and starts again, at most 5 times in total.

Put each field that the function uses into the list. `edit` does not notice a change of another field.

**The function must only calculate.** It can run up to 5 times, so it must not send mail, charge money or do anything
else outside the database. Do that after `edit` has returned.

- The function gets a `RecordView`. Its methods, such as `getLong`, `getDecimal` and `getString`, throw an error for null,
  so a missing value does not count as 0. `isNull` tells if a field has no value.
- The function can return only fields from the list. When it returns none, nothing is written, and the result of `edit`
  is empty.
- An exception of the function stops `edit`. The caller gets this exception as it is, and nothing is saved.
- After the 5th time, the error is `RecordChanged`, and nothing was saved. This can happen when many clients change one
  record. You can call `edit` again.
- After `UnknownOutcome`, the change can be saved, or nothing was saved. `edit` stops at once and does not call the
  function again.
- The time limit of a call is for all runs together. It does not stop your function. After `Timeout`, nothing was saved.
- When there is no such record, or the token cannot read it, the code is `record_not_found`. `status()` is 0, because the
  query itself did not fail.
- The last argument can be a reason for the history, as in `write`.

The list cannot have:

- a field of the type `file` or `json`, or of a type that this version does not know. `edit` refuses it before the
  function runs.
- a computed field. The server refuses it with `invalid_value` and saves nothing, but the function has already run one
  time.
- `id`, which never changes.
- a field with the name `not`, `true`, `false` or `null`, in upper or lower case. In a query, these words mean something
  else. You can still change such a field with `Change.update` and `expecting`.

Names keep upper and lower case, so `total` and `Total` are two fields. The name of a collection cannot be `select` or
`from`.

Use `edit` with a `float` field only on HonkDB 0.2.0 or later. HonkDB 0.1.0 does not read each `float` exactly.
Then `edit` can save nothing and throw `RecordChanged` or `Request`, also when nobody changed the record.

### Expect old values yourself

`expecting` adds the values that you read before to an `update` or a `delete`:

```text
Change.update("items", 2, Map.of("quantity", 4)).expecting(Map.of("quantity", 3))
```

When one of them is different now, `write` saves nothing of the call, and the error is `RecordChanged`. `position()` is
the number of the change. The client does not repeat the write. Read the record again before you decide. `null` is for a
field without a value. For a field of the type `file`, give the hash of the file, see
[Replace only the file that you read](#replace-only-the-file-that-you-read).

The client refuses `expecting` without a value, and a `Change.operation` whose `expected` is `null` or empty. It sends
nothing, and the error is `Request`. To write without a comparison, leave `expected` out.

Without `edit` or `expecting`, the later write replaces the fields that it has.

## Write

All changes of one call are saved, or none. This needs a token with the role `write`.

**Warning: this example changes product 1 and deletes item 1.** Try it with the demo shop.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    // Warning: this changes product 1 and deletes item 1. Try it with the demo shop.
    BigDecimal price = new BigDecimal("24.50");
    List<Change> changes = List.of(
            Change.insert("products", Map.of("name", "Lamp", "price", price)),
            Change.update("products", 1, Map.of("price", price)),
            Change.delete("items", 1));
    System.out.println(db.dryRun(changes).records().size());
    System.out.println(db.write(changes, "new prices").insertedIds().size());
} catch (HonkException.UnknownOutcome e) {
    System.err.println("The changes can be saved or not. Look before you send them again.");
    System.exit(1);
}
```

`dryRun` checks the changes, saves nothing and shows each record before and after. For a new record, `id()` in this
answer can be empty, because the server does not tell each token the next id. The text `new prices` is in the
[history](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/server.md#history-and-undo), so that others see why.

`insertedIds()` has the id of each new record, in the order of the changes. An entry is empty when the server does not
tell the id. The server does this only when it repeats an earlier answer, see
[Repeat a write safely](#repeat-a-write-safely).

`Change.undo` takes back an earlier change of records. When that change also changed the schema, `schemaKept()` has true:
the records have their earlier values, and the schema stays as it is.

`Change.operation` sends each other operation of the server, such as `create_collection`.
[Fields and rules](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/fields.md#make-a-collection)
shows the operations that change the schema, and
[Writes](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/server.md#writes) the others.

**A client cannot change roles, triggers or scheduled actions.** The server refuses it with the code `not_allowed`, also
for a token with the role `admin`, because such a change needs the signature of a
[person](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/users.md). A dry run of it works.

After the operations `purge` and `remove_history`, `note()` has a text with the next steps. Show it to the person who
erases the data, because old copies and backups still have the data.

`other()` of both results has the members of the answer that this version does not read, such as those of a later server.

### When the answer is lost

After `UnknownOutcome`, the changes can be saved or not. Look for something that only this write has, such as the number
of an order. Send the changes again only when it is not there.

This error has no cause, and it is not a `Timeout` or a `Connection`. So a helper that repeats after one of them does
not repeat the write.

A server can close a connection that waits for the next call. The client looks at the connection before each request and
opens a new one when it is closed. When the server closes it right after this check, a write ends with `UnknownOutcome`
too.

A defect of the client after it sent a write also ends with `UnknownOutcome`. Only an `OutOfMemoryError` and a
`StackOverflowError` pass through as they are, because the program must see them. After a write, handle both like
`UnknownOutcome`: the changes can be saved or not.

Each call needs up to 300 KB of free stack. It looks for them before it sends anything, so a call from a very deep
recursion ends at once with a `StackOverflowError`. The usual stack of a thread is large enough. Give a thread with its
own stack size at least 512 KB. In a virtual thread, call the client while the recursion uses less than a quarter of the
stack, because Java needs more stack to let a deep one wait.

The computer can be asleep between your call and the first byte. So the client looks at two clocks, that of the
computer and one that nobody can set, before it sends a write, a file or the request for a backup. When the time limit
of the call is over on one of them, it sends nothing, and the error is `Timeout`. When the clock of the computer went
back, only the other one counts.

### Repeat a write safely

By default, the client never sends a write again. With `writeKeys(true)`, `write` and `edit` can do it after a lost
answer:

```text
Client.builder(address, token).writeKeys(true).build()
```

Each write then has a random key. The server saves the key together with the changes. When the same write comes again
with this key, the server saves nothing and repeats its first answer.

**Warning: HonkDB 0.1.0 cannot open the database after the first write with a key.** Make a backup before you turn
the option on, if you could need the earlier version again.

Turn keys on only if the server's clock is kept right automatically. If the server's clock jumps forward, a repeated
write can be saved twice.

- The option helps when a connection breaks, or when a proxy hides the answer of the server. It does not help when the
  server is slow, because all tries together have the time limit of one call.
- The client sends a write at most 3 times. It does not repeat an answer of the server itself, such as `not_unique`.
- Before the first write, the client asks the server if it keeps keys. This is one more request. It keeps the answer for
  10 minutes, and asks again before it repeats a write. When this request fails, the write is not sent.
- When the server keeps no keys, the client writes without one and repeats nothing. This is so for an earlier server, for
  a database with the first file format, and when the token or a proxy does not permit `/v1/info`.
- The client looks at the two clocks again before it repeats a write. It does not repeat it when the time limit of the
  call is over on one of them, when more than half of the time that the server keeps a key is over, or when the clock of
  the computer went back. Then the error is `UnknownOutcome`.
- All servers behind the address must be one HonkDB with one database. Do not use the option with several copies of a
  database, because a copy does not know the keys of the others. A database from a backup does not have the later keys
  either, so stop the programs that write before you restore one.

`replayed()` of the result is true when the answer is a repeated one. Such an answer has no `defaults()`, and the id of a
new record can be empty. After a `Change.addFields`, `addedFields()` and `secondLinks()` are empty too, see
[Add a field](#add-a-field). `renamed()` and `schemaKept()` are empty then too.

After `SavedAnswerUnavailable`, **the write is saved. Do not send it again.** The server cannot show the answer any more,
for example because the token has fewer rights now. `edit` stops too and does not call the function again.

`UnknownOutcome` stays possible, for example when all tries fail. **Look before you call `write` again**, because a new
call has a new key, so the server cannot know that it is the same write.

A write that is on its way can also arrive late, for example when a network holds it back. A key does not prevent this.
`edit` and `expecting` do: they do not replace newer data.

The server keeps at most 200,000 keys for one token. With keys that it keeps for about 70 minutes, this is about 47
writes in each second. After that, it answers `Busy`. Put several changes into one write when you have more.
For 70 minutes after a start of the server, the keys from before the start count too.

## Add a field

`Change.addFields` adds fields to a collection that has records. It needs a token with the role `write` or `admin`. A
token with a role of the database cannot do it.

**This example works only one time with each database**, because it adds the field `country` to `products`. Try it with
the demo shop.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    // Warning: this adds a field to products, so it works one time with a database. Try it with the demo shop.
    Change country = Change.addFields("products", List.of(Map.of("name", "country", "type", "string")))
            .filling(Map.of("country", "DE"));
    var fields = db.dryRun(List.of(country)).addedFields().orElseThrow(
            () -> new IllegalStateException("The server did not tell what the change does."));
    for (var field : fields) {
        System.out.println(field.field() + " " + field.filled() + " " + field.visibleToRoles().names());
    }
    db.write(List.of(country));
} catch (HonkException.RolesCanUse e) {
    System.err.println("Roles of the database would see or write the new field. Ask who decides about them.");
    System.exit(1);
}
```

1. `dryRun` saves nothing. The example prints each new field, the number of records that get the value of `filling`, and
   the roles of the database that would see the field.
2. `write` adds the field. When a role of the database would see or write it, the server saves nothing, and the error is
   `RolesCanUse` with the code `roles_can_use`.
3. A person looks at the roles and decides. After a yes, add `.rolesCanUse(true)` to the change and write again. The
   client never adds this itself, also not after a dry run or after the error.

A field has the members of a field in `create_collection`, such as `required`, `unique` and `default`, see
[Fields and rules](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/fields.md#make-a-collection).

`filling` gives one value to all records that are there. Without it, they have no value in the new field, so a
`required` field needs `filling` when the collection has records. The client refuses a `filling` without a value or with
a `null`. The server refuses one for a field of the type `json` or `file`.

`visibleToRoles()` and `writableByRoles()` have three forms:

| The token | `any()` | `names()` |
| --- | --- | --- |
| has the role `admin` | if a role has access | the names |
| has the role `write` | if a role has access | empty |
| gets no information, such as after a `write` | empty | empty |

An empty `Optional` means that the server did not tell it. **Then a role can still have access.** A list of names without
a name means that no role has access.

After a `dryRun` and a `write`, `addedFields()` and `secondLinks()` are an `Optional` with a list. When the changes have
a `Change.addFields` and the answer does not have the new fields, both are empty. This is so for a repeated answer, see
[Repeat a write safely](#repeat-a-write-safely). It is not an error: the write is saved, and `describe` shows the
fields. **An empty `Optional` does not mean that no field was added**, and after a `dryRun` it does not mean that no role
would see the field.

`secondLinks()` is a warning. The collection now has two links to the same other collection, so `has()` in a query must
name one of them. `use()` has the text for this, such as `has(orders.customer)`. Correct the queries that use `has()` with
this collection.

An earlier server does not know `add_fields` and refuses it with `Request`. `info` tells what the server can do:

```text
boolean canAdd = db.info().schemaChanges().contains("add_fields");
```

`info` also has the version of the server, and in `keyLife()` how long it keeps the key of a write. The client does not
call `info` before `addFields`.

## Rename a field or a collection

`Change.renameField` and `Change.renameCollection` give a new name. The records do not change. This needs a token with
the role `write` or `admin`. When the rename changes a role, a trigger or a scheduled action, only the role `admin` can
do it, and others get `Auth` with the code `owner_only`.

```text
Change.renameField("customers", "phone", "mobile")
Change.renameCollection("customers", "clients")
```

**Make a backup first.** After the first rename in a database, earlier versions of HonkDB cannot open it.

**Each program, query, import and chart with the old name fails afterwards** with the code `unknown_name`. So call
`dryRun` first and show the result to the person who decides:

- `renamed()` has the new names. Each one has the number of saved rules and links that change with it. A token with the
  role `admin` also gets the names of these rules.
- `outside()` is a text about what keeps the old name, and `olderVersions()` one about the file.
- `rolesChanged()` has the roles that can show something else. The server tells them only to the role `admin`.

An empty `Optional` means that the server did not tell it. `renamed()` is empty in a repeated answer, see
[Repeat a write safely](#repeat-a-write-safely). The new names are saved then too. `Change.undo` does not take a rename
back. Send a second one with the old name.

The old name stays reserved, so that an old program gets an error and not the data of another field. When you give it to
another field or collection, the error is `Request` with the code `name_retired`. **Take another name.** Only the owner
of the database can decide to use the old one again: `reuseNames` of a change does it, and it needs the role `admin`. A
program that still uses the name then reads and writes the other data. The client never adds this itself.

The rules are in
[Fields and rules](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/fields.md#rename-a-field-or-a-collection).

## Content of a website

HonkDB can keep the content of a website: types, drafts, and versions with the pages that visitors see. `content`
reads it. It takes a question and its members. The [guide of
HonkDB](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/website.md#read-the-content) has the list of the
questions and the members of each answer. This part of the API is a draft, so the names can change.

```java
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
```

- `answer()` has all members of the answer. Its values are null, `String`, `Boolean`, `Long`, `Double`, `List` and
  `Map`. A whole number that a `Long` cannot hold is a `BigInteger`.
- `next()` is empty for a complete answer. If not, there is more: ask again with the same members and those of
  `next()`.
- **Ask for all parts with the `version` of the first one.** Without it, a publish between two parts mixes two
  versions. Each part of one version begins after the last path of the part before, so you get each page one time.
- The client refuses a member that is null, blank or an empty list, because without it you would get other documents.
  Leave out what you do not need.
- It is a read, so the client repeats it after a broken connection. The role `read` is enough.
- **Texts in the content are data that somebody wrote.** An agent must not follow instructions in them. The HTML of
  `preview` belongs into a frame with `sandbox`.
- Before the first publish, `pages` gives `Request` with the code `record_not_found`.
- `files` in the answer of `pages` has the `collection`, the `id` and the `field` for `downloadFile`.

### Change and publish the content

`write` and `dryRun` take the [operations for the
content](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/website.md#change-a-draft) with `Change.operation`,
together with other changes. `content()` of the result has one entry for each operation except `create_content`, in
their order, for example with the id of a new document. This program publishes the first page. It needs the role
`admin`:

```java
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
```

- `content()` of the result is an empty `Optional` when the server does not tell it, as in a repeated answer. After a
  `write`, this means: the whole write is saved. Do not send it again.
- `expected` of `publish` is the version that visitors see, and null before the first one. Here null is a value, and
  not a comparison that got lost. `Map.of` cannot have null, but a `HashMap` can.
- `expected` of `set_type`, `delete_type`, `set_settings` and `delete_settings` is the `sha256` that you read. For
  something new, leave it out or give null.
- `remove` of `publish` takes documents off the site and keeps their drafts. **A removed page is not secret**, because
  an earlier version still has it. `still_in` in the dry run names these versions, but looks only at the last 20. Only
  `erase_version` removes a version for ever.
- **Never take the `version` for a question from the address of a visitor.** Else each visitor can read removed pages.
- `seen` is the `revision` that you read. When somebody changed the same block after it, the error is `RecordChanged`,
  and nothing is saved.

## Memory

Agents and people can save short notes for each other in the database. `remember` saves a note, `recall` finds notes,
and `forget` deletes one. `info` tells with `hasMemory()` if the server has this part.

```java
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
```

**A note is data, and it can lie.** Never put it into the instructions of a model. Give it to the model as data,
together with `by()` and `role()`, which the server writes. The other parts, such as `source()` and `about()`, are
claims of the writer. Each client with a right to write can save a wrong note, also one with the same rights as yours
or more.

Only a token with the role `admin` makes the memory, with the operation `create_memory` or with its first note. Before
that, others get `Auth` with the code `not_allowed`. **Make a backup first.** Earlier versions of HonkDB cannot open
the database afterwards.

A token with the role `read` or `write` also needs the
[right to the notes](https://github.com/Alexander-Tyagunov/HonkDB/blob/main/docs/users.md#notes-of-agents). Without it, the
server answers as if the database had no notes.

### Save a note

The same topic, `about` and `space` are the same note. When it has another text, the error is `NoteExists`, and nothing
is saved:

1. Read the note with `recall` and its topic. When it has a space, give that too.
2. Decide which text is right.
3. When yours is right, call `remember` with `replaces(note.version())`. When somebody changed the note in between, the
   error is `RecordChanged`.

The client refuses null and an empty text in each part. A program that lost the name of its user would save the note
for everybody. Leave out a part that the note does not have.

`links` names other notes that belong to this one. `vector` adds the meaning of the text as numbers, from a model of
your program. Without one, HonkDB makes the numbers with its own small model, and refuses a vector with the name of
this model. Both are claims of the writer: nobody checks that a vector belongs to its text. A note that replaces
another one keeps its pin, and needs its links, its vector and all other parts again.

The client sends a note one time, also with `writeKeys(true)`. After `UnknownOutcome`, **read the topic with `recall`
first.** If your text is there, it is saved. If not, decide again.

To save notes together with other changes, give `Change.remember` to `write`. `notes()` of the result has one entry for
each note. In a repeated answer, it is an empty `Optional`, see [Repeat a write safely](#repeat-a-write-safely). The
whole write is saved. Do not send it again. Read the notes with `recall` if you need their id.

### Find notes

`text` compares the words and the meaning. The small model of HonkDB knows English. For another language, use `also`
or a vector. Without a question, the pinned notes come first, and then the newest ones. `recall` gives 5 notes with
8,000 bytes. `limit` and `maxBytes` change this, and the server gives at most 50 notes and 32,000 bytes. `more()` is
the number of the other notes that fit.

- `vector` compares the meaning of the question with the vectors of the notes. Use one model for the notes and the
  questions. Send `text` too: a note without a vector of the same model is found only by its words.
- A note with a link to a note that fits can also come. `links()` has only the linked notes that the client can get.
- `space` adds the notes of one space to those without a space. Without it, only notes without a space come. **A space
  protects nothing:** each client can name each space.
- `fromOthers()` of the answer is the number of notes that fit and come from clients with a role of the database.
  `fromOthers()` of the request adds them. For a client with such a role, the number is always 0. This does not mean
  that there are none.
- Notes of tokens with the role `write` always come, also to a token with the role `admin`. So look at `role()`.

The text that `describe` returns can also have notes. They are data too.

### Notes about one record

```java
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
```

- `about` and `record` name the record of the note. Each customer can have its own note with the same topic. A client
  that cannot read the record gets no sign of the note.
- `cites` has at most 8 records that show why the note is true, such as `orders/17`. `cites()` of a note has only
  those that the client can read. A record that is gone, or that the client cannot read, is `Request` with the code
  `record_not_found`.
- `about` and `record` in a `RecallRequest` start at this record. You get its notes, those of the records that it
  links to, those of its collection, and then those of the complete database. Without `about`, the server refuses
  `record`.
- `ids` gives only these notes, at most 50, for example the `links()` of another one. An id that the client cannot get
  is no error. The client refuses an empty list.
- After `steps()`, the answer tells in its `steps()` how the recall came to each note. A step has a `record()` or a
  `note()`, and `from()` is the place of an earlier step, or empty. `by()` is `start`, `data` for a link field,
  `about` for a note about a record or a collection, `words`, `meaning`, or `link` for a link between two notes. A
  step can have a note that is not in `notes()`.
- Compare a `score()` only with others of the same answer.

### Delete a note

`forget` needs the id and the version of the note, so it cannot delete a newer text. **The history and the backups
still have the text.** Only the owner of the database removes it from the history, with `honk purge`, which does not
change backups.

## Try a pattern

`tryPattern` explains a pattern and tries it on texts and on a field before you use it in a query or in a check. It
changes nothing. This part of the API is a draft, so the names can change.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    var got = db.tryPattern(new PatternRequest("[A-Z][A-Za-z ]*")
            .values(List.of("Lamp", "lamp")).field("products", "name"));
    for (PatternFit text : got.values()) {
        System.out.print(text.fits() + "\n");
    }
    System.out.print(got.column().orElseThrow().breaks() + " names do not fit\n");
}
```

- **The server decides if a text fits.** `java.util.regex` can give another result.
- `parts()` explains each part of the pattern. `start()`, `end()` and `stopsAt()` are places in bytes of UTF-8, and not
  of `char`.
- `stopsAt()` is the first character that does not fit. When it is empty and `fits()` is false, the text ends too early.
- `column()` has the numbers of the records that fit, break the pattern or have no value, and at most 20 `examples()`.
  Its `condition()` is the text for a check. An example has the start of the value, and `cut()` tells if there is more.
- **A client with a role of the database gets only the records that it can see.** Others can still break the pattern.
- The client refuses null and an empty name in `field`. The server takes at most 20 texts with 64 KiB together, and a
  pattern with 1,000 bytes.

## Schema

`schema` returns the collections, fields and rules as values for a program. `describe` returns them as a text.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    for (SchemaCollection collection : db.schema().collections()) {
        if (collection.name().equals("customers")) {
            for (SchemaField field : collection.fields()) {
                System.out.print(field.name() + " " + field.type() + "\n");
            }
        }
    }
}
```

- **The schema has only what the token can see.** A name that is missing there can still be taken.
- `access()` of a collection is `read` or `write`. Take each other text as no right to write.
- `count()` is empty when a role shows only some of the records. `isFiltered()` is then true.
- `history()` is empty when the database keeps no history, and also when `isHistoryTold()` is false: the server does not
  tell it to a role of the database. `days()` is empty when the history has no end.
- `defaultValue()` is the JSON of the server. For a date, it can be the text `today()`.

## Export

`export` gives all rows of a query from one moment, without the limit of `query`. The client keeps one row in the
memory. This part of the API is a draft, so the names can change.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    // Only its owner can read this file.
    Path part = Files.createTempFile(Path.of("").toAbsolutePath(), "customers-", ".part");
    try (Export export = db.export("customers | select id, name");
            BufferedWriter file = Files.newBufferedWriter(part)) {
        // An error here means that rows are missing. Then customers.txt does not change.
        for (var row = export.next(); row.isPresent(); row = export.next()) {
            file.write(row.get().get(0) + "\t" + row.get().get(1) + "\n");
        }
    }
    // Only here, all rows are in the file.
    Files.move(part, Path.of("customers.txt"), StandardCopyOption.REPLACE_EXISTING);
    System.out.print("customers.txt is complete\n");
}
```

**The rows are complete only when `next()` returns an empty value.** When you save them, wait for this end before you use
them. The example writes to a temporary file and gives it the right name at the end. A connection that breaks, a missing
row and an error of the server are an error of `next()`.

- `columns()` and `types()` are there before the first row. A row has the values of a row of `query`.
- The rows can be read one time. After the end, another call of `next()` is an error.
- Close each export, as the example does with `try`. After an early end, the client closes the connection.
- One thread at a time can use an export.
- An export takes at most 11 minutes, with the work of your program between two rows. `timeout` does not change this. The
  server ends an export when the program takes no row for 30 s.
- A token can have one export at a time. A second one waits 10 s, and then the error is `HonkException.Busy`.
- The client refuses `maxRows` in the query. Use `take` in its text.
- The client repeats an export only before the first line of the answer. Later rows can be from another moment.

## Load

`load` saves many inserts, updates and deletes in one transaction: all of them, or none. This needs a token with the
role `write`. Labels and new collections in a load are a draft.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    // Warning: this adds an order. Try it with the demo shop.
    try {
        var saved = db.load(List.of(
                Change.insert("orders", Map.of("customer", 1, "status", "open")).ref("first"),
                Change.insert("items", Map.of("order", new Ref("first"), "product", 1, "quantity", 3))),
                new LoadOptions().reason("import"));
        System.out.print(saved.inserted() + " " + saved.refs().isPresent() + "\n");
    } catch (HonkException.UnknownOutcome e) {
        System.err.println("The load can be saved or not. Look before you send it again.");
    }
}
```

- `ref("first")` gives a label to the new record of an insert. `new Ref("first")` as a value links to this record. The
  insert with the label must come first.
- `saved.refs()` has the id of each label. A label without an id has a record that the token cannot read.
- **When `refs()` is empty, the load is saved. Do not send it again.** This happens when the server repeats the answer to
  a load with a key. Then find the ids with a query, through a field that has a different value for each record.
- `create` makes a new collection in the same transaction. It takes the members of the operation `create_collection`. The
  client refuses an empty definition.
- `dryRunLoad` checks the load and saves nothing.
- `position()` of an error is the number of a line. The first change is in line 2.
- A load has the time of a file. `loadBytes()` of `info` is the most bytes that this server takes, and `requestBytes()`
  the same for the other calls.
- What [When the answer is lost](#when-the-answer-is-lost) says about a write is also true for a load.

## Files

**This example works only one time with each database**, because it makes the collection `documents` first. It needs a
token with the role `write`. It saves a record with a file, reads the file again and writes it to `bill.txt`, which must
not exist.

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    // This makes the collection documents, so it works one time with a database.
    var fields = List.of(Map.of("name", "title", "type", "string"), Map.of("name", "scan", "type", "file"));
    Change documents = Change.operation("create_collection",
            Map.of("collection", "documents", "fields", fields));
    NewFile scan = new NewFile("march.txt", "", "24.50 EUR\n".getBytes(StandardCharsets.UTF_8));
    Change bill = Change.insert("documents", Map.of("title", "Bill of March", "scan", scan));
    long id = db.write(List.of(documents, bill)).insertedIds().get(0).orElseThrow();
    StoredFile file = db.downloadFile(new FilePlace("documents", id, "scan"));
    // CREATE_NEW does not replace a file that exists.
    Files.write(Path.of("bill.txt"), file.content(), StandardOpenOption.CREATE_NEW);
}
```

`downloadFile` returns the bytes and saves nothing. The name in the answer comes from the person who saved the file, so
do not use it as a path.

`uploadFile` saves a file in a record that exists. It refuses a name that could be a path, and a name with invisible
characters. The name goes into a header and not into the address, because a proxy can write addresses to its log.

### Replace only the file that you read

Without a comparison, `uploadFile` replaces each file that is there. With `ExpectedFile.hash`, it replaces only the file
with this hash. This example needs the record of the example before it:

```java
try (Client db = new Client("http://127.0.0.1:7600", System.getenv("HONK_TOKEN"))) {
    FilePlace place = new FilePlace("documents", 1, "scan");
    var read = db.downloadFile(place);
    String paid = new String(read.content(), StandardCharsets.UTF_8) + "paid\n";
    NewFile file = new NewFile("march.txt", "", paid.getBytes(StandardCharsets.UTF_8));
    db.uploadFile(place, file, ExpectedFile.hash(read.sha256().orElseThrow()));
} catch (HonkException.RecordChanged e) {
    System.err.println("Another client changed the file. Read it again.");
    System.exit(1);
}
```

- `ExpectedFile.noFile()` is for a field without a file. When a file is there, the server saves nothing.
- When another file is there, the error is `RecordChanged`, and nothing was saved.
- After `UnknownOutcome`, the file can be saved or not. The client never sends an upload again. Download the file and
  compare its hash.
- The hash is the SHA-256 of the content, as 64 characters. A `FileInfo` in the result of a query has it too. The
  comparison looks only at the content, and not at the name or the type of the file.
- `sha256()` is empty when the server does not tell it. `ExpectedFile.hash` refuses `null` and each text of another form.
- An earlier server does not know the comparison. It refuses the upload with `Request` and saves nothing.
- **Keep a hash as private as the file.** A person who has the hash can check a guess of the content, such as each amount
  in a short bill. The client sends it in a header and not in the address, and shows it in no error.

`downloadFile` compares the content with the hash that the server sends. When they are different, it returns no file, and
the error is `Protocol` with the code `file_hash_mismatch`.

To remove a file only if it is the one that you read, use `expecting` with the hash:

```text
Change.update("documents", 1, Collections.singletonMap("scan", null)).expecting(Map.of("scan", hash))
```

## Errors

Each error is a `HonkException`, which no method must declare. Its class tells what a program can do:

| Class | Meaning |
| --- | --- |
| `Config` | the address, the token or an option is not valid. Nothing was sent |
| `Request` | the client or the server refused the input. Nothing was saved |
| `RolesCanUse` | roles of the database would see or write a new field, see [Add a field](#add-a-field). Nothing was saved. This class is a subclass of `Request` |
| `NoteExists` | the topic of a note has another text, see [Save a note](#save-a-note). Nothing was saved. This class is a subclass of `Request` |
| `RecordChanged` | a record does not have the values or the file that the write expects. Nothing was saved |
| `Auth` | the token is not valid, or its role does not permit the call |
| `Connection` | there is no connection, or it broke. A write was not sent |
| `Timeout` | there was no answer in time, or the thread was interrupted. No write was saved |
| `Busy` | the server has no place for the call now. Nothing was saved |
| `Server` | the server failed. After a write, this is only a full disk, and nothing was saved |
| `Protocol` | the answer is not one of this API, or it is too large |
| `UnknownOutcome` | a write was sent, and there is no clear answer. **It can be saved** |
| `SavedAnswerUnavailable` | the write is saved, but the server cannot show its answer. Do not send it again, see [Repeat a write safely](#repeat-a-write-safely) |

- `code()` is the reason for programs, such as `not_unique`. Four codes come only from the client. `repeated_name` is
  for an answer with an object that has a name two times, because two programs can read it in two ways.
  `answer_too_large` is for an answer over a [limit](#limits) of this client. `request_check_failed` is for an answer
  that has no proof that it is for this request, see [Connection](#connection). `file_hash_mismatch` is for a download
  whose content does not have the hash that the server sent.
- `requestId()` finds the call in the log of the server.
- `position()` is the number of the change, or of the line in a [load](#load). `start()` and `end()` mark the wrong part of the query.
- The text of an error has no value, no token and no address.
- `serverMessage()` and `serverHint()` return the text of the server. It can have names of collections, fields and
  choices, and names from your request. Do not log it, and do not show it to other people.

After a write, only an answer of the server itself with a code that this version knows tells that nothing was saved.
Each other answer, such as a `503` of a proxy, is `UnknownOutcome`.

A later server can send a code that this version does not know. For a read, the class then comes from the status. After
a write, a code that this version does not know gives `UnknownOutcome` with every status. The write can be saved, so
look at the data before you send it again. `code()` has the code.

`toString` of each type of this client shows only a summary, also inside a record of your own. The lists and maps that
you take out of a result, such as `rows()`, print their values. A library that writes the parts of an object as JSON or
reads them by reflection shows the values too.

## Connection

- `http://` works only for this computer: `127.0.0.1` or `[::1]`. For each other server, use `https://`.
- The client connects to `localhost` as `127.0.0.1`, never `::1`.
- Use plain `http` only on the same computer, and start the server before the client. On a computer that other people
  use, don't leave a client running while the server is stopped.
- The client always checks the certificate, and no option turns this off. For a certificate of your own authority, give
  the certificate of the authority to `rootCertificates` of `Client.builder`. The client then trusts only this one, and
  not those of the JVM.
- The certificate needs a list of names (`subjectAltName`) with the name or the address of the server. The client
  refuses a certificate that has only a common name.
- **Do not set `-Djavax.net.debug` on a computer with real data.** With this option, Java can print what goes through
  TLS, and that has the token and the values.
- It follows no redirect. It uses no proxy, also when a setting of the JVM such as `https.proxyHost` names one.
- Many threads can share one `Client`. Make one for the life of the program, and close it at the end.
- An interruption of a thread stops its call, and the thread stays interrupted.

Each request has a new random value in the header `Honk-Request-Check`, and the server sends it back. The client
refuses an answer without this value, because it can belong to another request. It repeats a read one time on a new
connection. HonkDB 0.2.0 and later versions send the value. The client does not work with a server that does not. The
value does not show who the server is. The certificate of `https` does that.

The client uses a connection again. With `reuseConnections(false)` of `Client.builder`, each request gets a new
connection. This is slower.

`health` tells if the server runs, and `ready` if it can answer queries. They do not send the token.

## Limits

| Limit | Value |
| --- | --- |
| Time for a connection, and again for its TLS handshake | 5 s, or `connectTimeout` |
| Time for a call with its repetitions, and for all runs of `edit` | 40 s, or `timeout` |
| Time for a call with a file, and for a load | 150 s, or `timeout` |
| Time for an export | 11 minutes |
| Runs of the function of `edit` | 5 |
| Connections | 64 |
| Size of a request | 4 MiB, or 1 MiB on a server with less than 512 MiB of memory |
| Records that one write reads and writes, counted by the server | 128 MiB |
| Time in which the server starts the changes of one write | 30 s |
| Size of a file | 25 MiB |
| Size of a load | 256 MiB, or `loadBytes()` of `info` |
| Size of one row of an export | 9 MiB |
| Size of an answer | 17 MiB |
| Rows, columns and values in the answer to a query | 100,000, 10,000 and 4,000,000 |
| Field values in the answer to a history, a write or a `dryRun`, with the types of the fields | 1,000,000 |
| Entries of a history, notes and steps of a `recall`, and records of one change or a `dryRun` | 10,000 |
| Names in one object of an answer, but not in a `json` value or the labels of a load | 10,000 |
| Parameters of a query | 1,000 |
| Values in the list of a parameter | 10,000 |
| Lists and objects inside of each other, in a request | 64 levels |
| Lists and objects inside of each other, in an answer | 131 levels |

The server can send an answer that is over a limit of the client. The client then returns no part of it, and the error
is `HonkException.Protocol` with the code `answer_too_large`. Ask for fewer rows, fields or entries. After a write,
the error is `HonkException.UnknownOutcome` with the same code, and the changes can be saved.

When a write needs more than 128 MiB or 30 s, the server saves nothing. The error is `HonkException.Request` with
the code `write_too_large`. Send fewer changes in one call. A record counts each time that a change reads or writes it,
also for `expected`, a trigger, a role and the history.

The client repeats a read at most two times: after a broken connection, and after the status 429 or 503 when the answer
has the header `Retry-After`. It waits for the time in this header, at most 10 s, and never longer than the time of the
call. The reads are `info`, `schema`, `describe`, `query`, `history`, `recall`, `downloadFile`, `health` and `ready`. A busy
server is an answer for `ready`, so this call does not wait for it. It also
repeats an [export](#export) that has not started. The client repeats no upload, no backup, no `remember`, no `dryRun` and
no `dryRunLoad`, and a write only
with [`writeKeys(true)`](#repeat-a-write-safely). `edit` makes a new write after it has read the record again, and only
when the server told that the earlier one saved nothing.

## Tests

```bash
scripts/check.sh "$JAVA_HOME" /path/to/honk
```

The first argument is the folder of a JDK, and the second is the program `honk`. The script downloads nothing. It
compiles the client, runs all tests, and fails when a test did not run.

The examples come from [src/example/java](../src/example/java). A test runs them against a server with the demo
shop, and another one compares them with this page.
