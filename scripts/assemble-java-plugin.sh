#!/usr/bin/env bash
# Assemble a single official Java data adapter or identity plugin payload
# for OntoPlato public market staging by reusing scripts/build-plugin.sh.
#
# Usage:
#   bash scripts/assemble-java-plugin.sh <dm|db2|oracle|ldap|wecom> \
#     [--expected-version <version>] [--expected-plugin-id <id>] \
#     [--example-config <path>] [--product-ref <ref>] [--product-dir <dir>] \
#     [--out <destination-payload-dir>] [<destination-payload-dir>]
#
# Optional environment variables (passed automatically by scripts/market.sh):
#   EXPECTED_VERSION           Expected module <version> in pom.xml (strictly verified).
#   EXPECTED_PACKAGE_ID        Expected market package ID (<publisher>:<kind>:<name>);
#                              <name> must match the resolved plugin ID.
#   ONTOPLATO_PRODUCT_DIR      Existing OntoPlato checkout to reuse (avoids extra fetches).
#   ONTOPLATO_CORE_STAMP_FILE  Per-run stamp file to avoid reinstalling data-engine-core.

set -euo pipefail

export COPYFILE_DISABLE=1

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
PRODUCT_REF_FILE="$REPO_ROOT/market/product-ref"

usage() {
  cat <<'EOF'
Usage:
  bash scripts/assemble-java-plugin.sh <dm|db2|oracle|ldap|wecom> [options] <destination-payload-dir>

Options:
  --out <dir>                 Destination payload directory (alternative to positional path)
  --expected-version <ver>    Verify module <version> in pom.xml matches <ver>
  --expected-plugin-id <id>   Verify resolved plugin ID matches <id>
  --example-config <path>     Custom identity-plugins.example.yaml path (identity plugins)
  --product-ref <ref>         OntoPlato ref to build against (default: market/product-ref)
  --product-dir <dir>         Existing OntoPlato checkout directory (overrides --product-ref)
  -h, --help                  Show this help message
EOF
}

TARGET=""
DEST_DIR=""
EXPECTED_VERSION_ARG="${EXPECTED_VERSION:-}"
EXPECTED_PLUGIN_ID_ARG=""
if [[ -n "${EXPECTED_PACKAGE_ID:-}" ]]; then
  EXPECTED_PLUGIN_ID_ARG="${EXPECTED_PACKAGE_ID##*:}"
fi
EXAMPLE_CONFIG_ARG=""
PRODUCT_REF_ARG=""
PRODUCT_DIR_ARG="${ONTOPLATO_PRODUCT_DIR:-}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out)
      DEST_DIR="${2:?--out requires a directory path}"
      shift 2
      ;;
    --out=*)
      DEST_DIR="${1#--out=}"
      shift
      ;;
    --expected-version)
      EXPECTED_VERSION_ARG="${2:?--expected-version requires a version}"
      shift 2
      ;;
    --expected-version=*)
      EXPECTED_VERSION_ARG="${1#--expected-version=}"
      shift
      ;;
    --expected-plugin-id)
      EXPECTED_PLUGIN_ID_ARG="${2:?--expected-plugin-id requires a plugin ID}"
      shift 2
      ;;
    --expected-plugin-id=*)
      EXPECTED_PLUGIN_ID_ARG="${1#--expected-plugin-id=}"
      shift
      ;;
    --example-config)
      EXAMPLE_CONFIG_ARG="${2:?--example-config requires a file path}"
      shift 2
      ;;
    --example-config=*)
      EXAMPLE_CONFIG_ARG="${1#--example-config=}"
      shift
      ;;
    --product-ref)
      PRODUCT_REF_ARG="${2:?--product-ref requires a ref}"
      shift 2
      ;;
    --product-ref=*)
      PRODUCT_REF_ARG="${1#--product-ref=}"
      shift
      ;;
    --product-dir)
      PRODUCT_DIR_ARG="${2:?--product-dir requires a directory path}"
      shift 2
      ;;
    --product-dir=*)
      PRODUCT_DIR_ARG="${1#--product-dir=}"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "[error] Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
    *)
      if [[ -z "$TARGET" ]]; then
        TARGET="$1"
      elif [[ -z "$DEST_DIR" ]]; then
        DEST_DIR="$1"
      else
        echo "[error] Unexpected positional argument: $1" >&2
        usage >&2
        exit 1
      fi
      shift
      ;;
  esac
done

if [[ -z "$TARGET" || -z "$DEST_DIR" ]]; then
  usage >&2
  exit 1
fi

KIND=""
MOD_DIR=""
case "$TARGET" in
  dm|db2|oracle)
    KIND="adapter"
    MOD_DIR="$REPO_ROOT/adapters/$TARGET"
    ;;
  ldap|wecom)
    KIND="identity"
    MOD_DIR="$REPO_ROOT/identity/$TARGET"
    ;;
  *)
    echo "[error] Unsupported Java plugin target: $TARGET (expected dm, db2, oracle, ldap, or wecom)" >&2
    exit 1
    ;;
esac

if [[ ! -f "$MOD_DIR/pom.xml" ]]; then
  echo "[error] Missing pom.xml for target '$TARGET': $MOD_DIR/pom.xml" >&2
  exit 1
fi

META="$(python3 - "$MOD_DIR/pom.xml" "$TARGET" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
ns = {"m": "http://maven.apache.org/POM/4.0.0"}
artifact_id = root.findtext("m:artifactId", "", ns).strip()
version = root.findtext("m:version", "", ns).strip()
if not artifact_id or not version:
    sys.exit(f"Missing explicit <artifactId> or <version> in {sys.argv[1]}")
plugin_id = root.findtext("m:properties/m:ontoplato.plugin.id", "", ns).strip() or sys.argv[2]
print(f"{artifact_id}\t{version}\t{plugin_id}")
PY
)"
IFS=$'\t' read -r ARTIFACT_ID MOD_VERSION PLUGIN_ID <<< "$META"

if [[ -n "$EXPECTED_VERSION_ARG" && "$MOD_VERSION" != "$EXPECTED_VERSION_ARG" ]]; then
  echo "[error] Version mismatch for '$TARGET' ($MOD_DIR/pom.xml): found ${MOD_VERSION}, expected ${EXPECTED_VERSION_ARG}" >&2
  exit 1
fi

if [[ -n "$EXPECTED_PLUGIN_ID_ARG" && "$PLUGIN_ID" != "$EXPECTED_PLUGIN_ID_ARG" ]]; then
  echo "[error] Plugin ID mismatch for '$TARGET' ($MOD_DIR/pom.xml): found '${PLUGIN_ID}', expected '${EXPECTED_PLUGIN_ID_ARG}'" >&2
  exit 1
fi

EXAMPLE_CONFIG_PATH=""
if [[ -n "$EXAMPLE_CONFIG_ARG" ]]; then
  if [[ "$EXAMPLE_CONFIG_ARG" = /* ]]; then
    EXAMPLE_CONFIG_PATH="$EXAMPLE_CONFIG_ARG"
  else
    EXAMPLE_CONFIG_PATH="$REPO_ROOT/$EXAMPLE_CONFIG_ARG"
  fi
elif [[ "$KIND" == "identity" ]]; then
  EXAMPLE_CONFIG_PATH="$MOD_DIR/identity-plugins.example.yaml"
fi

if [[ -n "$EXAMPLE_CONFIG_PATH" ]]; then
  if [[ ! -f "$EXAMPLE_CONFIG_PATH" || -L "$EXAMPLE_CONFIG_PATH" ]]; then
    echo "[error] Expected regular example config file for '${PLUGIN_ID}': $EXAMPLE_CONFIG_PATH" >&2
    exit 1
  fi
fi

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

BUILD_ARGS=()
if [[ -n "$PRODUCT_DIR_ARG" ]]; then
  BUILD_ARGS+=(--product-dir "$PRODUCT_DIR_ARG")
else
  if [[ -z "$PRODUCT_REF_ARG" ]]; then
    PRODUCT_REF_ARG="$(tr -d '[:space:]' < "$PRODUCT_REF_FILE")"
  fi
  if [[ -z "$PRODUCT_REF_ARG" ]]; then
    echo "[error] Unable to determine OntoPlato product ref" >&2
    exit 1
  fi
  BUILD_ARGS+=(--product-ref "$PRODUCT_REF_ARG")
fi

WORK_DIR="$(mktemp -d)"
cleanup() {
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

BUILD_OUT="$WORK_DIR/build"
bash "$SCRIPT_DIR/build-plugin.sh" "$TARGET" "${BUILD_ARGS[@]}" --out "$BUILD_OUT"

BUILT_PLUGIN_DIR="$BUILD_OUT/$PLUGIN_ID"
if [[ ! -d "$BUILT_PLUGIN_DIR" ]]; then
  echo "[error] Expected built plugin directory not found: $BUILT_PLUGIN_DIR" >&2
  exit 1
fi

STAGE_DIR="$WORK_DIR/payload"
mkdir -p "$STAGE_DIR"
chmod 755 "$STAGE_DIR"

JAR_COUNT=0
FOUND_PRIMARY_JAR=0
PRIMARY_PREFIX="${ARTIFACT_ID}-${MOD_VERSION}-api"

while IFS= read -r -d '' jar_file; do
  jar_name="$(basename "$jar_file")"
  if [[ "$jar_name" == ._* ]]; then
    continue
  fi
  if [[ -L "$jar_file" ]]; then
    echo "[error] Symlink JAR is not allowed in payload: $jar_file" >&2
    exit 1
  fi
  cp "$jar_file" "$STAGE_DIR/$jar_name"
  chmod 644 "$STAGE_DIR/$jar_name"
  JAR_COUNT=$((JAR_COUNT + 1))
  if [[ "$jar_name" == "${PRIMARY_PREFIX}"*.jar ]]; then
    FOUND_PRIMARY_JAR=1
  fi
done < <(find "$BUILT_PLUGIN_DIR" -maxdepth 1 -type f -name '*.jar' -print0 | LC_ALL=C sort -z)

if [[ "$JAR_COUNT" -eq 0 || "$FOUND_PRIMARY_JAR" -ne 1 ]]; then
  echo "[error] Built plugin directory '${BUILT_PLUGIN_DIR}' is missing expected primary JAR '${PRIMARY_PREFIX}*.jar'" >&2
  exit 1
fi

if [[ -n "$EXAMPLE_CONFIG_PATH" ]]; then
  cp "$EXAMPLE_CONFIG_PATH" "$STAGE_DIR/identity-plugins.example.yaml"
  chmod 644 "$STAGE_DIR/identity-plugins.example.yaml"
fi

mkdir -p "$(dirname "$DEST_DIR")"
if [[ -d "$DEST_DIR" ]]; then
  rmdir "$DEST_DIR"
fi
mv "$STAGE_DIR" "$DEST_DIR"
echo "Assembled Java ${KIND} plugin '${PLUGIN_ID}@${MOD_VERSION}' at ${DEST_DIR} (${JAR_COUNT} JAR(s))"
