# LobsterDB for Java

A client for a [LobsterDB](https://github.com/Alexander-Tyagunov/LobsterDB) server.
It uses only the Java library, and needs Java 17 or later.

There is no release yet, and the names can change until then.

- [Guide](docs/guide.md): queries, values, writes, files, errors, connections and limits, with examples that a test runs.
- [COMPATIBILITY.md](COMPATIBILITY.md): the versions in the tests, and what is not tested.
- [SECURITY.md](SECURITY.md): how to report a problem.
- [CHANGELOG.md](CHANGELOG.md): what changed.

This runs all checks and downloads nothing:

```bash
scripts/check.sh "$JAVA_HOME" /path/to/lobster
```
