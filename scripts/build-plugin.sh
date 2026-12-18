#!/usr/bin/env bash
# Build and test OntoPlato external plugins (data adapters and identity plugins)
# against a target OntoPlato ref. Supports in-repo modules and external plugin
# directories (for example from a private plugin repository).
#
# Steps:
#   1. Shallow-fetch the target OntoPlato ref from https://github.com/ontomato-ai/OntoPlato
#      and read required plugin API versions and core <revision>.
#   2. Build and install the adapter public contracts and shared test support into the local Maven repository.
#   3. Compile and run unit tests (fail fast if any test fails).
#   4. Stage <out>/<plugin-id>/ (plugin JAR + any runtime dependency JARs) and archive
#      <out>/<artifactId>-<version>-api<N>.tar.gz for offline deployment.
#
# Output is pure Java bytecode (architecture-independent, works on both amd64 and arm64).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ADAPTERS_ROOT="$REPO_ROOT/adapters"
IDENTITY_ROOT="$REPO_ROOT/identity"
PRODUCT_REPO_URL="https://github.com/ontomato-ai/OntoPlato.git"

usage() {
  cat <<'EOF'
Usage:
  bash scripts/build-plugin.sh <target|plugin-dir> --product-ref <OntoPlato ref> [options]

Targets:
  dm | db2 | oracle         Build a single data adapter under adapters/
  adapters                  Build all data adapters under adapters/
  ldap | wecom              Build a single identity plugin under identity/
  identity                  Build all identity plugins under identity/
  all                       Build all data adapters and identity plugins in this repo
  <plugin-dir>              Path to an external Maven plugin directory containing pom.xml

Options:
  --product-ref <ref>       OntoPlato Git tag, branch, or commit SHA (required unless
                            --product-dir or ONTOPLATO_PRODUCT_DIR is provided; fetched
                            shallowly from https://github.com/ontomato-ai/OntoPlato)
  --product-dir <dir>       Use an existing OntoPlato checkout instead of fetching
                            (also configurable via ONTOPLATO_PRODUCT_DIR)
  --out <dir>               Output directory for plugin directories and archives
                            (defaults: ./dist/adapters, ./dist/identity, or ./dist for all)
  --local-repo <dir>        Local Maven repository path (default: $HOME/.m2/repository)
  --maven-settings <path>   Custom Maven settings.xml path
  --test-only               Install data-engine-core and run unit tests without packaging
  -h, --help                Show this help message

Examples:
  # Build all adapters and identity plugins against OntoPlato main
  bash scripts/build-plugin.sh all --product-ref main --out ./dist

  # Build only the standard LDAP or WeCom identity plugin
  bash scripts/build-plugin.sh ldap --product-ref main --out ./dist/identity
  bash scripts/build-plugin.sh wecom --product-ref main --out ./dist/identity

  # Build only the Dameng (dm) data adapter
  bash scripts/build-plugin.sh dm --product-ref main --out ./dist/adapters

  # Build an external plugin directory (for example a custom identity plugin)
  bash scripts/build-plugin.sh /path/to/custom-plugin --product-ref main --out ./dist/identity

  # Run unit tests only
  bash scripts/build-plugin.sh all --product-ref main --test-only
EOF
}

if [[ $# -lt 1 ]] || [[ "$1" == "-h" ]] || [[ "$1" == "--help" ]]; then
  usage
  exit 0
fi

TARGET="$1"
shift

PRODUCT_REF=""
PRODUCT_DIR_OPT="${ONTOPLATO_PRODUCT_DIR:-}"
OUT_DIR=""
LOCAL_M2="${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}"
MAVEN_SETTINGS=""
TEST_ONLY=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --product-ref)
      PRODUCT_REF="${2:?--product-ref requires a tag, branch, or commit SHA}"
      shift 2
      ;;
    --product-dir)
      PRODUCT_DIR_OPT="${2:?--product-dir requires a directory path}"
      shift 2
      ;;
    --out)
      OUT_DIR="${2:?--out requires a directory path}"
      shift 2
      ;;
    --local-repo)
      LOCAL_M2="${2:?--local-repo requires a directory path}"
      shift 2
      ;;
    --maven-settings)
      MAVEN_SETTINGS="${2:?--maven-settings requires a file path}"
      shift 2
      ;;
    --test-only)
      TEST_ONLY=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "[error] Unknown argument: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

ADAPTER_MODULES=()
IDENTITY_MODULES=()
EXTERNAL_DIR=""
EXTERNAL_KIND=""

case "$TARGET" in
  dm|db2|oracle)
    ADAPTER_MODULES=("$TARGET")
    ;;
  adapters)
    ADAPTER_MODULES=(dm db2 oracle)
    ;;
  ldap|wecom)
    IDENTITY_MODULES=("$TARGET")
    ;;
  identity)
    IDENTITY_MODULES=(ldap wecom)
    ;;
  all)
    ADAPTER_MODULES=(dm db2 oracle)
    IDENTITY_MODULES=(ldap wecom)
    ;;
  *)
    if [[ -d "$TARGET" ]] && [[ -f "$TARGET/pom.xml" ]]; then
      EXTERNAL_DIR="$(cd "$TARGET" && pwd)"
      if [[ -f "$EXTERNAL_DIR/src/main/resources/META-INF/services/io.ontomato.dataengine.identity.spi.IdentityPlugin" ]] \
        || grep -q "OntoPlato-Identity-Api-Version" "$EXTERNAL_DIR/pom.xml"; then
        EXTERNAL_KIND="identity"
      elif [[ -f "$EXTERNAL_DIR/src/main/resources/META-INF/services/io.ontomato.dataengine.dataAdapter.DataAdapterProvider" ]] \
        || grep -q "OntoPlato-Adapter-Api-Version" "$EXTERNAL_DIR/pom.xml"; then
        EXTERNAL_KIND="adapter"
      else
        echo "[error] Cannot determine plugin kind (adapter or identity) for: $EXTERNAL_DIR" >&2
        exit 1
      fi
    else
      echo "[error] Unsupported target or missing pom.xml: $TARGET" >&2
      usage >&2
      exit 1
    fi
    ;;
esac

if [[ -z "$PRODUCT_REF" && -z "$PRODUCT_DIR_OPT" ]]; then
  echo "[error] --product-ref <OntoPlato tag, branch, or commit> (or --product-dir / ONTOPLATO_PRODUCT_DIR) is required" >&2
  exit 1
fi

NEED_ADAPTER_API=0
NEED_IDENTITY_API=0
if [[ ${#ADAPTER_MODULES[@]} -gt 0 ]] || [[ "$EXTERNAL_KIND" == "adapter" ]]; then
  NEED_ADAPTER_API=1
fi
if [[ ${#IDENTITY_MODULES[@]} -gt 0 ]] || [[ "$EXTERNAL_KIND" == "identity" ]]; then
  NEED_IDENTITY_API=1
fi

if [[ -z "$OUT_DIR" ]]; then
  if [[ "$NEED_ADAPTER_API" -eq 1 ]] && [[ "$NEED_IDENTITY_API" -eq 1 ]]; then
    OUT_DIR="$REPO_ROOT/dist"
  elif [[ "$NEED_IDENTITY_API" -eq 1 ]]; then
    OUT_DIR="$REPO_ROOT/dist/identity"
  else
    OUT_DIR="$REPO_ROOT/dist/adapters"
  fi
fi

PRODUCT_TMP_DIR=""
if [[ -n "$PRODUCT_DIR_OPT" ]]; then
  if [[ ! -d "$PRODUCT_DIR_OPT" ]]; then
    echo "[error] OntoPlato product directory does not exist: $PRODUCT_DIR_OPT" >&2
    exit 1
  fi
  CORE_REPO="$(cd "$PRODUCT_DIR_OPT" && pwd)"
  RESOLVED_FULL_SHA="$(git -C "$CORE_REPO" rev-parse HEAD 2>/dev/null || echo "local")"
  RESOLVED_SHA="$(git -C "$CORE_REPO" rev-parse --short HEAD 2>/dev/null || echo "local")"
  REF_LABEL="${PRODUCT_REF:-$RESOLVED_SHA}"
  echo "=== [1/4] Using existing OntoPlato checkout at $CORE_REPO ($REF_LABEL@$RESOLVED_SHA) ==="
else
  PRODUCT_TMP_DIR="$(mktemp -d)"
  trap 'rm -rf "$PRODUCT_TMP_DIR"' EXIT

  echo "=== [1/4] Fetching OntoPlato ref '$PRODUCT_REF' from $PRODUCT_REPO_URL ==="
  git init -q "$PRODUCT_TMP_DIR"
  git -C "$PRODUCT_TMP_DIR" remote add origin "$PRODUCT_REPO_URL"
  git -C "$PRODUCT_TMP_DIR" fetch --depth 1 origin "$PRODUCT_REF"
  git -C "$PRODUCT_TMP_DIR" checkout -q --detach FETCH_HEAD
  RESOLVED_FULL_SHA="$(git -C "$PRODUCT_TMP_DIR" rev-parse HEAD)"
  RESOLVED_SHA="$(git -C "$PRODUCT_TMP_DIR" rev-parse --short HEAD)"
  REF_LABEL="$PRODUCT_REF"
  CORE_REPO="$PRODUCT_TMP_DIR"
fi

if [[ ! -f "$CORE_REPO/packages/data-engine-core/pom.xml" ]]; then
  echo "[error] packages/data-engine-core/pom.xml not found in OntoPlato checkout '$CORE_REPO'" >&2
  exit 1
fi

read_api_version() {
  local api_file="$1"
  if [[ ! -f "$api_file" ]]; then
    echo "[error] Plugin API file not found in OntoPlato ref '$PRODUCT_REF': ${api_file#"$CORE_REPO/"}" >&2
    exit 1
  fi
  python3 - "$api_file" <<'PY'
import re, sys
from pathlib import Path
text = Path(sys.argv[1]).read_text(encoding="utf-8")
m = re.search(r"\bpublic\s+static\s+final\s+int\s+VERSION\s*=\s*(\d+)\s*;", text)
if not m:
    sys.exit(f"Failed to parse VERSION from {sys.argv[1]}")
print(m.group(1))
PY
}

ADAPTER_API_VERSION=""
IDENTITY_API_VERSION=""
if [[ "$NEED_ADAPTER_API" -eq 1 ]]; then
  ADAPTER_API_VERSION="$(read_api_version "$CORE_REPO/packages/data-engine-core/src/main/java/io/ontomato/dataengine/dataAdapter/DataAdapterPluginApi.java")"
fi
if [[ "$NEED_IDENTITY_API" -eq 1 ]]; then
  IDENTITY_API_VERSION="$(read_api_version "$CORE_REPO/packages/data-engine-core/src/main/java/io/ontomato/dataengine/identity/spi/IdentityPluginApi.java")"
fi

CORE_VERSION="$(python3 - "$CORE_REPO/pom.xml" <<'PY'
import re, sys
from pathlib import Path
text = Path(sys.argv[1]).read_text(encoding="utf-8")
m = re.search(r"<revision>([^<]+)</revision>", text)
if not m:
    sys.exit("Failed to parse <revision> from root pom.xml")
print(m.group(1).strip())
PY
)"

MVN_BIN="$CORE_REPO/mvnw"
mkdir -p "$LOCAL_M2"
LOCAL_M2="$(cd "$LOCAL_M2" && pwd)"

MVN_SETTINGS_ARGS=()
if [[ -n "$MAVEN_SETTINGS" ]]; then
  MVN_SETTINGS_ARGS=(-s "$MAVEN_SETTINGS")
fi

API_SUMMARY=""
if [[ -n "$ADAPTER_API_VERSION" ]]; then
  API_SUMMARY="adapter-api=v$ADAPTER_API_VERSION"
fi
if [[ -n "$IDENTITY_API_VERSION" ]]; then
  API_SUMMARY="${API_SUMMARY:+${API_SUMMARY}, }identity-api=v$IDENTITY_API_VERSION"
fi

CORE_STAMP_KEY="${CORE_REPO}|${RESOLVED_FULL_SHA}|${CORE_VERSION}|${LOCAL_M2}"
CORE_INSTALLED=0
if [[ -n "${ONTOPLATO_CORE_STAMP_FILE:-}" && -f "$ONTOPLATO_CORE_STAMP_FILE" ]] \
  && [[ "$(cat "$ONTOPLATO_CORE_STAMP_FILE")" == "$CORE_STAMP_KEY" ]] \
  && [[ -f "$LOCAL_M2/io/ontomato/data-engine-core/$CORE_VERSION/data-engine-core-$CORE_VERSION.jar" ]] \
  && [[ -f "$LOCAL_M2/io/ontomato/data-engine-core/$CORE_VERSION/data-engine-core-$CORE_VERSION.pom" ]] \
  && { [[ ! -d "$CORE_REPO/packages/data-adapter-test-support" ]] \
    || [[ -f "$LOCAL_M2/io/ontomato/data-adapter-test-support/$CORE_VERSION/data-adapter-test-support-$CORE_VERSION.jar" ]]; }; then
  CORE_INSTALLED=1
fi

if [[ "$CORE_INSTALLED" -eq 1 ]]; then
  echo "=== [2/4] Reusing installed data-engine-core (ref=$REF_LABEL@$RESOLVED_SHA, core=$CORE_VERSION, $API_SUMMARY) ==="
else
  echo "=== [2/4] Installing data-engine-core (ref=$REF_LABEL@$RESOLVED_SHA, core=$CORE_VERSION, $API_SUMMARY) ==="
  CORE_INSTALL_MODULES="packages/data-engine-core"
  if [[ -d "$CORE_REPO/packages/data-adapter-test-support" ]]; then
    CORE_INSTALL_MODULES="$CORE_INSTALL_MODULES,packages/data-adapter-test-support"
  fi
  (
    cd "$CORE_REPO"
    "$MVN_BIN" -B -ntp ${MVN_SETTINGS_ARGS[@]+"${MVN_SETTINGS_ARGS[@]}"} \
      -Dmaven.repo.local="$LOCAL_M2" \
      -pl "$CORE_INSTALL_MODULES" -am -DskipTests install
  )

  # OntoPlato uses CI-friendly ${revision}; expand the placeholder in installed POMs
  # so external Maven projects can resolve transitive dependencies cleanly.
  python3 - "$LOCAL_M2" "$CORE_VERSION" <<'PY'
import sys
from pathlib import Path

m2 = Path(sys.argv[1])
ver = sys.argv[2]
for rel in [
    f"io/ontomato/ontomato/{ver}/ontomato-{ver}.pom",
    f"io/ontomato/data-engine-core/{ver}/data-engine-core-{ver}.pom",
    f"io/ontomato/data-adapter-test-support/{ver}/data-adapter-test-support-{ver}.pom",
]:
    pom = m2 / rel
    if pom.is_file():
        text = pom.read_text(encoding="utf-8")
        fixed = text.replace("${revision}", ver)
        if fixed != text:
            pom.write_text(fixed, encoding="utf-8")
PY

  if [[ -n "${ONTOPLATO_CORE_STAMP_FILE:-}" ]]; then
    mkdir -p "$(dirname "$ONTOPLATO_CORE_STAMP_FILE")"
    printf '%s\n' "$CORE_STAMP_KEY" > "$ONTOPLATO_CORE_STAMP_FILE"
  fi
fi

MVN_GOAL=(clean package)
if [[ "$TEST_ONLY" -eq 1 ]]; then
  MVN_GOAL=(test)
fi

echo "=== [3/4] Compiling and running plugin unit tests ==="
if [[ ${#ADAPTER_MODULES[@]} -gt 0 ]]; then
  ADAPTER_LIST="$(IFS=,; echo "${ADAPTER_MODULES[*]}")"
  echo "  -> adapters: $ADAPTER_LIST (adapter-api=v$ADAPTER_API_VERSION)"
  "$MVN_BIN" -B -ntp ${MVN_SETTINGS_ARGS[@]+"${MVN_SETTINGS_ARGS[@]}"} \
    -f "$ADAPTERS_ROOT/pom.xml" \
    -Dmaven.repo.local="$LOCAL_M2" \
    -Dontomato.core.version="$CORE_VERSION" \
    -Dadapter.api.version="$ADAPTER_API_VERSION" \
    -pl "$ADAPTER_LIST" \
    "${MVN_GOAL[@]}"
fi

if [[ ${#IDENTITY_MODULES[@]} -gt 0 ]]; then
  IDENTITY_LIST="$(IFS=,; echo "${IDENTITY_MODULES[*]}")"
  echo "  -> identity: $IDENTITY_LIST (identity-api=v$IDENTITY_API_VERSION)"
  "$MVN_BIN" -B -ntp ${MVN_SETTINGS_ARGS[@]+"${MVN_SETTINGS_ARGS[@]}"} \
    -f "$IDENTITY_ROOT/pom.xml" \
    -Dmaven.repo.local="$LOCAL_M2" \
    -Dontomato.core.version="$CORE_VERSION" \
    -Didentity.api.version="$IDENTITY_API_VERSION" \
    -pl "$IDENTITY_LIST" \
    "${MVN_GOAL[@]}"
fi

if [[ -n "$EXTERNAL_DIR" ]]; then
  echo "  -> external ($EXTERNAL_KIND): $EXTERNAL_DIR"
  EXT_API_PROP=()
  if [[ "$EXTERNAL_KIND" == "identity" ]]; then
    EXT_API_PROP=(-Didentity.api.version="$IDENTITY_API_VERSION")
  else
    EXT_API_PROP=(-Dadapter.api.version="$ADAPTER_API_VERSION")
  fi
  "$MVN_BIN" -B -ntp ${MVN_SETTINGS_ARGS[@]+"${MVN_SETTINGS_ARGS[@]}"} \
    -f "$EXTERNAL_DIR/pom.xml" \
    -Dmaven.repo.local="$LOCAL_M2" \
    -Dontomato.core.version="$CORE_VERSION" \
    "${EXT_API_PROP[@]}" \
    "${MVN_GOAL[@]}"
fi

if [[ "$TEST_ONLY" -eq 1 ]]; then
  echo "=== Unit tests passed (--test-only; no artifacts staged) ==="
  exit 0
fi

stage_plugin() {
  local mod_dir="$1"
  local api_version="$2"
  local dest_root="$3"

  local meta
  meta="$(python3 - "$mod_dir/pom.xml" "$(basename "$mod_dir")" <<'PY'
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
  local artifact_id mod_version plugin_id
  IFS=$'\t' read -r artifact_id mod_version plugin_id <<< "$meta"

  local mod_target="$mod_dir/target"
  local plugin_jar="$mod_target/${artifact_id}-${mod_version}-api${api_version}.jar"
  if [[ ! -f "$plugin_jar" ]]; then
    echo "[error] Expected plugin JAR not found: $plugin_jar" >&2
    exit 1
  fi

  mkdir -p "$dest_root"
  dest_root="$(cd "$dest_root" && pwd)"

  local stage_dir="$dest_root/$plugin_id"
  rm -rf "$stage_dir"
  mkdir -p "$stage_dir"
  cp "$plugin_jar" "$stage_dir/"

  local dep_dir
  for dep_dir in "$mod_target/driver-libs" "$mod_target/plugin-libs"; do
    if [[ -d "$dep_dir" ]]; then
      while IFS= read -r -d '' dep_jar; do
        cp "$dep_jar" "$stage_dir/"
      done < <(find "$dep_dir" -maxdepth 1 -type f -name '*.jar' -print0)
    fi
  done

  local archive="$dest_root/${artifact_id}-${mod_version}-api${api_version}.tar.gz"
  # Prevent macOS tar from embedding AppleDouble ._* metadata files.
  COPYFILE_DISABLE=1 tar -czf "$archive" -C "$dest_root" "$plugin_id"
  echo "  -> directory: $stage_dir/"
  echo "  -> archive:   $archive"
}

echo "=== [4/4] Staging plugin directories and creating offline archives ==="
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"

ADAPTER_OUT="$OUT_DIR"
IDENTITY_OUT="$OUT_DIR"
if [[ "$NEED_ADAPTER_API" -eq 1 ]] && [[ "$NEED_IDENTITY_API" -eq 1 ]]; then
  ADAPTER_OUT="$OUT_DIR/adapters"
  IDENTITY_OUT="$OUT_DIR/identity"
fi

if [[ ${#ADAPTER_MODULES[@]} -gt 0 ]]; then
  for mod in "${ADAPTER_MODULES[@]}"; do
    stage_plugin "$ADAPTERS_ROOT/$mod" "$ADAPTER_API_VERSION" "$ADAPTER_OUT"
  done
fi

if [[ ${#IDENTITY_MODULES[@]} -gt 0 ]]; then
  for mod in "${IDENTITY_MODULES[@]}"; do
    stage_plugin "$IDENTITY_ROOT/$mod" "$IDENTITY_API_VERSION" "$IDENTITY_OUT"
  done
fi

if [[ -n "$EXTERNAL_DIR" ]]; then
  if [[ "$EXTERNAL_KIND" == "identity" ]]; then
    stage_plugin "$EXTERNAL_DIR" "$IDENTITY_API_VERSION" "$IDENTITY_OUT"
  else
    stage_plugin "$EXTERNAL_DIR" "$ADAPTER_API_VERSION" "$ADAPTER_OUT"
  fi
fi

echo ""
echo "=== Build complete (architecture-independent, works on amd64/arm64) ==="
if [[ "$NEED_ADAPTER_API" -eq 1 ]]; then
  echo "Install data adapter into a deployment:"
  echo "  tar -xzf $ADAPTER_OUT/<artifact>-<version>-api${ADAPTER_API_VERSION}.tar.gz -C <deploy-dir>/backend_data/adapters/"
fi
if [[ "$NEED_IDENTITY_API" -eq 1 ]]; then
  echo "Install identity plugin into a deployment:"
  echo "  tar -xzf $IDENTITY_OUT/<artifact>-<version>-api${IDENTITY_API_VERSION}.tar.gz -C <deploy-dir>/backend_data/identity-plugins/"
fi
echo "Then restart the data engine: docker compose restart data-engine"
