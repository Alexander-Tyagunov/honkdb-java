#!/bin/bash
# Compiles the client and runs its tests. It downloads nothing and leaves no files.
# Usage: scripts/check.sh JDK_HOME [LOBSTER_PROGRAM [NAME_OF_A_TEST ...]]
set -euo pipefail

jdk=${1:?give the folder of a JDK}
server=${2:-}
shift
[ $# -eq 0 ] || shift

cd "$(dirname "$0")/.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

# Tests must not see the tokens and settings of the person who runs them.
run() {
    env -i PATH=/usr/bin:/bin HOME="$out" TMPDIR="$out" LOBSTER_BIN="$server" "$@"
}

compile() {
    run "$jdk/bin/javac" --release 17 -encoding UTF-8 -proc:none -Xlint:all -Werror "$@"
}

find src/main -name '*.java' > "$out/main.txt"
find src/test src/example -name '*.java' > "$out/test.txt"
compile -Xdoclint:all,-missing -d "$out/main" "@$out/main.txt"
compile -cp "$out/main" -d "$out/test" "@$out/test.txt"
mkdir "$out/tmp"
run "$jdk/bin/java" -Xmx384m -ea -Djava.io.tmpdir="$out/tmp" -cp "$out/main:$out/test" \
    io.github.alexandertyagunov.lobsterdb.Tests "$@"
