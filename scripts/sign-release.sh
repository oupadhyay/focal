#!/usr/bin/env bash
# Re-signs release APKs with the private Focal release key and the key history that lets Android
# install them over copies signed with the public dev key.
#
# Usage: scripts/sign-release.sh <apk>...
# Needs: APKSIGNER (path to apksigner or apksigner.jar), FOCAL_RELEASE_KEYSTORE (path to the .jks),
#        FOCAL_RELEASE_KEYSTORE_PASSWORD.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
RELEASE_CERT_SHA256="eafb09527274364b0270e90045982330d298d0a769a1bd9443cabb49003826ab"
: "${APKSIGNER:?}" "${FOCAL_RELEASE_KEYSTORE:?}" "${FOCAL_RELEASE_KEYSTORE_PASSWORD:?}"
export FOCAL_RELEASE_KEYSTORE_PASSWORD

run_apksigner() {
  case "$APKSIGNER" in
    *.jar) java -jar "$APKSIGNER" "$@" ;;
    *) "$APKSIGNER" "$@" ;;
  esac
}

for APK in "$@"; do
  # The dev key signs first because it is the oldest entry in the key history. minSdk 29 means every
  # supported Android version reads the v3 signature, so rotation applies from API 28 onwards.
  run_apksigner sign \
    --lineage "$ROOT/app/focal-release.lineage" \
    --rotation-min-sdk-version 28 \
    --ks "$ROOT/app/focal-dev.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android \
    --next-signer \
    --ks "$FOCAL_RELEASE_KEYSTORE" --ks-key-alias focal-release \
    --ks-pass env:FOCAL_RELEASE_KEYSTORE_PASSWORD \
    "$APK"
  rm -f "$APK.idsig"
  CERTS="$(run_apksigner verify --print-certs "$APK")"
  if ! grep -q "certificate SHA-256 digest: $RELEASE_CERT_SHA256" <<<"$CERTS"; then
    echo "ERROR: $APK is not signed with the Focal release key" >&2
    exit 1
  fi
  echo "Signed with the Focal release key: $APK"
done
