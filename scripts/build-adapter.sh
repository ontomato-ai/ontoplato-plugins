#!/usr/bin/env bash
# Build and test OntoPlato external data adapter plugins against a target OntoPlato ref.
#
# Steps:
#   1. Shallow-fetch the target OntoPlato ref from https://github.com/ontomato-ai/OntoPlato
#      and read DataAdapterPluginApi.VERSION and core <revision>.
#   2. Build and install io.ontomato:data-engine-core into the local Maven repository.
#   3. Compile and run adapter unit tests (fail fast if any test fails).
#   4. Stage <out>/<name>/ (adapter JAR + vendor JDBC driver JAR downloaded from Maven Central)
#      and archive <out>/ontoplato-adapter-<name>-<version>-api<N>.tar.gz for offline deployment.
#   5. Verify JAR manifest, Java SPI registration, and vendor JDBC driver integrity.
#
# Output is pure Java bytecode (architecture-independent, works on both amd64 and arm64).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ADAPTERS_ROOT="$REPO_ROOT/adapters"
PRODUCT_REPO_URL="https://github.com/ontomato-ai/OntoPlato.git"

usage() {
  cat <<'EOF'
Usage:
  bash scripts/build-adapter.sh <dm|db2|oracle|all> --product-ref <OntoPlato ref> [options]

Options:
  --product-ref <ref>       Required. OntoPlato Git tag, branch, or commit SHA
                            (fetched shallowly from https://github.com/ontomato-ai/OntoPlato)
  --out <dir>               Output directory for plugin directories and archives
                            (default: ./dist/adapters)
  --local-repo <dir>        Local Maven repository path (default: $HOME/.m2/repository)
  --maven-settings <path>   Custom Maven settings.xml path
  --test-only               Install data-engine-core and run unit tests without packaging
  -h, --help                Show this help message

Examples:
  # Build all three adapters against OntoPlato main
  bash scripts/build-adapter.sh all --product-ref main --out ./dist/adapters

  # Build only the Dameng (dm) adapter against a specific OntoPlato tag
  bash scripts/build-adapter.sh dm --product-ref v5.0.0-preview.5 --out ./dist/adapters

  # Run unit tests only
  bash scripts/build-adapter.sh all --product-ref main --test-only
EOF
}

if [[ $# -lt 1 ]] || [[ "$1" == "-h" ]] || [[ "$1" == "--help" ]]; then
  usage
  exit 0
fi

TARGET="$1"
shift

PRODUCT_REF=""
OUT_DIR="$REPO_ROOT/dist/adapters"
LOCAL_M2="${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}"
MAVEN_SETTINGS=""
TEST_ONLY=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --product-ref)
      PRODUCT_REF="${2:?--product-ref requires a tag, branch, or commit SHA}"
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

case "$TARGET" in
  dm|db2|oracle)
    MODULES=("$TARGET")
    ;;
  all)
    MODULES=(dm db2 oracle)
    ;;
  *)
    echo "[error] Unsupported adapter: $TARGET (expected: dm, db2, oracle, or all)" >&2
    exit 1
    ;;
esac

if [[ -z "$PRODUCT_REF" ]]; then
  echo "[error] --product-ref <OntoPlato tag, branch, or commit> is required" >&2
  exit 1
fi

PRODUCT_TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$PRODUCT_TMP_DIR"' EXIT

echo "=== [1/4] Fetching OntoPlato ref '$PRODUCT_REF' from $PRODUCT_REPO_URL ==="
git init -q "$PRODUCT_TMP_DIR"
git -C "$PRODUCT_TMP_DIR" remote add origin "$PRODUCT_REPO_URL"
git -C "$PRODUCT_TMP_DIR" fetch --depth 1 origin "$PRODUCT_REF"
git -C "$PRODUCT_TMP_DIR" checkout -q --detach FETCH_HEAD
RESOLVED_SHA="$(git -C "$PRODUCT_TMP_DIR" rev-parse --short HEAD)"

if [[ -f "$PRODUCT_TMP_DIR/packages/data-engine-core/pom.xml" ]]; then
  CORE_REPO="$PRODUCT_TMP_DIR"
elif [[ -f "$PRODUCT_TMP_DIR/ontomato/packages/data-engine-core/pom.xml" ]]; then
  CORE_REPO="$PRODUCT_TMP_DIR/ontomato"
else
  echo "[error] packages/data-engine-core/pom.xml not found in OntoPlato ref '$PRODUCT_REF'" >&2
  exit 1
fi

API_FILE="$CORE_REPO/packages/data-engine-core/src/main/java/io/ontomato/dataengine/dataAdapter/DataAdapterPluginApi.java"
if [[ ! -f "$API_FILE" ]]; then
  echo "[error] Missing DataAdapterPluginApi.java: $API_FILE" >&2
  exit 1
fi

API_VERSION="$(python3 - "$API_FILE" <<'PY'
import re, sys
from pathlib import Path
text = Path(sys.argv[1]).read_text(encoding="utf-8")
m = re.search(r"\bpublic\s+static\s+final\s+int\s+VERSION\s*=\s*(\d+)\s*;", text)
if not m:
    sys.exit("Failed to parse DataAdapterPluginApi.VERSION")
print(m.group(1))
PY
)"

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
if [[ ! -x "$MVN_BIN" ]]; then
  MVN_BIN="mvn"
fi

mkdir -p "$LOCAL_M2"

MVN_SETTINGS_ARGS=()
if [[ -n "$MAVEN_SETTINGS" ]]; then
  MVN_SETTINGS_ARGS=(-s "$MAVEN_SETTINGS")
fi

echo "=== [2/4] Installing data-engine-core (ref=$PRODUCT_REF@$RESOLVED_SHA, core=$CORE_VERSION, adapter-api=v$API_VERSION) ==="
(
  cd "$CORE_REPO"
  "$MVN_BIN" -B -ntp ${MVN_SETTINGS_ARGS[@]+"${MVN_SETTINGS_ARGS[@]}"} \
    -Dmaven.repo.local="$LOCAL_M2" \
    -pl packages/data-engine-core -am -DskipTests install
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
]:
    pom = m2 / rel
    if pom.is_file():
        text = pom.read_text(encoding="utf-8")
        fixed = text.replace("${revision}", ver)
        if fixed != text:
            pom.write_text(fixed, encoding="utf-8")
PY

MODULE_LIST="$(IFS=,; echo "${MODULES[*]}")"
echo "=== [3/4] Compiling and running adapter unit tests (modules=$MODULE_LIST, api=v$API_VERSION) ==="
if [[ "$TEST_ONLY" -eq 1 ]]; then
  "$MVN_BIN" -B -ntp ${MVN_SETTINGS_ARGS[@]+"${MVN_SETTINGS_ARGS[@]}"} \
    -f "$ADAPTERS_ROOT/pom.xml" \
    -Dmaven.repo.local="$LOCAL_M2" \
    -Dontomato.core.version="$CORE_VERSION" \
    -Dadapter.api.version="$API_VERSION" \
    -pl "$MODULE_LIST" \
    test
  echo "=== Unit tests passed (--test-only; no artifacts staged) ==="
  exit 0
fi

"$MVN_BIN" -B -ntp ${MVN_SETTINGS_ARGS[@]+"${MVN_SETTINGS_ARGS[@]}"} \
  -f "$ADAPTERS_ROOT/pom.xml" \
  -Dmaven.repo.local="$LOCAL_M2" \
  -Dontomato.core.version="$CORE_VERSION" \
  -Dadapter.api.version="$API_VERSION" \
  -pl "$MODULE_LIST" \
  clean package

echo "=== [4/4] Staging plugin directories, creating offline archives, and verifying artifacts ==="
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"

for mod in "${MODULES[@]}"; do
  mod_version="$(python3 - "$ADAPTERS_ROOT/$mod/pom.xml" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
ns = {"m": "http://maven.apache.org/POM/4.0.0"}
el = root.find("m:version", ns)
if el is None or not (el.text and el.text.strip()):
    sys.exit(f"Missing explicit <version> in {sys.argv[1]}")
print(el.text.strip())
PY
)"
  mod_target="$ADAPTERS_ROOT/$mod/target"
  plugin_jar="$mod_target/ontoplato-adapter-${mod}-${mod_version}-api${API_VERSION}.jar"
  driver_dir="$mod_target/driver-libs"

  if [[ ! -f "$plugin_jar" ]]; then
    echo "[error] Built plugin JAR not found: $plugin_jar" >&2
    exit 1
  fi
  if [[ ! -d "$driver_dir" ]] || ! ls "$driver_dir"/*.jar >/dev/null 2>&1; then
    echo "[error] JDBC driver JAR not found for $mod: $driver_dir" >&2
    exit 1
  fi

  stage_dir="$OUT_DIR/$mod"
  rm -rf "$stage_dir"
  mkdir -p "$stage_dir"
  cp "$plugin_jar" "$stage_dir/"
  cp "$driver_dir"/*.jar "$stage_dir/"

  python3 - "$stage_dir" "$mod" "$mod_version" "$API_VERSION" <<'PY'
import sys, zipfile
from pathlib import Path

stage_dir = Path(sys.argv[1])
mod = sys.argv[2]
expected_version = sys.argv[3]
expected_api = sys.argv[4]
service_entry = "META-INF/services/io.ontomato.dataengine.dataAdapter.DataAdapterProvider"

jars = sorted(stage_dir.glob("*.jar"))
if len(jars) < 2:
    sys.exit(f"[{mod}] Expected at least 1 plugin JAR + 1 driver JAR, found: {jars}")

plugin_jars = []
driver_jars = []
for jar in jars:
    with zipfile.ZipFile(jar) as zf:
        names = set(zf.namelist())
        if service_entry in names:
            manifest = zf.read("META-INF/MANIFEST.MF").decode("utf-8", errors="replace")
            api_header = f"OntoPlato-Adapter-Api-Version: {expected_api}"
            ver_header = f"Implementation-Version: {expected_version}"
            if api_header not in manifest:
                sys.exit(f"[{mod}] {jar.name} missing manifest header: {api_header}")
            if ver_header not in manifest:
                sys.exit(f"[{mod}] {jar.name} missing manifest header: {ver_header}")
            plugin_jars.append(jar.name)
        elif "META-INF/services/java.sql.Driver" in names:
            driver_jars.append(jar.name)

if len(plugin_jars) != 1:
    sys.exit(f"[{mod}] Expected exactly 1 plugin JAR, found: {plugin_jars}")
if not driver_jars:
    sys.exit(f"[{mod}] Missing standard java.sql.Driver entry in driver JARs: {[j.name for j in jars]}")

print(f"[ok] {mod}: plugin={plugin_jars[0]}, drivers={driver_jars}, version={expected_version}, api=v{expected_api}")
PY

  archive="$OUT_DIR/ontoplato-adapter-${mod}-${mod_version}-api${API_VERSION}.tar.gz"
  # Prevent macOS tar from embedding AppleDouble ._* metadata files.
  COPYFILE_DISABLE=1 tar -czf "$archive" -C "$OUT_DIR" "$mod"
  echo "  -> directory: $stage_dir/"
  echo "  -> archive:   $archive"
done

echo ""
echo "=== Build complete (architecture-independent, works on amd64/arm64) ==="
echo "Install into a deployment:"
echo "  tar -xzf $OUT_DIR/ontoplato-adapter-<name>-<version>-api${API_VERSION}.tar.gz -C <deploy-dir>/backend_data/adapters/"
echo "  docker compose restart datarag"
