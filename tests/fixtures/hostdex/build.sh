#!/usr/bin/env bash
# Rebuilds classes.dex from Fixture.java (javac --release 8, then d8 --min-api 26).
#
#   JDK_HOME=<JDK 21> BUILD_TOOLS=<Android SDK>/build-tools/37.0.0 bash build.sh
#
# AtmosChecks.testHostDex reads the result; the shape it has to keep is documented in
# Fixture.java. Works from any working directory, under Git Bash on Windows as well.
set -e
here="$(cd "$(dirname "$0")" && pwd)"
: "${JDK_HOME:?set JDK_HOME to a JDK 21 directory}"
: "${BUILD_TOOLS:?set BUILD_TOOLS to an Android build-tools directory}"
exe=""
case "$(uname -s)" in MINGW* | MSYS* | CYGWIN*) exe=".exe" ;; esac
native() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
out="$(native "$work")"
"$JDK_HOME/bin/javac$exe" --release 8 -Xlint:-options -d "$out" "$(native "$here/Fixture.java")"
"$JDK_HOME/bin/java$exe" -cp "$(native "$BUILD_TOOLS/lib/d8.jar")" com.android.tools.r8.D8 \
  --min-api 26 --output "$out" "$out"/fixture/*.class
cp "$work/classes.dex" "$here/classes.dex"
echo "classes.dex: $(wc -c < "$here/classes.dex") bytes, $(sha256sum "$here/classes.dex" | cut -c1-16)…"
