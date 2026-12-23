#!/bin/sh
# Prints the version of this push as KEY=value lines for GITHUB_ENV. The job that builds the APK and
# the job that signs and publishes it both ask here.
set -eu
name=$(if [ "$GITHUB_REF_TYPE" = tag ]; then echo "${GITHUB_REF_NAME#v}"; else "$(dirname "$0")/prerelease-name.sh" "$GITHUB_RUN_NUMBER"; fi)
[ "$GITHUB_REF_TYPE" = tag ] && tag=$GITHUB_REF_NAME || tag=pre-$GITHUB_RUN_NUMBER
echo "WPISNIK_VERSION_CODE=$GITHUB_RUN_NUMBER
WPISNIK_VERSION_NAME=$name
RELEASE_TAG=$tag"
