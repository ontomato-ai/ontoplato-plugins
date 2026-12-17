#!/usr/bin/env bash
# Assemble the complete dual-arch (Linux amd64 + arm64) OpenCode execution engine adapter payload.
#
# Usage:
#   bash engines/opencode/assemble.sh [--expected-version <version>] <destination-payload-dir>
#
# Optional environment variables:
#   EXPECTED_VERSION         Expected package version; every entry in sources.lock must match.
#   OPENCODE_CACHE_DIR       Directory containing pre-downloaded verified tarballs
#                            (matched by archive filename or SHA-256 digest).
#   GITHUB_DOWNLOAD_PROXIES  Space-separated URL prefixes tried before GitHub itself.

set -euo pipefail

export COPYFILE_DISABLE=1

EXPECTED_VERSION_ARG="${EXPECTED_VERSION:-}"
DEST_DIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --expected-version)
      EXPECTED_VERSION_ARG="${2:?--expected-version requires a version}"
      shift 2
      ;;
    --expected-version=*)
      EXPECTED_VERSION_ARG="${1#--expected-version=}"
      shift
      ;;
    -*)
      echo "[error] Unknown option: $1" >&2
      exit 1
      ;;
    *)
      if [[ -n "$DEST_DIR" ]]; then
        echo "Usage: bash engines/opencode/assemble.sh [--expected-version <version>] <destination-payload-dir>" >&2
        exit 1
      fi
      DEST_DIR="$1"
      shift
      ;;
  esac
done

if [[ -z "$DEST_DIR" ]]; then
  echo "Usage: bash engines/opencode/assemble.sh [--expected-version <version>] <destination-payload-dir>" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PAYLOAD_SRC="$SCRIPT_DIR/payload"
SOURCES_LOCK="$SCRIPT_DIR/sources.lock"

validate_sources_lock() {
  local seen_amd64=0
  local seen_arm64=0
  local lock_version=""
  while read -r arch version sha url extra; do
    [[ -z "${arch:-}" || "${arch#\#}" != "$arch" ]] && continue
    if [[ -z "${version:-}" || -z "${sha:-}" || -z "${url:-}" || -n "${extra:-}" ]]; then
      echo "[error] Malformed line in $SOURCES_LOCK for architecture '${arch}'" >&2
      exit 1
    fi
    if [[ "$arch" != "amd64" && "$arch" != "arm64" ]]; then
      echo "[error] Unsupported architecture in $SOURCES_LOCK: $arch" >&2
      exit 1
    fi
    if [[ -n "$EXPECTED_VERSION_ARG" && "$version" != "$EXPECTED_VERSION_ARG" ]]; then
      echo "[error] Version mismatch in $SOURCES_LOCK for ${arch}: found ${version}, expected ${EXPECTED_VERSION_ARG}" >&2
      exit 1
    fi
    if [[ -n "$lock_version" && "$version" != "$lock_version" ]]; then
      echo "[error] Inconsistent versions in $SOURCES_LOCK: ${lock_version} vs ${version}" >&2
      exit 1
    fi
    lock_version="$version"
    if [[ "$arch" == "amd64" ]]; then
      seen_amd64=$((seen_amd64 + 1))
    else
      seen_arm64=$((seen_arm64 + 1))
    fi
  done < "$SOURCES_LOCK"

  if [[ "$seen_amd64" -ne 1 || "$seen_arm64" -ne 1 ]]; then
    echo "[error] Expected exactly one amd64 and one arm64 entry in $SOURCES_LOCK (found amd64=${seen_amd64}, arm64=${seen_arm64})" >&2
    exit 1
  fi
}

validate_sources_lock

if [[ -e "$DEST_DIR" ]]; then
  if [[ ! -d "$DEST_DIR" ]]; then
    echo "[error] Destination exists and is not a directory: $DEST_DIR" >&2
    exit 1
  fi
  if [[ -n "$(ls -A "$DEST_DIR" 2>/dev/null)" ]]; then
    echo "[error] Destination directory must be empty: $DEST_DIR" >&2
    exit 1
  fi
fi

WORK_DIR="$(mktemp -d)"
cleanup() {
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

compute_sha256() {
  local file="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$file" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$file" | awk '{print $1}'
  else
    echo "[error] Neither sha256sum nor shasum is available" >&2
    exit 1
  fi
}

verify_sha256() {
  local file="$1"
  local expected="$2"
  local actual
  actual="$(compute_sha256 "$file")"
  [[ "$actual" == "$expected" ]]
}

verify_elf_binary() {
  local file="$1"
  local expected_arch="$2"
  if [[ ! -f "$file" || -L "$file" || ! -x "$file" || ! -s "$file" ]]; then
    echo "[error] Extracted binary is missing, empty, symlinked, or not executable: $file" >&2
    exit 1
  fi
  # Verify ELF header magic (7f 45 4c 46) and e_machine (0x3e=amd64, 0xb7=arm64) without executing foreign ELF.
  node -e '
    const fs = require("node:fs");
    const [filePath, arch] = process.argv.slice(1);
    const fd = fs.openSync(filePath, "r");
    const header = Buffer.alloc(20);
    const bytesRead = fs.readSync(fd, header, 0, 20, 0);
    fs.closeSync(fd);
    if (bytesRead < 20 || header[0] !== 0x7f || header[1] !== 0x45 || header[2] !== 0x4c || header[3] !== 0x46) {
      throw new Error(`Not an ELF executable: ${filePath}`);
    }
    const machine = header.readUInt16LE(18);
    const expectedMachine = arch === "amd64" ? 0x3e : arch === "arm64" ? 0xb7 : -1;
    if (machine !== expectedMachine) {
      throw new Error(`ELF e_machine mismatch for ${arch} in ${filePath}: got 0x${machine.toString(16)}, expected 0x${expectedMachine.toString(16)}`);
    }
  ' "$file" "$expected_arch"
}

fetch_archive() {
  local url="$1"
  local sha="$2"
  local output="$3"
  local archive_name
  archive_name="$(basename "$url")"

  if [[ -n "${OPENCODE_CACHE_DIR:-}" ]]; then
    local candidate
    for candidate in "$OPENCODE_CACHE_DIR/$archive_name" "$OPENCODE_CACHE_DIR/$sha"; do
      if [[ -f "$candidate" ]]; then
        if verify_sha256 "$candidate" "$sha"; then
          echo "Using verified cached archive: $candidate"
          cp "$candidate" "$output"
          return 0
        fi
        echo "[warn] Cached archive failed SHA-256 check, ignoring: $candidate" >&2
      fi
    done
  fi

  local prefix
  for prefix in ${GITHUB_DOWNLOAD_PROXIES:-} ""; do
    local source="${prefix}${url}"
    echo "Downloading ${source}"
    if curl --fail --silent --show-error --location --http1.1 \
        --retry 3 --retry-delay 2 \
        --connect-timeout 30 --speed-limit 102400 --speed-time 60 --max-time 1800 \
        --output "$output" "$source"; then
      if verify_sha256 "$output" "$sha"; then
        return 0
      fi
      echo "[warn] Downloaded archive SHA-256 mismatch from ${source}" >&2
    else
      echo "[warn] Download failed from ${source}" >&2
    fi
    rm -f "$output"
  done

  echo "[error] Failed to download and verify ${url} (expected sha256=${sha})" >&2
  exit 1
}

copy_payload_tree() {
  local src="$1"
  local dst="$2"
  mkdir -p "$dst"
  chmod 755 "$dst"
  (
    cd "$src"
    while IFS= read -r rel; do
      [[ -z "$rel" ]] && continue
      rel="${rel#./}"
      local base
      base="$(basename "$rel")"
      if [[ "$base" == ".DS_Store" || "$base" == ._* || "$rel" == *"/._"* || "$rel" == "__MACOSX"* ]]; then
        continue
      fi
      if [[ -L "$src/$rel" ]]; then
        echo "[error] Symlink is not allowed in payload source: $rel" >&2
        exit 1
      fi
      if [[ -d "$src/$rel" ]]; then
        mkdir -p "$dst/$rel"
        chmod 755 "$dst/$rel"
      elif [[ -f "$src/$rel" ]]; then
        mkdir -p "$(dirname "$dst/$rel")"
        cp "$src/$rel" "$dst/$rel"
        chmod 644 "$dst/$rel"
      fi
    done < <(find . -mindepth 1 | sort)
  )
}

STAGE_DIR="$WORK_DIR/payload"
copy_payload_tree "$PAYLOAD_SRC" "$STAGE_DIR"
cp "$SOURCES_LOCK" "$STAGE_DIR/sources.lock"
chmod 644 "$STAGE_DIR/sources.lock"

assembled_arches=()
while read -r arch version sha url; do
  [[ -z "${arch:-}" || "${arch#\#}" != "$arch" ]] && continue
  if [[ "$arch" != "amd64" && "$arch" != "arm64" ]]; then
    echo "[error] Unsupported architecture in sources.lock: $arch" >&2
    exit 1
  fi
  archive_path="$WORK_DIR/opencode-${arch}.tar.gz"
  fetch_archive "$url" "$sha" "$archive_path"

  bin_dir="$STAGE_DIR/bin/linux-${arch}"
  mkdir -p "$bin_dir"
  chmod 755 "$STAGE_DIR/bin" "$bin_dir"
  tar -xzf "$archive_path" -C "$bin_dir" opencode
  chmod 755 "$bin_dir/opencode"
  verify_elf_binary "$bin_dir/opencode" "$arch"
  rm -f "$archive_path"
  assembled_arches+=("$arch")
done < "$SOURCES_LOCK"

if [[ ${#assembled_arches[@]} -lt 2 ]]; then
  echo "[error] Expected both amd64 and arm64 entries in $SOURCES_LOCK" >&2
  exit 1
fi

for required_arch in amd64 arm64; do
  if [[ ! -x "$STAGE_DIR/bin/linux-${required_arch}/opencode" ]]; then
    echo "[error] Missing assembled binary for $required_arch" >&2
    exit 1
  fi
done

for required_file in \
  adapter.json \
  index.mjs \
  transport.mjs \
  events.mjs \
  items.mjs \
  validate.mjs \
  launch.mjs \
  bridge-plugin/package.json \
  bridge-plugin/index.mjs \
  bridge-plugin/native-tools.json \
  THIRD-PARTY-NOTICES.txt \
  UPSTREAM-LICENSE \
  UPSTREAM-BUN-LICENSE \
  sources.lock; do
  if [[ ! -f "$STAGE_DIR/$required_file" ]]; then
    echo "[error] Missing required payload file: $required_file" >&2
    exit 1
  fi
done

mkdir -p "$(dirname "$DEST_DIR")"
if [[ -d "$DEST_DIR" ]]; then
  rmdir "$DEST_DIR"
fi
mv "$STAGE_DIR" "$DEST_DIR"
echo "Assembled dual-arch OpenCode adapter payload at $DEST_DIR (architectures: ${assembled_arches[*]})"
