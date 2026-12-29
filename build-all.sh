#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

VERSIONS=("1.21.11" "26.1.2" "26.2" "26.3" "26.4.1")
GRADLE_ARGS=("--no-daemon")
if [[ -n "${GRADLE_INIT:-}" ]]; then
  GRADLE_ARGS+=("-I" "$GRADLE_INIT")
fi

mkdir -p "$ROOT/dist"

echo "==> Running shared protocol unit tests..."
./gradlew "${GRADLE_ARGS[@]}" :protocol:test

for mc in "${VERSIONS[@]}"; do
  echo "==> Building RelayLink for Minecraft ${mc}..."
  ./gradlew "${GRADLE_ARGS[@]}" -Pmc="$mc" copyDist
done

echo ""
echo "==> Done! All release JARs collected in dist/:"
ls -lh "$ROOT/dist/"
