#!/usr/bin/env bash
# Self-test for check-apk-permissions.sh using fake aapt2 outputs.
set -euo pipefail
check="$(cd "$(dirname "$0")" && pwd)/check-apk-permissions.sh"
tmp="$(mktemp -d)"
trap 'rm -f "$tmp"/fake && rmdir "$tmp"' EXIT
fail=0

# expect <want-exit> <name> <aapt2 output>
expect() {
    printf '#!/bin/sh\ncat <<"END"\n%s\nEND\n' "$3" > "$tmp/fake"
    chmod +x "$tmp/fake"
    if "$check" "$tmp/fake" test.apk > /dev/null 2>&1; then got=0; else got=1; fi
    if [ "$got" -eq "$1" ]; then echo "ok   $2"; else echo "FAIL $2 (exit $got, want $1)"; fail=1; fi
}

ok_all="package: pl.rycerz.wpisnik
uses-permission: name='android.permission.INTERNET'
uses-permission: name='android.permission.ACCESS_NETWORK_STATE'
uses-permission: name='android.permission.POST_NOTIFICATIONS'
uses-permission: name='android.permission.WAKE_LOCK'
uses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'
uses-permission: name='android.permission.FOREGROUND_SERVICE'
permission: pl.rycerz.wpisnik.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
uses-permission: name='pl.rycerz.wpisnik.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'"
expect 0 full-allowed-list "$ok_all"
expect 0 internet-only "uses-permission: name='android.permission.INTERNET'"
expect 1 capped-internet "uses-permission: name='android.permission.INTERNET' maxSdkVersion='32'"
expect 0 unrestricted-internet-after-capped "uses-permission: name='android.permission.INTERNET' maxSdkVersion='32'
uses-permission: name='android.permission.INTERNET'"
expect 0 unrestricted-sdk23-internet "uses-permission-sdk-23: name='android.permission.INTERNET'"
for p in ACCESS_LOCAL_NETWORK CAMERA READ_MEDIA_IMAGES READ_MEDIA_VISUAL_USER_SELECTED READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE \
         ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_MEDIA_LOCATION FOREGROUND_SERVICE_DATA_SYNC VIBRATE; do
    expect 1 "refuses-$p" "uses-permission: name='android.permission.INTERNET'
uses-permission: name='android.permission.$p'"
done
expect 1 camera-sdk-23 "uses-permission: name='android.permission.INTERNET'
uses-permission-sdk-23: name='android.permission.CAMERA'"
expect 1 other-apps-receiver "uses-permission: name='android.permission.INTERNET'
uses-permission: name='org.example.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'"
expect 1 no-internet "uses-permission: name='pl.rycerz.wpisnik.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'"
expect 1 empty "package: pl.rycerz.wpisnik"
expect 1 unparsable "uses-permission: name='android.permission.INTERNET'
uses-permission-something CAMERA"
expect 1 unknown-line "uses-permission: name='android.permission.INTERNET'
uses-library: name='foo'"

exit "$fail"
