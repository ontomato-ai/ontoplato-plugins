#!/usr/bin/env bash
# Validate and publish OntoPlato public market packages using the pinned
# OntoPlato product repo's market-cli.
#
# Usage:
#   bash scripts/market.sh validate [--product-ref <sha-or-tag>] [--product-dir <path>] [--previous-index <path>]
#   bash scripts/market.sh publish --commit <sha> [--product-ref <sha-or-tag>] [--product-dir <path>] [--previous-index <path>]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
MARKET_ROOT="$REPO_ROOT/market"
PACKAGES_ROOT="$MARKET_ROOT/packages"
ASSEMBLIES_FILE="$MARKET_ROOT/assemblies.json"
CHANGES_FILE="$MARKET_ROOT/changes.json"
PRODUCT_REF_FILE="$MARKET_ROOT/product-ref"
PRODUCT_REPO_URL="https://github.com/ontomato-ai/OntoPlato.git"
REPO_SLUG="${GITHUB_REPOSITORY:-ontomato-ai/ontoplato-plugins}"
REPO_URL="https://github.com/${REPO_SLUG}.git"
HTTP_CONNECT_TIMEOUT=30
HTTP_MAX_TIME=300

COMMAND="${1:-}"
if [[ -z "$COMMAND" ]]; then
  echo "Usage: bash scripts/market.sh <validate|publish> [options]" >&2
  exit 1
fi
shift

COMMIT_SHA=""
PRODUCT_REF=""
PRODUCT_DIR_ARG=""
PREVIOUS_INDEX_ARG=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --commit)
      COMMIT_SHA="${2:?--commit requires a commit SHA}"
      shift 2
      ;;
    --product-ref)
      PRODUCT_REF="${2:?--product-ref requires a full commit SHA or tag}"
      shift 2
      ;;
    --product-dir)
      PRODUCT_DIR_ARG="${2:?--product-dir requires a directory path}"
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

git_fetch_with_timeout() {
  local repo_dir="$1"
  local target_url="$2"
  shift 2
  echo "=== git fetch ${target_url} ($*) ==="
  timeout "$HTTP_MAX_TIME" git -C "$repo_dir" \
    -c http.lowSpeedLimit=1024 \
    -c "http.lowSpeedTime=${HTTP_CONNECT_TIMEOUT}" \
    fetch --depth 1 origin "$@"
}

load_previous_index() {
  local dest="$1"
  if [[ -n "$PREVIOUS_INDEX_ARG" ]]; then
    cp "$PREVIOUS_INDEX_ARG" "$dest"
    return
  fi
  git_fetch_with_timeout "$REPO_ROOT" "$REPO_URL" market-index
  git -C "$REPO_ROOT" show FETCH_HEAD:index.json > "$dest"
}

checkout_product_repo() {
  if [[ -n "$PRODUCT_DIR_ARG" ]]; then
    if [[ ! -d "$PRODUCT_DIR_ARG" ]]; then
      echo "[error] Product directory does not exist: $PRODUCT_DIR_ARG" >&2
      exit 1
    fi
    PRODUCT_DIR="$(cd "$PRODUCT_DIR_ARG" && pwd)"
    echo "=== Using existing OntoPlato checkout at $PRODUCT_DIR ==="
    return
  fi

  if [[ -z "$PRODUCT_REF" ]]; then
    PRODUCT_REF="$(tr -d '[:space:]' < "$PRODUCT_REF_FILE")"
  fi
  if [[ -z "$PRODUCT_REF" ]]; then
    echo "[error] Product ref is empty" >&2
    exit 1
  fi

  git init -q "$PRODUCT_DIR"
  git -C "$PRODUCT_DIR" remote add origin "$PRODUCT_REPO_URL"
  if [[ "$PRODUCT_REF" =~ ^[0-9a-f]{40}$ ]]; then
    git_fetch_with_timeout "$PRODUCT_DIR" "$PRODUCT_REPO_URL" "$PRODUCT_REF"
  else
    git_fetch_with_timeout "$PRODUCT_DIR" "$PRODUCT_REPO_URL" "refs/tags/${PRODUCT_REF}"
  fi
  git -C "$PRODUCT_DIR" checkout -q --detach FETCH_HEAD
}

install_product_cli() {
  if [[ -n "$PRODUCT_DIR_ARG" \
    && -f "$PRODUCT_DIR/packages/contracts/node_modules/tsx/dist/loader.mjs" \
    && -f "$PRODUCT_DIR/dist/apps-sdk/current.json" ]]; then
    echo "=== Reusing installed OntoPlato dependencies and built SDK ==="
    return
  fi

  echo "=== Installing OntoPlato dependencies and building SDK ==="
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

prepare_staging_packages() {
  local previous_index="$1"
  local staging_dir="$2"

  mkdir -p "$staging_dir"
  cp -R "$PACKAGES_ROOT/." "$staging_dir/"

  if [[ ! -f "$ASSEMBLIES_FILE" ]]; then
    return
  fi

  local pending_tsv="$WORK_DIR/pending-assemblies.tsv"
  node - "$REPO_ROOT" "$ASSEMBLIES_FILE" "$previous_index" > "$pending_tsv" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");

const [repoRoot, assembliesPath, previousIndexPath] = process.argv.slice(2);
const resolvedRepoRoot = fs.realpathSync(repoRoot);

const assemblies = JSON.parse(fs.readFileSync(assembliesPath, "utf8"));
if (!assemblies || typeof assemblies !== "object" || !Array.isArray(assemblies.packages)) {
  throw new Error(`Expected { "packages": [...] } in ${assembliesPath}`);
}

const previous = JSON.parse(fs.readFileSync(previousIndexPath, "utf8"));
const published = new Set();
for (const entry of Array.isArray(previous?.entries) ? previous.entries : []) {
  if (!entry || typeof entry.id !== "string" || !Array.isArray(entry.versions)) continue;
  for (const rel of entry.versions) {
    if (rel && typeof rel.version === "string") {
      published.add(`${entry.id}\0${rel.version}`);
    }
  }
}

function assertRepoFile(relPath, fieldName) {
  if (typeof relPath !== "string" || relPath.length === 0 || path.isAbsolute(relPath)) {
    throw new Error(`Invalid relative path for ${fieldName}: ${String(relPath)}`);
  }
  const abs = path.resolve(resolvedRepoRoot, relPath);
  const real = fs.realpathSync(abs);
  if (real !== resolvedRepoRoot && !real.startsWith(`${resolvedRepoRoot}${path.sep}`)) {
    throw new Error(`Path for ${fieldName} escapes repository root: ${relPath}`);
  }
  if (!fs.statSync(real).isFile()) {
    throw new Error(`Expected regular file for ${fieldName}: ${relPath}`);
  }
  return real;
}

const seen = new Set();
assemblies.packages.forEach((item, index) => {
  if (!item || typeof item !== "object" || Array.isArray(item)) {
    throw new Error(`Invalid package entry at index ${index} in ${assembliesPath}`);
  }
  const { id, version, marketJson, assembleScript, args } = item;
  if (typeof id !== "string" || !id || typeof version !== "string" || !version) {
    throw new Error(`Assembly entry at index ${index} requires non-empty id and version`);
  }
  let extraArgs = [];
  if (args !== undefined) {
    if (!Array.isArray(args) || !args.every(a => typeof a === "string" && a.length > 0 && !a.includes("\0"))) {
      throw new Error(`Assembly entry ${id}@${version} has invalid args (expected array of non-empty strings)`);
    }
    extraArgs = args;
  }
  const key = `${id}\0${version}`;
  if (seen.has(key)) {
    throw new Error(`Duplicate coordinate ${id}@${version} in ${assembliesPath}`);
  }
  seen.add(key);

  const marketJsonPath = assertRepoFile(marketJson, `${id}@${version}.marketJson`);
  assertRepoFile(assembleScript, `${id}@${version}.assembleScript`);

  const declaration = JSON.parse(fs.readFileSync(marketJsonPath, "utf8"));
  if (declaration?.id !== id || declaration?.version !== version) {
    throw new Error(
      `Coordinate mismatch between ${assembliesPath} (${id}@${version}) and ${marketJson} (${declaration?.id}@${declaration?.version})`,
    );
  }

  if (published.has(key)) {
    process.stderr.write(`Skipping already-published assembled package ${id}@${version}\n`);
    return;
  }

  const slot = String(index + 1).padStart(3, "0");
  process.stdout.write(`${slot}\t${id}\t${version}\t${marketJson}\t${assembleScript}\t${JSON.stringify(extraArgs)}\n`);
});
NODE

  while IFS=$'\t' read -r slot id version market_json assemble_script args_json; do
    [[ -z "$slot" ]] && continue
    local pkg_dir="$staging_dir/_assembled/${slot}"
    mkdir -p "$pkg_dir"
    cp "$REPO_ROOT/$market_json" "$pkg_dir/market.json"
    local extra_args=()
    if [[ -n "${args_json:-}" && "$args_json" != "[]" ]]; then
      while IFS= read -r -d '' arg; do
        extra_args+=("$arg")
      done < <(node -e 'for (const a of JSON.parse(process.argv[1])) process.stdout.write(a + "\0");' "$args_json")
    fi
    echo "=== Assembling ${id}@${version} via ${assemble_script} ==="
    EXPECTED_VERSION="$version" \
      EXPECTED_PACKAGE_ID="$id" \
      ONTOPLATO_PRODUCT_DIR="$PRODUCT_DIR" \
      ONTOPLATO_CORE_STAMP_FILE="$WORK_DIR/core-installed.stamp" \
      bash "$REPO_ROOT/$assemble_script" ${extra_args[@]+"${extra_args[@]}"} "$pkg_dir/payload"
    if [[ ! -d "$pkg_dir/payload" || -z "$(ls -A "$pkg_dir/payload" 2>/dev/null)" ]]; then
      echo "[error] Assembly script did not produce a non-empty payload directory for ${id}@${version}" >&2
      exit 1
    fi
  done < "$pending_tsv"
}

run_stage() {
  local staging_packages_dir="$WORK_DIR/packages"
  load_previous_index "$WORK_DIR/previous.json"
  checkout_product_repo
  prepare_staging_packages "$WORK_DIR/previous.json" "$staging_packages_dir"
  install_product_cli

  echo "=== Running market-cli stage ==="
  market stage \
    --source public \
    --packages "$staging_packages_dir" \
    --previous "$WORK_DIR/previous.json" \
    --changes "$CHANGES_FILE" \
    --out-dir "$WORK_DIR/staged" > "$WORK_DIR/stage.json"
  cat "$WORK_DIR/stage.json"
}

run_validate() {
  run_stage
  echo "=== Market validation succeeded (candidate index not published) ==="
}

ensure_release_tag() {
  local tag="$1"
  local commit_sha="$2"
  local remote_tag
  remote_tag="$(timeout "$HTTP_MAX_TIME" git -C "$REPO_ROOT" \
    -c http.lowSpeedLimit=1024 \
    -c "http.lowSpeedTime=${HTTP_CONNECT_TIMEOUT}" \
    ls-remote --tags origin "refs/tags/${tag}")"
  if [[ -n "$remote_tag" ]]; then
    echo "=== Tag ${tag} already exists on origin; reusing existing tag ==="
    return
  fi

  echo "=== Tagging ${tag} at ${commit_sha} ==="
  if git -C "$REPO_ROOT" rev-parse -q --verify "refs/tags/${tag}" >/dev/null 2>&1; then
    git -C "$REPO_ROOT" tag -f "$tag" "$commit_sha"
  else
    git -C "$REPO_ROOT" tag "$tag" "$commit_sha"
  fi
  git -C "$REPO_ROOT" push origin "refs/tags/${tag}"
}

ensure_published_release() {
  local tag="$1"
  local id="$2"
  local version="$3"
  local pkg_zip="$4"
  local commit_sha="$5"
  local err_file="$6"
  local release_json=""

  if release_json="$(gh release view "$tag" --repo "$REPO_SLUG" --json isDraft,assets 2>"$err_file")"; then
    local is_draft
    is_draft="$(node -e 'process.stdout.write(String(Boolean(JSON.parse(process.argv[1]).isDraft)))' "$release_json")"
    if [[ "$is_draft" == "true" ]]; then
      echo "=== Resuming draft Release ${tag} for ${id}@${version} ==="
      gh release upload "$tag" "$pkg_zip" --repo "$REPO_SLUG" --clobber
      gh release edit "$tag" --repo "$REPO_SLUG" --draft=false --latest=false
    else
      echo "=== Release ${tag} for ${id}@${version} is already published; skipping upload and verifying download ==="
    fi
    return
  fi

  local err_text
  err_text="$(cat "$err_file")"
  if [[ "$err_text" != *"release not found"* && "$err_text" != *"Not Found"* ]]; then
    echo "[error] Failed to inspect Release ${tag}: ${err_text}" >&2
    exit 1
  fi

  echo "=== Creating and publishing Release ${tag} for ${id}@${version} ==="
  gh release create "$tag" \
    --repo "$REPO_SLUG" \
    --draft \
    --verify-tag \
    --latest=false \
    --title "${id}@${version}" \
    --notes "Public OntoPlato market artifact for \`${id}@${version}\` (commit \`${commit_sha}\`)."
  gh release upload "$tag" "$pkg_zip" --repo "$REPO_SLUG" --clobber
  gh release edit "$tag" --repo "$REPO_SLUG" --draft=false --latest=false
}

run_publish() {
  if [[ -z "$COMMIT_SHA" ]]; then
    echo "[error] publish requires --commit <sha>" >&2
    exit 1
  fi

  run_stage

  local has_changes
  has_changes="$(node -e 'process.stdout.write(String(JSON.parse(require("node:fs").readFileSync(process.argv[1], "utf8")).hasChanges))' "$WORK_DIR/stage.json")"
  if [[ "$has_changes" != "true" ]]; then
    echo "Market index is already up to date; nothing to publish."
    exit 0
  fi

  local rel_idx=0
  while IFS=$'\t' read -r id version artifact_path; do
    [[ -z "$id" ]] && continue
    rel_idx=$((rel_idx + 1))
    local tag="${artifact_path%%/*}"
    local pkg_zip="$WORK_DIR/staged/artifacts/${artifact_path}"

    ensure_release_tag "$tag" "$COMMIT_SHA"
    ensure_published_release "$tag" "$id" "$version" "$pkg_zip" "$COMMIT_SHA" "$WORK_DIR/release-view-${rel_idx}.err"

    local download_url="https://github.com/${REPO_SLUG}/releases/download/${artifact_path}"
    local downloaded_zip="$WORK_DIR/downloaded-${rel_idx}.zip"
    echo "=== curl GET ${download_url} ==="
    curl -fsSL \
      --retry 3 --retry-delay 2 \
      --connect-timeout "$HTTP_CONNECT_TIMEOUT" \
      --max-time "$HTTP_MAX_TIME" \
      "$download_url" -o "$downloaded_zip"
    market verify-download \
      --source public \
      --index "$WORK_DIR/staged/index.json" \
      --id "$id" \
      --version "$version" \
      --package "$downloaded_zip"
  done < "$WORK_DIR/staged/artifacts.tsv"

  echo "=== Updating market-index branch ==="
  git_fetch_with_timeout "$REPO_ROOT" "$REPO_URL" market-index
  git -C "$REPO_ROOT" worktree add --detach "$INDEX_WORKTREE" FETCH_HEAD
  cp "$WORK_DIR/staged/index.json" "$INDEX_WORKTREE/index.json"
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
