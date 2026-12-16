#!/usr/bin/env bash
# Validate and publish OntoPlato public market packages using the pinned
# OntoPlato product repo's market-cli.
#
# Usage:
#   bash scripts/market.sh validate [--product-ref <sha-or-tag>] [--previous-index <path>]
#   bash scripts/market.sh publish --commit <sha> [--product-ref <sha-or-tag>] [--previous-index <path>]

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

prepare_product_cli() {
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

run_stage() {
  load_previous_index "$WORK_DIR/previous.json"
  prepare_product_cli

  echo "=== Running market-cli stage ==="
  market stage \
    --source public \
    --packages "$PACKAGES_ROOT" \
    --previous "$WORK_DIR/previous.json" \
    --publishers "$PUBLISHERS_FILE" \
    --changes "$CHANGES_FILE" \
    --out-dir "$WORK_DIR/staged" > "$WORK_DIR/stage.json"
  cat "$WORK_DIR/stage.json"
}

run_validate() {
  run_stage
  echo "=== Market validation succeeded (candidate index not published) ==="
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

    local download_url="https://github.com/${REPO_SLUG}/releases/download/${artifact_path}"
    local downloaded_zip="$WORK_DIR/downloaded-${rel_idx}.zip"
    echo "=== curl GET ${download_url} ==="
    curl -fsSL \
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
