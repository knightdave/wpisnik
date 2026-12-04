#!/usr/bin/env bash
# Usage: check-apk-permissions.sh <aapt2> <apk>
# Wpisnik requires INTERNET. The spec also allows ACCESS_NETWORK_STATE, POST_NOTIFICATIONS,
# WAKE_LOCK, RECEIVE_BOOT_COMPLETED and FOREGROUND_SERVICE, plus AndroidX's app-private
# signature permission that guards non-exported dynamic receivers. Nothing else is allowed,
# including ACCESS_LOCAL_NETWORK. Every requesting tag counts (uses-permission,
# uses-permission-sdk-23, ...). Fails closed: any line it cannot parse fails, and
# it passes only after INTERNET was positively recognised.
set -euo pipefail
dump="$("$1" dump permissions "$2")"
internet=0
bad=""
while IFS= read -r line; do
    case "$line" in
    "package: "* | "permission: "*) continue ;;
    uses-permission*)
        name=$(printf '%s\n' "$line" | sed -n "s/^uses-permission[a-z0-9-]*: name='\([^']*\)'.*/\1/p")
        case "$name" in
        android.permission.INTERNET)
            case "$line" in
                "uses-permission: name='android.permission.INTERNET'"|"uses-permission-sdk-23: name='android.permission.INTERNET'")
                    internet=1 ;;
            esac ;;
        android.permission.ACCESS_NETWORK_STATE | android.permission.WAKE_LOCK | android.permission.RECEIVE_BOOT_COMPLETED) ;;
        android.permission.POST_NOTIFICATIONS | android.permission.FOREGROUND_SERVICE) ;;
        pl.rycerz.wpisnik.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION) ;;
        "") bad="$bad
unparsable: $line" ;;
        *) bad="$bad
disallowed: $name" ;;
        esac
        ;;
    *) bad="$bad
unparsable: $line" ;;
    esac
done <<END
$dump
END
[ "$internet" -eq 1 ] || bad="$bad
missing: android.permission.INTERNET"
if [ -n "$bad" ]; then
    echo "Permission check failed for $2:$bad" >&2
    exit 1
fi
# aapt2 omits some SDK and feature conditions from its permission summary.
# Read the compiled manifest to confirm that at least one request is unconditional.
analyzer=$(command -v apkanalyzer) || analyzer="${ANDROID_HOME:?}/cmdline-tools/latest/bin/apkanalyzer"
"$analyzer" manifest print "$2" | python3 -I -c '
import sys
import xml.etree.ElementTree as ET

manifest = ET.parse(sys.stdin.buffer).getroot()
name = "{http://schemas.android.com/apk/res/android}name"
request_tags = {"uses-permission", "uses-permission-sdk-23"}
if manifest.tag != "manifest" or not any(
    request.tag in request_tags and len(request) == 0
    and request.attrib == {name: "android.permission.INTERNET"}
    for request in manifest
):
    sys.exit("Packaged manifest lacks an unconditional INTERNET request")
'
echo "Permissions OK:"
printf '%s\n' "$dump"
