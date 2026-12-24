#!/bin/bash
# Compiles the client and runs all checks. It downloads nothing and leaves no files.
# Usage: scripts/check.sh JDK_HOME LOBSTER_PROGRAM [NAME_OF_A_TEST ...]
# It ends with "FULL PASS" and the status 0 only when every test of the code ran and passed.
set -euo pipefail

jdk=${1:?give the folder of a JDK}
server=${2?give the program lobster}
shift 2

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

problems=()
find src/main -name '*.java' > "$out/main.txt"
find src/test src/example -name '*.java' > "$out/test.txt"
# The JDK has no formatter, so this looks only for tabs, spaces at the end and long lines.
if cat "$out/main.txt" "$out/test.txt" | xargs grep -nE $'\t|[ \t]$|^.{121}'; then
    problems+=("the format of these lines is wrong")
fi
compile -Xdoclint:all,-missing -d "$out/main" "@$out/main.txt"
compile -cp "$out/main" -d "$out/test" "@$out/test.txt"

# The tests also compare the list of the files and look for secrets and local paths in them.
mkdir "$out/tmp"
run "$jdk/bin/java" -Xmx384m -ea -Djava.io.tmpdir="$out/tmp" -cp "$out/main:$out/test" \
    io.github.alexandertyagunov.lobsterdb.Tests "$@" > "$out/tests.txt" 2>&1 || problems+=("a test failed")
cat "$out/tests.txt"

count() {
    grep -cE "$1" "$out/tests.txt" || true
}
found=$(cat src/test/java/io/github/alexandertyagunov/lobsterdb/*.java | grep -cE '^ +@Test$')
held=$(grep -c . held-tests.txt || true)
passed=$(count '^[A-Za-z]+\.[A-Za-z0-9_]+: ok, ')
failed=$(count '^[A-Za-z]+\.[A-Za-z0-9_]+: FAIL$')
skipped=$(count '^[A-Za-z]+\.[A-Za-z0-9_]+: SKIP, ')
grep -oE 'conformance cases: .*' "$out/tests.txt" || true
echo "held tests: $held found, 0 run"
echo "other tests: $((found - held)) found, $((passed + failed)) run, $passed passed, $failed failed, $skipped skipped"

[ $((passed + failed)) -eq $((found - held)) ] || problems+=("not every test ran")
[ "$held" -eq 0 ] || problems+=("held-tests.txt has names")

if [ ${#problems[@]} -gt 0 ]; then
    printf 'NOT A FULL PASS: %s\n' "${problems[@]}"
    exit 1
fi
echo "FULL PASS"
