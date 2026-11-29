#!/usr/bin/env bash
# Keep the family fork on NuvioMedia/NuvioTV's latest stable release.
#
# Daily (nuvio-family-sync.timer): ask GitHub for upstream's latest stable release; when the
# family branch is not built on it yet, rebase the family commits onto it, push, run the
# "Family release" workflow, wait for that run and check the published release assets.
# Deterministic, no AI. Success is silent. Any failure, and the day upstream ships the
# Continue Watching prefetch itself (our commit drops out of the rebase), wakes Sev in
# $SEV_CONVERSATION through sevd's /v1/wake.
#
# Never call a pay-per-token model from here or from anything this wakes (Venice, Gateway
# keys, DeepSeek API, any key in ~/assistant/.secrets); conflict fixes go to a subscription
# worker (Token Pass DeepSeek first).
#
# Usage: sync-upstream.sh [--tag X.Y.Z] [--dry-run] [--test-failure]
#   --tag           pretend upstream's latest stable is X.Y.Z (testing)
#   --dry-run       stop before pushing
#   --test-failure  send one clearly-labelled test wake and exit 1
set -euo pipefail

FORK=Brandon168/NuvioTV
UPSTREAM=NuvioMedia/NuvioTV
WORKFLOW=family-release.yml
BRANCH=family
PREFETCH_SUBJECT="Prefetch Continue Watching sources on focus"
SEV_CONVERSATION="${SEV_CONVERSATION:-app:app:brandon:wCrIXip0JqNu}"
STATE="${NUVIO_FAMILY_STATE:-$HOME/.local/state/nuvio-family}"
REPO="$STATE/repo"
LOG="$STATE/last-run.log"
ASSETS=(app-full-armeabi-v7a-release.apk app-full-arm64-v8a-release.apk app-full-x86-release.apk
  app-full-x86_64-release.apk app-full-universal-release.apk)

tag_override="" dry_run=0 test_failure=0
while (($#)); do
  case "$1" in
    --tag) tag_override="$2"; shift 2 ;;
    --dry-run) dry_run=1; shift ;;
    --test-failure) test_failure=1; shift ;;
    *) echo "unknown argument $1" >&2; exit 2 ;;
  esac
done

mkdir -p "$STATE"
exec > >(tee "$LOG") 2>&1
echo "nuvio-family-sync $(date -Is)"

wake_sev() { # wake_sev EVENT_ID TEXT   (NUVIO_FAMILY_NO_WAKE=1: print only, for tests)
  local event="$1" text="$2"
  if [[ -n "${NUVIO_FAMILY_NO_WAKE:-}" ]]; then echo "[no-wake] $event: $text"; return 0; fi
  python3 -I - "$SEV_CONVERSATION" "$event" "$text" <<'PY'
import json, os, sys, urllib.request
conversation, event, text = sys.argv[1:4]
cfg = json.load(open(os.path.expanduser("~/.config/sev/config.json")))
token_file = os.path.expanduser((cfg.get("cli") or {}).get("tokenFile") or "~/.config/sev/cli.token")
token = open(token_file).read().strip()
req = urllib.request.Request(
    f"http://127.0.0.1:{cfg.get('healthPort', 8786)}/v1/wake",
    data=json.dumps({"conversation": conversation, "text": text, "eventId": event}).encode(),
    headers={"authorization": f"Bearer {token}", "content-type": "application/json"},
    method="POST",
)
with urllib.request.urlopen(req, timeout=10) as r:
    print(f"woke Sev in {conversation}: HTTP {r.status}")
PY
}

fail() { # fail MESSAGE
  local msg="$1"
  echo "FAILED: $msg"
  wake_sev "nuvio-family-sync-$(date +%Y%m%dT%H%M%S)" "nuvio-family-sync failed: $msg

Fork https://github.com/$FORK (branch $BRANCH), log $LOG, clone $REPO.
Nothing was installed on any TV. Fix or decide, then rerun: systemctl --user start nuvio-family-sync.service
No pay-per-token models for this (Venice, Gateway keys, DeepSeek API); conflict fixes go to a subscription worker (Token Pass DeepSeek first). How it works: ~/assistant/notes/nuvio-fork.md" || echo "wake failed too"
  exit 1
}
trap 'fail "unexpected error at line $LINENO (exit $?)"' ERR

if ((test_failure)); then
  trap - ERR
  fail "TEST of the failure route (forced with --test-failure, nothing is wrong; no action needed)"
fi

retry() { local _; for _ in 1 2 3; do "$@" && return 0; sleep 30; done; return 1; }

# 1. Upstream's latest stable release (GitHub "Latest" excludes prereleases and drafts).
if [[ -n "$tag_override" ]]; then
  tag="$tag_override"
else
  tag="$(retry gh api "repos/$UPSTREAM/releases/latest" --jq .tag_name)" || fail "could not read upstream's latest release"
fi
[[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "upstream latest release tag '$tag' is not a stable X.Y.Z"
echo "upstream latest stable: $tag"

# 2. Work clone (separate from any dev checkout).
if [[ ! -d "$REPO/.git" ]]; then
  git clone -q "git@github.com:$FORK.git" "$REPO"
  git -C "$REPO" remote add upstream "git@github.com:$UPSTREAM.git"
fi
cd "$REPO"
git rebase --abort >/dev/null 2>&1 || true
retry git fetch -q origin || fail "git fetch origin failed"
retry git fetch -q upstream "refs/tags/$tag:refs/tags/$tag" || fail "upstream tag $tag not fetchable"
git checkout -q -B "$BRANCH" "origin/$BRANCH"
git reset -q --hard "origin/$BRANCH"

base="$(git describe --tags --abbrev=0 --match '[0-9]*.[0-9]*.[0-9]*' --exclude '*-*' --exclude '*+*' HEAD)"
echo "family is built on: $base"

released() { gh release list -R "$FORK" -L 100 --json tagName,isDraft --jq '.[] | select(.isDraft|not) | .tagName' |
  grep -qE "^${1//./\\.}\+family\.[0-9]+$"; }

if [[ "$base" == "$tag" ]]; then
  if released "$tag"; then echo "up to date"; exit 0; fi
  echo "family is on $tag but has no release yet: building"
else
  # 3. Rebase the family commits onto the new release.
  before="$(git log --format=%s "$base..HEAD")"
  if ! git rebase -q --onto "refs/tags/$tag" "$base" "$BRANCH"; then
    conflicts="$(git diff --name-only --diff-filter=U | tr '\n' ' ')"
    git rebase --abort || true
    fail "rebase of $BRANCH from $base onto $tag conflicts in: ${conflicts:-unknown files}"
  fi
  after="$(git log --format=%s "refs/tags/$tag..HEAD")"
  dropped="$(comm -23 <(sort <<<"$before") <(sort <<<"$after"))"
  echo "rebased onto $tag; commits: $(wc -l <<<"$after")"
  if grep -qxF "$PREFETCH_SUBJECT" <<<"$dropped"; then
    prefetch_gone=1
  else
    prefetch_gone=0
  fi
  if [[ -n "$dropped" ]]; then echo "dropped as empty: $dropped"; fi
  if ((dry_run)); then echo "dry run: not pushing"; exit 0; fi
  git push -q --force-with-lease="$BRANCH:origin/$BRANCH" origin "$BRANCH" || fail "push of rebased $BRANCH failed"
fi
((dry_run)) && { echo "dry run: not building"; exit 0; }

# 4. Build and publish, then wait for exactly that run.
since="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
gh workflow run "$WORKFLOW" -R "$FORK" --ref "$BRANCH" -f mode=release || fail "could not start the $WORKFLOW run"
run=""
for _ in $(seq 1 30); do
  sleep 10
  run="$(gh run list -R "$FORK" --workflow "$WORKFLOW" --branch "$BRANCH" --event workflow_dispatch -L 5 \
    --json databaseId,createdAt --jq "[.[] | select(.createdAt >= \"$since\")] | last | .databaseId // empty")"
  [[ -n "$run" ]] && break
done
[[ -n "$run" ]] || fail "the $WORKFLOW run did not show up"
echo "watching run https://github.com/$FORK/actions/runs/$run"
gh run watch "$run" -R "$FORK" --exit-status --interval 60 >/dev/null || fail "build run https://github.com/$FORK/actions/runs/$run failed"

# 5. The release the updater will see.
latest="$(gh api "repos/$FORK/releases/latest" --jq .tag_name)" || fail "could not read the fork's latest release"
[[ "$latest" =~ ^${tag//./\\.}\+family\.[0-9]+$ ]] || fail "fork latest release is '$latest', expected $tag+family.<n>"
names="$(gh api "repos/$FORK/releases/latest" --jq '.assets[] | select(.size > 10000000) | .name')"
for asset in "${ASSETS[@]}"; do
  grep -qxF "$asset" <<<"$names" || fail "release $latest is missing $asset"
done
echo "published $latest with ${#ASSETS[@]} APKs"

if ((${prefetch_gone:-0})); then
  trap - ERR
  wake_sev "nuvio-family-prefetch-upstream-$tag" "nuvio-family-sync: upstream $tag already contains our Continue Watching prefetch (the commit '$PREFETCH_SUBJECT' became empty on rebase). $latest is built and published. Time to plan switching the TVs back to official Nuvio (see ~/assistant/notes/nuvio-fork.md)." || true
fi
