# Compatibility

| | Version |
| --- | --- |
| LobsterDB in the tests | 0.2.0, not released, commit `ee6c5cc0e9d56a5d81ddc4c42de4628958a6f6ae848610cf1bf7281753acd209` |
| [Cases of LobsterDB for each client](conformance/cases/README.md) | 1.12, from the same commit |
| Version of the API | 1 |
| Java | 17.0.21, 21.0.13, 25.0.5, 27.0.1 |
| System | macOS on Apple silicon |

Use LobsterDB 0.2.0 or later. It sends back the header `Lobster-Request-Check`, and the client refuses each answer
without it. Some builds with the number 0.1.0 do this too, but they do not read each `float` exactly.

Some builds with the number 0.2.0 do not have these parts yet:

| Part | With an earlier build |
| --- | --- |
| `Change.addFields` | the server refuses it with `Request`. `info` tells if the server can do it |
| `Change.renameField`, `Change.renameCollection` and `reuseNames` | the server refuses them with `Request`. `info` tells if the server can rename |
| `ExpectedFile` in `uploadFile` | the server refuses the upload with `Request`, and saves nothing |
| `remember`, `recall` and `forget` | the server refuses them with `Request`, and saves nothing. `info` tells if the server has a memory |
| `tryPattern` | the server refuses it with `Request` |
| Labels and a new collection in a `load` | the server refuses them with `Request`, and saves nothing |
| `sha256()` of a file | it is empty, and a download is not compared |

With `writeKeys(true)`, the client writes keys into the database when the server supports them. After the first one,
LobsterDB 0.1.0 cannot open the database. The option is off by default.

After the first rename in a database, only a LobsterDB that can rename opens it. This is so with each client.

After the memory is made, with `create_memory` or the first note of a token with the role `admin`, only a LobsterDB with
this part opens the database. This is so with each client.

## Not tested

- Linux and Windows.
- An installation with Maven or Gradle, because there is no release.
- A database or an answer over the internet. The tests use servers on the same computer.
- The list of known vulnerabilities. No tool compared it with this code yet.
