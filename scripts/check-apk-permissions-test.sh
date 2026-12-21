#!/usr/bin/env bash
# Self-test for check-apk-permissions.sh using compiled manifests and canned permission summaries.
set -euo pipefail
check="$(cd "$(dirname "$0")" && pwd)/check-apk-permissions.sh"
tmp="$(mktemp -d)"
trap 'find "$tmp" -depth -delete' EXIT
fail=0

# Build small APKs using the same platform and build tools as the app.
sdk=$("$(dirname "$check")/sdk-versions.sh")
platform=$(sed -n 's/^packages=.*platforms;\([^ ]*\) .*/\1/p' <<< "$sdk")
bt=$(sed -n 's/^build_tools=//p' <<< "$sdk")
aapt2="$ANDROID_HOME/build-tools/$bt/aapt2"
compile_fixture() {
    cat > "$tmp/AndroidManifest.xml" <<XML
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="test.permissions">
    <uses-sdk android:minSdkVersion="33"/>
    <$2 android:name="android.permission.INTERNET" $3/>
    <application/>
</manifest>
XML
    "$aapt2" link -I "$ANDROID_HOME/platforms/$platform/android.jar" \
        --manifest "$tmp/AndroidManifest.xml" -o "$tmp/$1.apk"
}
compile_fixture unrestricted uses-permission ""
compile_fixture minimum uses-permission 'android:minSdkVersion="35"'
compile_fixture feature uses-permission-sdk-23 'android:requiredFeature="android.hardware.camera"'
# expect <want-exit> <name> <aapt2 output>
expect() {
    printf '#!/bin/sh\ncat <<"END"\n%s\nEND\n' "$3" > "$tmp/fake"
    chmod +x "$tmp/fake"
    if "$check" "$tmp/fake" "$tmp/unrestricted.apk" > /dev/null 2>&1; then got=0; else got=1; fi
    if [ "$got" -eq "$1" ]; then echo "ok   $2"; else echo "FAIL $2 (exit $got, want $1)"; fail=1; fi
}

ok_all="package: pl.rycerz.wpisnik
uses-permission: name='android.permission.INTERNET'
uses-permission: name='android.permission.ACCESS_NETWORK_STATE'
uses-permission: name='android.permission.ACCESS_LOCAL_NETWORK'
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
for p in NEARBY_WIFI_DEVICES CAMERA READ_MEDIA_IMAGES READ_MEDIA_VISUAL_USER_SELECTED READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE \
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

"$check" "$aapt2" "$tmp/unrestricted.apk" > /dev/null
echo 'ok   compiled unrestricted INTERNET'
for fixture in minimum feature; do
    # Both summaries look unconditional. Only the compiled XML distinguishes these.
    "$aapt2" dump permissions "$tmp/$fixture.apk" > "$tmp/summary"
    grep -Eq "^uses-permission(-sdk-23)?: name='android.permission.INTERNET'$" "$tmp/summary"
    if "$check" "$aapt2" "$tmp/$fixture.apk" > "$tmp/result" 2>&1; then
        echo "FAIL compiled $fixture request accepted"; fail=1
    elif grep -Fxq 'Packaged manifest lacks an unconditional INTERNET request' "$tmp/result"; then
        echo "ok   compiled $fixture condition refused"
    else
        cat "$tmp/result" >&2; exit 1
    fi
done
exit "$fail"
