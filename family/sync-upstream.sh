#!/usr/bin/env bash
# Keep the family fork synced with NuvioMedia/NuvioTV releases.
#
# Daily (nuvio-family-sync.timer): when family is built on a stable tag, track upstream's
# latest stable release; when built on a prerelease (e.g. 1.2.0-beta.7), track the highest
# semver upstream release (prerelease or stable) so it follows betas and promotes cleanly
# to stable without ever downgrading. Deterministic, no AI. Success is silent. Any failure,
# and the day upstream ships the Continue Watching prefetch itself (our commit drops out of
# the rebase), wakes Sev in $SEV_CONVERSATION through sevd's /v1/wake.
#
# Never call a pay-per-token model from here or from anything this wakes (Venice, Gateway
# keys, DeepSeek API, any key in ~/assistant/.secrets); conflict fixes go to a subscription
# worker (Token Pass DeepSeek first).
#
# Usage: sync-upstream.sh [--tag X.Y.Z[-beta.N]] [--dry-run] [--test-failure]
#   --tag           pretend upstream's target release is this tag (testing)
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

semver_cmp() { # prints -1, 0, or 1 comparing $1 vs $2
  python3 -I - "$1" "$2" <<'PY'
import re, sys
def parse(v):
    m = re.match(r'^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+.*)?$', v.strip())
    if not m:
        raise SystemExit(2)
    core = (int(m.group(1)), int(m.group(2)), int(m.group(3)))
    pre = m.group(4)
    if not pre:
        return (core, 1, ())
    parts = tuple((0, int(p)) if p.isdigit() else (1, p) for p in pre.split('.'))
    return (core, 0, parts)
a, b = parse(sys.argv[1]), parse(sys.argv[2])
print(-1 if a < b else (1 if a > b else 0))
PY
}

# 1. Work clone (separate from any dev checkout) — inspect current base first so we know
# whether family is tracking stable or prereleases.
if [[ ! -d "$REPO/.git" ]]; then
  git clone -q "git@github.com:$FORK.git" "$REPO"
  git -C "$REPO" remote add upstream "git@github.com:$UPSTREAM.git"
fi
cd "$REPO"
git rebase --abort >/dev/null 2>&1 || true
retry git fetch -q origin || fail "git fetch origin failed"
# All upstream tags: the previous upstream tag marks where the family commits start.
retry git fetch -q --tags upstream || fail "git fetch upstream failed"
git checkout -q -B "$BRANCH" "origin/$BRANCH"
git reset -q --hard "origin/$BRANCH"
remote_tip="$(git rev-parse HEAD)"   # exact lease for the force-push

base="$(git describe --tags --abbrev=0 --match '[0-9]*.[0-9]*.[0-9]*' --exclude '*+*' HEAD)"
echo "family is built on: $base"

# 2. Pick upstream target release.
if [[ -n "$tag_override" ]]; then
  tag="$tag_override"
elif [[ "$base" == *-* ]]; then
  # On a prerelease track: pick the highest non-draft semver release (beta or stable) so we
  # follow betas and promote seamlessly when stable ships.
  upstream_rels="$(retry gh api "repos/$UPSTREAM/releases?per_page=20")" || fail "could not read upstream releases"
  tag="$(python3 -I -c '
import json, re, sys
def key(v):
    m = re.match(r"^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$", v.strip())
    if not m:
        return None
    core = (int(m.group(1)), int(m.group(2)), int(m.group(3)))
    pre = m.group(4)
    if not pre:
        return (core, 1, ())
    parts = tuple((0, int(p)) if p.isdigit() else (1, p) for p in pre.split("."))
    return (core, 0, parts)
rels = json.load(sys.stdin)
cands = []
for r in rels:
    if r.get("draft"):
        continue
    t = r.get("tag_name") or ""
    k = key(t)
    if k is not None:
        cands.append((k, t))
if not cands:
    raise SystemExit(1)
print(max(cands)[1])
' <<<"$upstream_rels")" || fail "could not parse upstream releases"
else
  tag="$(retry gh api "repos/$UPSTREAM/releases/latest" --jq .tag_name)" || fail "could not read upstream's latest release"
fi
[[ "$tag" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]] || fail "upstream release tag '$tag' is not a valid semver tag"
echo "upstream target release: $tag"

cmp="$(semver_cmp "$tag" "$base")" || fail "could not compare semver '$tag' vs '$base'"
if [[ "$cmp" == "-1" ]]; then
  echo "family base $base is already newer than upstream target $tag; skipping"
  exit 0
fi

git rev-parse -q --verify "refs/tags/$tag" >/dev/null || fail "upstream tag $tag not found"

released() {
  local tags
  tags="$(gh release list -R "$FORK" -L 100 --json tagName,isDraft --jq '.[] | select(.isDraft|not) | .tagName')" || return 1
  grep -qE "^${1//./\\.}\+family\.[0-9]+$" <<<"$tags"
}

check_latest_release() { # the release the updater sees must be <tag>+family.<n> with every APK
  local endpoint names asset fork_rels
  if [[ "$tag" == *-* ]]; then
    fork_rels="$(retry gh api "repos/$FORK/releases?per_page=20")" || fail "could not read fork releases"
    latest="$(python3 -I -c '
import json, re, sys
prefix = re.escape(sys.argv[1]) + r"\+family\.(\d+)$"
best = None
for r in json.load(sys.stdin):
    if r.get("draft"):
        continue
    t = r.get("tag_name") or ""
    m = re.match(prefix, t)
    if m:
        rev = int(m.group(1))
        if best is None or rev > best[0]:
            best = (rev, t)
if best is None:
    raise SystemExit(1)
print(best[1])
' "$tag" <<<"$fork_rels")" || fail "could not find a non-draft fork release matching $tag+family.<n>"
    endpoint="repos/$FORK/releases/tags/${latest//+/%2B}"
  else
    latest="$(gh api "repos/$FORK/releases/latest" --jq .tag_name)" || fail "could not read the fork's latest release"
    [[ "$latest" =~ ^${tag//./\\.}\+family\.[0-9]+$ ]] || fail "fork latest release is '$latest', expected $tag+family.<n>"
    endpoint="repos/$FORK/releases/latest"
  fi
  names="$(gh api "$endpoint" --jq '.assets[] | select(.size > 10000000) | .name')"
  for asset in "${ASSETS[@]}"; do
    grep -qxF "$asset" <<<"$names" || fail "release $latest is missing $asset"
  done
}

# A prefetch-shipped notice survives a failed build: it is sent once a release is verified.
PENDING="$STATE/prefetch-upstream.pending"

if [[ "$base" == "$tag" ]]; then
  if released "$tag"; then
    check_latest_release
    echo "up to date ($latest)"
    [[ -f "$PENDING" ]] || exit 0
  fi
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
  if [[ -n "$dropped" ]]; then echo "dropped as empty: $dropped"; fi
  if ((dry_run)); then echo "dry run: not pushing"; exit 0; fi
  if grep -qxF "$PREFETCH_SUBJECT" <<<"$dropped"; then echo "$tag" > "$PENDING"; fi
  git push -q --force-with-lease="$BRANCH:$remote_tip" origin "$BRANCH" || fail "push of rebased $BRANCH failed"
fi
((dry_run)) && { echo "dry run: not building"; exit 0; }

# 4. Build and publish, then wait for exactly that run (dispatched after $since, on the commit just pushed).
head_sha="$(git rev-parse HEAD)"
if [[ -f "$PENDING" ]] && released "$tag"; then
  : # release already verified above; only the pending notice is left
else
  since="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  gh workflow run "$WORKFLOW" -R "$FORK" --ref "$BRANCH" -f mode=release || fail "could not start the $WORKFLOW run"
  run=""
  for _ in $(seq 1 30); do
    sleep 10
    run="$(gh run list -R "$FORK" --workflow "$WORKFLOW" --branch "$BRANCH" --event workflow_dispatch -L 5 \
      --json databaseId,createdAt,headSha --jq "[.[] | select(.createdAt >= \"$since\" and .headSha == \"$head_sha\")] | last | .databaseId // empty")"
    [[ -n "$run" ]] && break
  done
  [[ -n "$run" ]] || fail "the $WORKFLOW run did not show up"
  echo "watching run https://github.com/$FORK/actions/runs/$run"
  # Bounded below the unit's 2 h TimeoutStartSec so a hung build still ends in a failure wake.
  timeout 100m gh run watch "$run" -R "$FORK" --exit-status --interval 60 >/dev/null ||
    fail "build run https://github.com/$FORK/actions/runs/$run failed or ran over 100 min"

  # 5. The release the updater will see.
  check_latest_release
  echo "published $latest with ${#ASSETS[@]} APKs"
fi

if [[ -f "$PENDING" ]]; then
  trap - ERR
  tag="$(cat "$PENDING")"
  wake_sev "nuvio-family-prefetch-upstream-$tag" "nuvio-family-sync: upstream $tag already contains our Continue Watching prefetch (the commit '$PREFETCH_SUBJECT' became empty on rebase). $latest is built and published. Time to plan switching the TVs back to official Nuvio (see ~/assistant/notes/nuvio-fork.md)." && rm -f "$PENDING"
fi
