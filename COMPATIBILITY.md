# Compatibility

| | Version |
| --- | --- |
| HonkDB in the tests | 0.4.0, commit `ec893b5a69fcf466d960de53884f1b69bc78a46bb745b020e20ad9dc4eea8e97` |
| [Cases of HonkDB for each client](conformance/cases/README.md) | 1.29, from the commit `4332b492988cf1ffb2a193590e5095aea196536ab8b3c69ce7508ddfd84cd887` |
| Version of the API | 1 |
| Java | 21.0.13. Before the rename to HonkDB, also 17.0.21, 25.0.5 and 27.0.1 |
| System | Linux on x86-64. Before the rename to HonkDB, macOS on Apple silicon |

Use HonkDB 0.2.0 or later. It sends back the header `Honk-Request-Check`, and the client refuses each answer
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
HonkDB 0.1.0 cannot open the database. The option is off by default.

After the first rename in a database, only a HonkDB that can rename opens it. This is so with each client.

After the memory is made, with `create_memory` or the first note of a token with the role `admin`, only a HonkDB with
this part opens the database. This is so with each client.

## Not tested

- Windows.
- An installation with Maven or Gradle.
- A database or an answer over the internet. The tests use servers on the same computer.
- The list of known vulnerabilities. No tool compared it with this code yet.
