#!/usr/bin/env sh
# Small, checksum-verifying Gradle bootstrap. It keeps the project free of a
# locally generated wrapper JAR while retaining a pinned Gradle distribution.
set -eu
VERSION=8.13
SHA256=20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78
BASE="${GRADLE_USER_HOME:-${HOME}/.gradle}/motionwatch"
DIST="$BASE/gradle-$VERSION"
ZIP="$BASE/gradle-$VERSION-bin.zip"
if [ ! -x "$DIST/bin/gradle" ]; then
  mkdir -p "$BASE"
  if [ ! -f "$ZIP" ]; then
    command -v curl >/dev/null 2>&1 || { echo "curl is required to download Gradle." >&2; exit 1; }
    echo "Downloading the pinned Gradle $VERSION distribution..."
    curl --fail --location --retry 3 --output "$ZIP.part" "https://services.gradle.org/distributions/gradle-$VERSION-bin.zip"
    mv "$ZIP.part" "$ZIP"
  fi
  if command -v sha256sum >/dev/null 2>&1; then
    ACTUAL=$(sha256sum "$ZIP" | awk '{print $1}')
  elif command -v shasum >/dev/null 2>&1; then
    ACTUAL=$(shasum -a 256 "$ZIP" | awk '{print $1}')
  else
    echo "sha256sum or shasum is required to verify Gradle." >&2; exit 1
  fi
  if [ "$ACTUAL" != "$SHA256" ]; then
    echo "Gradle checksum mismatch. Expected $SHA256; received $ACTUAL." >&2
    rm -f "$ZIP"
    exit 1
  fi
  command -v unzip >/dev/null 2>&1 || { echo "unzip is required to install Gradle." >&2; exit 1; }
  unzip -q "$ZIP" -d "$BASE"
fi
exec "$DIST/bin/gradle" "$@"
