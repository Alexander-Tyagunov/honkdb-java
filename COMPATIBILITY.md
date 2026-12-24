# Compatibility

| | Version |
| --- | --- |
| LobsterDB in the tests | 0.1.0, commit `53f76d83ab85d01c16a49db8d714403e9bb116c5e588160e3fbdf5682c4ffc3b` |
| [Cases of LobsterDB for each client](conformance/cases/README.md) | 1.1, from the same commit |
| Version of the API | 1 |
| Java | 17.0.21, 21.0.13, 25.0.5, 27.0.1 |
| System | macOS on Apple silicon |

The server must send back the header `Lobster-Request-Check`. An older server does not, and the client refuses its
answers. The number 0.1.0 does not show the difference, but `GET /v1/info` has `"request_check": true` in the right one.

## Not tested

- Linux and Windows.
- An installation with Maven or Gradle, because there is no release.
- A database or an answer over the internet. The tests use servers on the same computer.
- The list of known vulnerabilities. No tool compared it with this code yet.
