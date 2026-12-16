#!/usr/bin/env bash
# Validate and publish OntoPlato public market packages using the pinned
# OntoPlato product repo's market-cli.
#
# Usage:
#   bash scripts/market.sh validate --base <git-ref> [--product-ref <sha-or-tag>] [--previous-index <path>]
#   bash scripts/market.sh publish --commit <sha> [--product-ref <sha-or-tag>]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
MARKET_ROOT="$REPO_ROOT/market"
PACKAGES_ROOT="$MARKET_ROOT/packages"
PUBLISHERS_FILE="$MARKET_ROOT/publishers.json"
CHANGES_FILE="$MARKET_ROOT/changes.json"
PRODUCT_REF_FILE="$MARKET_ROOT/product-ref"
PRODUCT_REPO_URL="https://github.com/ontomato-ai/OntoPlato.git"
REPO_SLUG="${GITHUB_REPOSITORY:-ontomato-ai/ontoplato-plugins}"

COMMAND="${1:-}"
if [[ -z "$COMMAND" ]]; then
  echo "Usage: bash scripts/market.sh <validate|publish> [options]" >&2
  exit 1
fi
shift

BASE_REF=""
COMMIT_SHA=""
PRODUCT_REF=""
PREVIOUS_INDEX_ARG=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --base)
      BASE_REF="${2:?--base requires a git ref or commit SHA}"
      shift 2
      ;;
    --commit)
      COMMIT_SHA="${2:?--commit requires a commit SHA}"
      shift 2
      ;;
    --product-ref)
      PRODUCT_REF="${2:?--product-ref requires a full commit SHA or tag}"
      shift 2
      ;;
    --previous-index)
      PREVIOUS_INDEX_ARG="${2:?--previous-index requires a file path}"
      shift 2
      ;;
    *)
      echo "[error] Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

WORK_DIR="$(mktemp -d)"
PRODUCT_DIR="$WORK_DIR/ontoplato"
INDEX_WORKTREE="$WORK_DIR/index-tree"

cleanup() {
  if [[ -d "$INDEX_WORKTREE" ]]; then
    git -C "$REPO_ROOT" worktree remove --force "$INDEX_WORKTREE" 2>/dev/null || true
  fi
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

load_previous_index() {
  local dest="$1"
  if [[ -n "$PREVIOUS_INDEX_ARG" ]]; then
    cp "$PREVIOUS_INDEX_ARG" "$dest"
    return
  fi
  git -C "$REPO_ROOT" fetch --depth 1 origin market-index
  git -C "$REPO_ROOT" show FETCH_HEAD:index.json > "$dest"
}

PLATFORM_VERSION=""

prepare_product_cli() {
  if [[ -z "$PRODUCT_REF" ]]; then
    PRODUCT_REF="$(tr -d '[:space:]' < "$PRODUCT_REF_FILE")"
  fi
  if [[ -z "$PRODUCT_REF" ]]; then
    echo "[error] Product ref is empty" >&2
    exit 1
  fi

  echo "=== Fetching OntoPlato product ref '${PRODUCT_REF}' ==="
  git init -q "$PRODUCT_DIR"
  git -C "$PRODUCT_DIR" remote add origin "$PRODUCT_REPO_URL"
  if [[ "$PRODUCT_REF" =~ ^[0-9a-f]{40}$ ]]; then
    git -C "$PRODUCT_DIR" fetch --depth 1 origin "$PRODUCT_REF"
  else
    git -C "$PRODUCT_DIR" fetch --depth 1 origin "refs/tags/${PRODUCT_REF}"
  fi
  git -C "$PRODUCT_DIR" checkout -q --detach FETCH_HEAD

  PLATFORM_VERSION="$(python3 - "$PRODUCT_DIR/pom.xml" <<'PY'
import re, sys
from pathlib import Path
text = Path(sys.argv[1]).read_text(encoding="utf-8")
m = re.search(r"<revision>([^<]+)</revision>", text)
if not m:
    sys.exit("Failed to parse <revision> from OntoPlato pom.xml")
print(m.group(1).strip())
PY
)"

  echo "=== Installing dependencies and building SDK (platform=${PLATFORM_VERSION}) ==="
  (
    cd "$PRODUCT_DIR"
    pnpm install --frozen-lockfile
    APPS_SDK_BUILD='{"product":"ontoplato","release":false}' pnpm --filter @ontomato/workbench build:sdk
  )
}

market() {
  (
    cd "$PRODUCT_DIR"
    node --import ./packages/contracts/node_modules/tsx/dist/loader.mjs \
      packages/workbench-server/src/services/market/market-cli.ts "$@"
  )
}

validate_publishers_file() {
  (
    cd "$PRODUCT_DIR"
    node --import ./packages/contracts/node_modules/tsx/dist/loader.mjs \
      -e 'import { readFileSync } from "node:fs"; import { marketPublishersSchema } from "./packages/workbench-server/src/services/market/manifest.ts"; marketPublishersSchema.parse(JSON.parse(readFileSync(process.argv[1], "utf8")));' \
      "$PUBLISHERS_FILE"
  )
}

resolve_payload() {
  local pkg_dir="$1"
  local has_zip=0
  local has_dir=0
  [[ -f "$pkg_dir/payload.zip" ]] && has_zip=1
  [[ -d "$pkg_dir/payload" ]] && has_dir=1
  if [[ "$has_zip" -eq 1 && "$has_dir" -eq 1 ]]; then
    echo "[error] Package directory contains both payload.zip and payload/: $pkg_dir" >&2
    exit 1
  fi
  if [[ "$has_zip" -eq 0 && "$has_dir" -eq 0 ]]; then
    echo "[error] Package directory must contain either payload.zip or payload/: $pkg_dir" >&2
    exit 1
  fi
  if [[ "$has_zip" -eq 1 ]]; then
    echo "$pkg_dir/payload.zip"
  else
    echo "$pkg_dir/payload"
  fi
}

scope_for_kind() {
  case "$1" in
    identity-plugin|data-adapter|execution-engine-adapter) echo "deployment" ;;
    *) echo "domain" ;;
  esac
}

order_package_dirs() {
  python3 - "$@" <<'PY'
import json, sys
from pathlib import Path

dirs = sorted(set(sys.argv[1:]))
by_id = {}
deps = {}
coords = {}

for d in dirs:
    data = json.loads((Path(d) / "market.json").read_text(encoding="utf-8"))
    pkg_id, version = data["id"], data["version"]
    coord = (pkg_id, version)
    if coord in coords:
        sys.exit(f"Duplicate market coordinate {pkg_id}@{version} in {coords[coord]} and {d}")
    coords[coord] = d
    by_id.setdefault(pkg_id, []).append(d)
    deps[d] = [item["id"] for item in data.get("inputs", []) if item.get("type") == "package"]

ordered = []
visiting = set()
visited = set()

def visit(d):
    if d in visited or d in visiting:
        return
    visiting.add(d)
    for dep_id in deps.get(d, []):
        for dep_dir in by_id.get(dep_id, []):
            if dep_dir != d:
                visit(dep_dir)
    visiting.remove(d)
    visited.add(d)
    ordered.append(d)

for d in dirs:
    visit(d)

for d in ordered:
    print(d)
PY
}

pack_and_update_one() {
  local pkg_dir="$1"
  local out_dir="$2"
  local prev_index="$3"
  local next_index="$4"
  local releases_tsv="${5:-}"

  mkdir -p "$out_dir"
  local payload
  payload="$(resolve_payload "$pkg_dir")"
  local pkg_zip="$out_dir/package.zip"
  local projection_file="$out_dir/projection.json"

  echo "=== Packing ${pkg_dir#"$REPO_ROOT/"} ==="
  market pack \
    --source public \
    --payload "$payload" \
    --manifest "$pkg_dir/market.json" \
    --out "$pkg_zip"

  echo "=== Verifying ${pkg_dir#"$REPO_ROOT/"} ==="
  market verify \
    --source public \
    --package "$pkg_zip" > "$projection_file"
  cat "$projection_file"

  local meta
  meta="$(python3 - "$projection_file" <<'PY'
import json, sys
from pathlib import Path
proj = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
release = proj["versions"][0]
print(f"{proj['id']}\t{proj['kind']}\t{release['version']}\t{release['artifact']['path']}")
PY
)"
  local id kind version artifact_path scope
  IFS=$'\t' read -r id kind version artifact_path <<< "$meta"
  scope="$(scope_for_kind "$kind")"

  echo "=== Updating candidate index for ${id}@${version} (scope=${scope}) ==="
  market update-index \
    --source public \
    --previous "$prev_index" \
    --publishers "$PUBLISHERS_FILE" \
    --package "$pkg_zip" \
    --platform "$PLATFORM_VERSION" \
    --scope "$scope" \
    --out "$next_index"

  if [[ -n "$releases_tsv" ]]; then
    printf '%s\t%s\t%s\t%s\n' "$id" "$version" "$artifact_path" "$pkg_zip" >> "$releases_tsv"
  fi
}

run_validate() {
  if [[ -z "$BASE_REF" ]]; then
    echo "[error] validate requires --base <git-ref>" >&2
    exit 1
  fi

  local changed_file="$WORK_DIR/changed.txt"
  git -C "$REPO_ROOT" diff --name-only "${BASE_REF}...HEAD" > "$changed_file"

  local discovery_out="$WORK_DIR/discovery.json"
  python3 - "$REPO_ROOT" "$changed_file" > "$discovery_out" <<'PY'
import json, sys
from pathlib import Path

repo = Path(sys.argv[1])
packages_root = repo / "market" / "packages"
changed = [line.strip() for line in Path(sys.argv[2]).read_text(encoding="utf-8").splitlines() if line.strip()]

meta_changed = False
pkg_dirs = set()

for rel in changed:
    if rel in ("market/publishers.json", "market/changes.json", "market/product-ref"):
        meta_changed = True
    elif rel.startswith("market/packages/"):
        if rel == "market/packages/.gitkeep":
            continue
        full = repo / rel
        cur = full.parent
        found = None
        while cur != packages_root and packages_root in cur.parents:
            if (cur / "market.json").is_file():
                found = cur
                break
            cur = cur.parent
        if found is not None:
            pkg_dirs.add(str(found))
        elif full.exists():
            sys.exit(f"File under market/packages/ is not inside a directory with market.json: {rel}")

print(json.dumps({"meta_changed": meta_changed, "pkg_dirs": sorted(pkg_dirs)}))
PY

  local meta_changed
  meta_changed="$(python3 -c 'import json, sys; print("1" if json.load(open(sys.argv[1]))["meta_changed"] else "0")' "$discovery_out")"
  local pkg_dirs=()
  while IFS= read -r line; do
    [[ -n "$line" ]] && pkg_dirs+=("$line")
  done < <(python3 -c 'import json, sys; [print(p) for p in json.load(open(sys.argv[1]))["pkg_dirs"]]' "$discovery_out")

  if [[ "$meta_changed" -eq 0 && ${#pkg_dirs[@]} -eq 0 ]]; then
    echo "No market package or catalog changes detected; skipping market validation."
    exit 0
  fi

  load_previous_index "$WORK_DIR/previous.json"
  prepare_product_cli
  validate_publishers_file

  cp "$WORK_DIR/previous.json" "$WORK_DIR/current.json"
  if [[ ${#pkg_dirs[@]} -gt 0 ]]; then
    local ordered_dirs=()
    while IFS= read -r line; do
      [[ -n "$line" ]] && ordered_dirs+=("$line")
    done < <(order_package_dirs "${pkg_dirs[@]}")

    local idx=0
    for pkg_dir in "${ordered_dirs[@]}"; do
      idx=$((idx + 1))
      pack_and_update_one "$pkg_dir" "$WORK_DIR/pkg-${idx}" "$WORK_DIR/current.json" "$WORK_DIR/next.json"
      mv "$WORK_DIR/next.json" "$WORK_DIR/current.json"
    done
  fi

  echo "=== Validating index with market/changes.json ==="
  market update-index \
    --source public \
    --previous "$WORK_DIR/current.json" \
    --changes "$CHANGES_FILE" \
    --out "$WORK_DIR/final.json"

  echo "=== Market validation succeeded (candidate index not published) ==="
}

run_publish() {
  if [[ -z "$COMMIT_SHA" ]]; then
    echo "[error] publish requires --commit <sha>" >&2
    exit 1
  fi

  load_previous_index "$WORK_DIR/previous.json"

  local scan_out="$WORK_DIR/scan.json"
  python3 - "$REPO_ROOT" "$WORK_DIR/previous.json" > "$scan_out" <<'PY'
import json, sys
from pathlib import Path

repo = Path(sys.argv[1])
packages_root = repo / "market" / "packages"
prev = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
changes = json.loads((repo / "market" / "changes.json").read_text(encoding="utf-8"))

published = {
    (entry["id"], rel["version"])
    for entry in prev.get("entries", [])
    for rel in entry.get("versions", [])
}

manifest_files = sorted(packages_root.rglob("market.json")) if packages_root.is_dir() else []
manifest_dirs = {p.parent for p in manifest_files}

if packages_root.is_dir():
    for path in sorted(packages_root.rglob("*")):
        if path.is_dir() or path.name == ".gitkeep":
            continue
        if not any(d == path.parent or d in path.parents for d in manifest_dirs):
            sys.exit(f"File under market/packages/ is not inside a directory with market.json: {path.relative_to(repo)}")

seen = {}
unpublished = []
for mf in manifest_files:
    data = json.loads(mf.read_text(encoding="utf-8"))
    coord = (data["id"], data["version"])
    if coord in seen:
        sys.exit(f"Duplicate market coordinate {coord[0]}@{coord[1]} in {seen[coord]} and {mf.parent}")
    seen[coord] = mf.parent
    if coord not in published:
        unpublished.append(str(mf.parent))

has_changes = bool(changes.get("maintainers") or changes.get("archive"))
print(json.dumps({"unpublished": unpublished, "has_changes": has_changes}))
PY

  local has_changes
  has_changes="$(python3 -c 'import json, sys; print("1" if json.load(open(sys.argv[1]))["has_changes"] else "0")' "$scan_out")"
  local unpublished_dirs=()
  while IFS= read -r line; do
    [[ -n "$line" ]] && unpublished_dirs+=("$line")
  done < <(python3 -c 'import json, sys; [print(p) for p in json.load(open(sys.argv[1]))["unpublished"]]' "$scan_out")

  if [[ ${#unpublished_dirs[@]} -eq 0 && "$has_changes" -eq 0 ]]; then
    echo "No unpublished market packages and no index changes; nothing to publish."
    exit 0
  fi

  prepare_product_cli
  validate_publishers_file

  cp "$WORK_DIR/previous.json" "$WORK_DIR/current.json"
  local releases_tsv="$WORK_DIR/releases.tsv"
  : > "$releases_tsv"

  if [[ ${#unpublished_dirs[@]} -gt 0 ]]; then
    local ordered_dirs=()
    while IFS= read -r line; do
      [[ -n "$line" ]] && ordered_dirs+=("$line")
    done < <(order_package_dirs "${unpublished_dirs[@]}")

    local idx=0
    for pkg_dir in "${ordered_dirs[@]}"; do
      idx=$((idx + 1))
      pack_and_update_one "$pkg_dir" "$WORK_DIR/pkg-${idx}" "$WORK_DIR/current.json" "$WORK_DIR/next-step.json" "$releases_tsv"
      mv "$WORK_DIR/next-step.json" "$WORK_DIR/current.json"
    done
  fi

  market update-index \
    --source public \
    --previous "$WORK_DIR/current.json" \
    --changes "$CHANGES_FILE" \
    --out "$WORK_DIR/next.json"

  local index_changed
  index_changed="$(python3 - "$WORK_DIR/previous.json" "$WORK_DIR/next.json" <<'PY'
import json, sys
from pathlib import Path
prev = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
nxt = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
print("0" if prev == nxt else "1")
PY
)"

  if [[ ! -s "$releases_tsv" && "$index_changed" -eq 0 ]]; then
    echo "Market index is already up to date; nothing to publish."
    exit 0
  fi

  local rel_idx=0
  while IFS=$'\t' read -r id version artifact_path pkg_zip; do
    [[ -z "$id" ]] && continue
    rel_idx=$((rel_idx + 1))
    local tag="${artifact_path%%/*}"
    local asset_name="${artifact_path#*/}"
    if [[ "$(basename "$pkg_zip")" != "$asset_name" ]]; then
      echo "[error] Expected asset filename '${asset_name}', got '$(basename "$pkg_zip")'" >&2
      exit 1
    fi

    echo "=== Tagging ${tag} at ${COMMIT_SHA} ==="
    git -C "$REPO_ROOT" tag "$tag" "$COMMIT_SHA"
    git -C "$REPO_ROOT" push origin "refs/tags/${tag}"

    echo "=== Creating and publishing Release ${tag} for ${id}@${version} ==="
    gh release create "$tag" \
      --repo "$REPO_SLUG" \
      --draft \
      --verify-tag \
      --latest=false \
      --title "${id}@${version}" \
      --notes "Public OntoPlato market artifact for \`${id}@${version}\` (commit \`${COMMIT_SHA}\`)."
    gh release upload "$tag" "$pkg_zip" --repo "$REPO_SLUG"
    gh release edit "$tag" --repo "$REPO_SLUG" --draft=false --latest=false

    echo "=== Verifying anonymous download for ${id}@${version} ==="
    local download_url="https://github.com/${REPO_SLUG}/releases/download/${artifact_path}"
    local downloaded_zip="$WORK_DIR/downloaded-${rel_idx}.zip"
    curl -fsSL "$download_url" -o "$downloaded_zip"
    market verify-download \
      --source public \
      --index "$WORK_DIR/next.json" \
      --id "$id" \
      --version "$version" \
      --package "$downloaded_zip"
  done < "$releases_tsv"

  echo "=== Updating market-index branch ==="
  git -C "$REPO_ROOT" fetch --depth 1 origin market-index
  git -C "$REPO_ROOT" worktree add --detach "$INDEX_WORKTREE" FETCH_HEAD
  cp "$WORK_DIR/next.json" "$INDEX_WORKTREE/index.json"
  git -C "$INDEX_WORKTREE" config user.name "github-actions[bot]"
  git -C "$INDEX_WORKTREE" config user.email "41898282+github-actions[bot]@users.noreply.github.com"
  git -C "$INDEX_WORKTREE" add index.json
  git -C "$INDEX_WORKTREE" commit -m "chore(market): update public index from ${COMMIT_SHA:0:12}"
  git -C "$INDEX_WORKTREE" push origin HEAD:refs/heads/market-index
}

case "$COMMAND" in
  validate) run_validate ;;
  publish) run_publish ;;
  *)
    echo "[error] Unknown command: $COMMAND (expected validate or publish)" >&2
    exit 1
    ;;
esac
