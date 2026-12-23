#!/usr/bin/env bash
# Checks a built APK and prints its version.
#
#   check-apk.sh <apk> [SHA-256 of the signing certificate it must carry]
#
# Fails if the APK can't be read, asks for the INTERNET permission, does not name the app's
# Application class, has no version or, when a certificate is given, is not signed with it. In
# GitHub Actions the version becomes the step's "version" output.
set -euo pipefail

APK="$1"
EXPECTED_CERT="${2:-}"
TOOLS=$(ls -d "${ANDROID_HOME:?ANDROID_HOME is not set}"/build-tools/*/ | sort -V | tail -1)

PERMISSIONS=$("${TOOLS}aapt2" dump permissions "$APK")
echo "$PERMISSIONS"
# A readable APK lists its package first. Without that line nothing was checked.
if ! grep -q '^package: ' <<<"$PERMISSIONS"; then
  echo "::error::Could not read the permissions of ${APK}."
  exit 1
fi
# The app promises that nothing leaves the phone, so it must not be able to use the network.
if grep -qF "name='android.permission.INTERNET'" <<<"$PERMISSIONS"; then
  echo "::error::${APK} asks for the INTERNET permission."
  exit 1
fi

# The app's Application class is what keeps the activity log on storage. Without it in the
# manifest nothing else fails: the log is just gone at every restart.
MANIFEST=$("${TOOLS}aapt2" dump xmltree --file AndroidManifest.xml "$APK")
if ! grep -qF '="io.github.adagioburner.facesecurity.FaceSecurityApp"' <<<"$MANIFEST"; then
  echo "::error::${APK} does not name FaceSecurityApp as its Application class."
  exit 1
fi

BADGING=$("${TOOLS}aapt2" dump badging "$APK")
VERSION=$(sed -n "s/.* versionName='\([^']*\)'.*/\1/p" <<<"$BADGING" | head -1)
if [ -z "$VERSION" ]; then
  echo "::error::Could not read the version of ${APK}."
  exit 1
fi
echo "Version: ${VERSION}"

if [ -n "$EXPECTED_CERT" ]; then
  CERTS=$("${TOOLS}apksigner" verify --print-certs "$APK")
  if ! grep -qiF "certificate SHA-256 digest: ${EXPECTED_CERT}" <<<"$CERTS"; then
    echo "::error::${APK} is not signed with the expected release key."
    exit 1
  fi
  echo "Signed with the expected release key."
fi

if [ -n "${GITHUB_OUTPUT:-}" ]; then
  echo "version=${VERSION}" >> "$GITHUB_OUTPUT"
fi
