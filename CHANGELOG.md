# Changelog

## 0.1.0

The first version of the client, for HonkDB 0.2.0 or later and version 1 of its API:

- Queries with parameters, writes, a test run of a write, the history, files, a backup and the description of the
  database.
- Connections with `https`, and with `http` only on the same computer.
- An error for each result that is not clear, and no repeated write by default.
- An answer over a limit of the client has the code `answer_too_large`, and the error tells the limit.
- No write, file or backup is sent after the time limit of its call, also when the computer was asleep in between.
- `writeKeys(true)` of `Client.builder`: the client can send a write again after a lost answer, and the server saves it
  only one time. `replayed` tells that the answer is a repeated one. HonkDB 0.1.0 cannot open the database after the
  first write with a key.
- `insertedIds` of a write has an `OptionalLong` for each new record. It is empty when a repeated answer does not tell
  the id.
- An id must be from 1 to 9223372036854775807 and without a zero or a sign in front, in a request and in an answer.
- A certificate of the server needs a list of names. A common name is not sufficient.
- The client looks at a waiting connection before each request, and opens a new one when the server has closed it.
- An answer can have 131 levels of lists and objects.
- A number in a `json` value can have 1,000 digits, with those of its exponent, and an exponent from -400 to 400. The
  client keeps its text.
- A call from a thread with an almost full stack ends with a `StackOverflowError` before it sends anything. Later calls
  work as usual.
- `edit` changes a record without a lost change when several clients write. `Change.expecting` gives a write the old
  values, and `HonkException.RecordChanged` tells that they are different now. An `expected`
  without a value is an error, also in a `Change.operation`.
- `Change.addFields`: new fields for a collection that has records. A dry run tells which roles of the database would get
  them. Without the decision of a person in `rolesCanUse`, the error is `HonkException.RolesCanUse`.
  `addedFields` and `secondLinks` of a write and a dry run are empty when the answer does not have the new fields.
- `Change.renameField` and `Change.renameCollection`. A dry run tells which rules, links and roles change. An old name
  stays reserved: only `reuseNames` with a token that has the role `admin` uses it again. HonkDB 0.2.0 without this
  part and earlier versions cannot open the database after the first rename.
- `remember`, `recall` and `forget`: notes that agents and people save for each other. `Change.remember` and
  `Change.forget` go into a `write` together with other changes. `HonkException.NoteExists` tells that the topic has
  another text. `links` names other notes, and `vector` compares meanings from a model of the program. A note is sent
  one time, also with keys. HonkDB 0.2.0 without this part and earlier versions cannot open the database after the
  memory is made.
- `tryPattern`: the server explains a pattern and tries it on texts and on a field. It is a draft.
- `schema`: the collections, fields and rules that the token can see.
- `export`: all rows of a query, one after the other. An export that is not complete ends with an error. It is a draft.
- `load` and `dryRunLoad`: many changes in one transaction. A `Ref` links to a record that is new in the same load, and
  `create` makes a new collection. Labels and new collections are a draft.
- `requestBytes` and `loadBytes` of `info`: the most bytes that the server takes.
- `HonkException.SavedAnswerUnavailable`: the write is saved, and the server cannot show its answer again.
- `schemaKept` after an `undo`, `note` after erased data, and `renamed` in an entry of the history.
- `uploadFile` with an `ExpectedFile` replaces only the file that the program read.
- `sha256` of a file in a result and in a download. A download with another content is an error with the code
  `file_hash_mismatch`.
- `info`: the version of the server, the changes of the schema that it can do, and if it has a memory.
- `other` of a write and a dry run has the members of the answer that this version does not read.
- After a write, a code that this version does not know gives `UnknownOutcome` with every status.
- A dry run without a readable answer is `UnknownOutcome`.
- The client knows the codes `already_used`, `role_in_use` and `wrong_signature` of HonkDB. A write with one of them
  saved nothing.
- `content` reads the content of a website, which is a draft in HonkDB. `write` and `dryRun` take its operations, and
  their results have `content()`. Before, the client refused the `expected` of `publish`, `go_back` and `set_type`.
- The client knows the operations `set_settings` and `delete_settings` for the content of a website, and the codes
  `no_content` and `content_exists`. Before, it refused the `expected` of `delete_type`.
- A note can be about one record, with `about` and `record`, and name its proof in `cites`. `RecallRequest` takes
  `record`, `ids` and `steps`, and `steps()` of the answer tells how it came to each note.
