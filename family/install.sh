#!/usr/bin/env bash
# Install the daily upstream sync for the family fork (copies the script so a rebase of
# this checkout never changes it mid-run).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
install -D -m 0755 "$here/sync-upstream.sh" "$HOME/.local/share/nuvio-family/sync-upstream.sh"
install -D -m 0644 "$here/nuvio-family-sync.service" "$HOME/.config/systemd/user/nuvio-family-sync.service"
install -D -m 0644 "$here/nuvio-family-sync.timer" "$HOME/.config/systemd/user/nuvio-family-sync.timer"
systemctl --user daemon-reload
systemctl --user enable --now nuvio-family-sync.timer
systemctl --user list-timers nuvio-family-sync.timer --no-pager
