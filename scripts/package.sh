#!/bin/bash
# Builds the files for Maven Central and checks what is in them. It downloads and publishes nothing.
# Usage: scripts/package.sh JDK_HOME FOLDER
set -euo pipefail

jdk=${1:?give the folder of a JDK}
mkdir -p "${2:?give a folder for the files}"
out=$(cd "$2" && pwd)
cd "$(dirname "$0")/.."

version=$(sed -n 's#^    <version>\(.*\)</version>$#\1#p' pom.xml)
name=honkdb-$version
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# With one time for all files, two builds of a commit are the same.
date=$(TZ=UTC git log -1 --date=format-local:%Y-%m-%dT%H:%M:%SZ --format=%cd)
mkdir "$work/classes" "$work/sources" "$work/doc"

find src/main/java -name '*.java' | sort > "$work/files"
"$jdk/bin/javac" --release 17 -encoding UTF-8 -proc:none -Xlint:all -Werror -d "$work/classes" "@$work/files"
"$jdk/bin/javadoc" -quiet --release 17 -encoding UTF-8 -Xdoclint:all,-missing -notimestamp -d "$work/doc" "@$work/files"
cp -R src/main/java/. "$work/sources"
printf 'Implementation-Title: HonkDB for Java\nImplementation-Version: %s\n' "$version" > "$work/manifest"
for part in classes sources doc; do
    mkdir "$work/$part/META-INF"
    cp LICENSE "$work/$part/META-INF/LICENSE"
done
jar() {
    "$jdk/bin/jar" --create --file "$out/$1" --date="$date" --manifest "$work/manifest" -C "$work/$2" .
}
jar "$name.jar" classes
jar "$name-sources.jar" sources
jar "$name-javadoc.jar" doc
cp pom.xml "$out/$name.pom"

# The program has only the classes of this client.
others=$("$jdk/bin/jar" --list --file "$out/$name.jar" |
    grep -vE '/$|^com/honkdb/[A-Za-z0-9$]+\.class$|^module-info\.class$|^META-INF/(LICENSE|MANIFEST\.MF)$' || true)
[ -z "$others" ] || { echo "other files: $others" >&2; exit 1; }
# The sources are the files of the commit, and nothing else that lies in the folder.
git ls-files src/main/java | sed 's#^src/main/java/##' | sort > "$work/expected"
"$jdk/bin/jar" --list --file "$out/$name-sources.jar" |
    grep -vE '/$|^META-INF/(LICENSE|MANIFEST\.MF)$' | sort > "$work/found"
diff "$work/expected" "$work/found"
for text in 'hnk''_[A-Za-z0-9]{16}' 'PRIVATE ''KEY-----' '/Use''rs/' '/ho''me/'; do
    if grep -rnE -- "$text" "$work" "$out/$name.pom"; then
        echo "remove the lines above" >&2
        exit 1
    fi
done
echo "$name: the program, the sources and the documents"
