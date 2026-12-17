#!/usr/bin/env bash
# Pobiera źródła llama.cpp w wersji, z którą zgodny jest kod JNI w tej aplikacji.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/cpp/llama.cpp"
TAG="${LLAMA_CPP_TAG:-b13412}"
REPO="https://github.com/ggml-org/llama.cpp.git"

if [ -f "$DEST/CMakeLists.txt" ]; then
  echo "llama.cpp jest już obecny w: $DEST"
  exit 0
fi

if ! command -v git >/dev/null 2>&1; then
  echo "Błąd: git nie jest zainstalowany." >&2
  exit 1
fi

echo "Klonuję llama.cpp (tag $TAG) do $DEST ..."
mkdir -p "$(dirname "$DEST")"
git clone --depth 1 --branch "$TAG" "$REPO" "$DEST"
echo "Gotowe. Możesz teraz zbudować projekt w Android Studio lub przez ./gradlew assembleDebug"
