#!/usr/bin/env bash
# Switch NuvioTV's app-health reporter on for one TV: send it the ingest key over adb.
# The key is read from a 0600 file on this host and piped to the device shell on stdin, so it
# never shows up in this host's argv, the terminal or a log. Clear it with KEY_FILE=/dev/null.
# Usage: family/app-health-key.sh <adb-serial> [package]   (default com.nuvio.tv; benchmark: com.nuvio.tv.debug)
# Exit 0 only when the app answers "stored" (or "cleared" when KEY_FILE is empty).
set -euo pipefail

serial=${1:?usage: app-health-key.sh <adb-serial> [package]}
pkg=${2:-com.nuvio.tv}
key_file=${KEY_FILE:-$HOME/assistant/.secrets/app-health/nuvio-tv.key}
component="$pkg/com.nuvio.tv.core.diagnostics.AppHealthKeyReceiver"

[[ $pkg =~ ^[A-Za-z0-9_.]+$ ]] || { echo "bad package name" >&2; exit 2; }
[[ -r $key_file ]] || { echo "cannot read key file $key_file" >&2; exit 2; }
# Keep the key and any ADB output that echoes it out of Bash traces.
set +x
key=$(tr -d '[:space:]' < "$key_file")
want=stored
if [[ -z $key ]]; then
  want=cleared
elif [[ ! $key =~ ^[0-9a-f]{64}$ ]]; then
  echo "key file is not 64 lowercase hex chars" >&2
  exit 2
fi

# -f 0x20 = FLAG_INCLUDE_STOPPED_PACKAGES, so a TV that never opened the app since install still gets it.
out=$(printf "am broadcast -a com.nuvio.tv.action.SET_APP_HEALTH_KEY -n '%s' -f 0x20 --es key '%s'; exit\n" \
  "$component" "$key" | adb -s "$serial" shell 2>&1) || true
unset key
# am prints e.g.: Broadcast completed: result=1, data="stored". Only that line is shown (no key in it).
result=$(grep -o 'Broadcast completed: result=[0-9-]*\(, data="[a-z]*"\)\?' <<<"$out" | tail -n1 || true)
echo "${result:-no broadcast result from $serial ($pkg installed? device online?)}"
if [[ $want == stored && $result == *'result=1, data="stored"'* ]]; then exit 0; fi
if [[ $want == cleared && $result == *'result=2, data="cleared"'* ]]; then exit 0; fi
exit 1
