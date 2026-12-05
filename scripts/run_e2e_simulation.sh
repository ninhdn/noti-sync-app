#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORKER_DIR="$ROOT_DIR/backend-worker"
ANDROID_DIR="$ROOT_DIR/android-app"
WRANGLER_LOG="/tmp/notisync_wrangler_e2e.log"
WRANGLER_PID=""

cleanup() {
  if [[ -n "$WRANGLER_PID" ]]; then
    pkill -P "$WRANGLER_PID" 2>/dev/null || true
    kill "$WRANGLER_PID" 2>/dev/null || true
    wait "$WRANGLER_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

echo "============================================================"
echo "1/6 Backend Worker Typecheck & Vitest Unit Tests"
echo "============================================================"
(cd "$WORKER_DIR" && npm run typecheck && npm test)

echo "============================================================"
echo "2/6 Starting Local Cloudflare Worker (wrangler dev :8787)"
echo "============================================================"
(
  cd "$WORKER_DIR"
  npx wrangler dev --port 8787 --local --inspector-port 0 \
    --var FCM_ENDPOINT_OVERRIDE:http://127.0.0.1:8788/fcm/send \
    --var FCM_OAUTH_ENDPOINT_OVERRIDE:http://127.0.0.1:8788/oauth/token \
    --var FCM_PROJECT_ID:noti-sync-sim \
    --var FCM_CLIENT_EMAIL:sim@noti-sync-sim.iam.gserviceaccount.com \
    --var FCM_PRIVATE_KEY:TEST_BYPASS \
    >"$WRANGLER_LOG" 2>&1
) &
WRANGLER_PID=$!

for i in $(seq 1 40); do
  if curl -sf http://127.0.0.1:8787/health >/dev/null 2>&1; then
    echo "wrangler dev is healthy on http://127.0.0.1:8787"
    break
  fi
  if ! kill -0 "$WRANGLER_PID" 2>/dev/null; then
    echo "wrangler dev exited unexpectedly:"
    cat "$WRANGLER_LOG"
    exit 1
  fi
  sleep 0.5
done

if ! curl -sf http://127.0.0.1:8787/health >/dev/null 2>&1; then
  echo "Timed out waiting for wrangler dev:"
  cat "$WRANGLER_LOG"
  exit 1
fi

echo "============================================================"
echo "3/6 Live Dual-Phone Simulation (Node <-> Cloudflare Worker)"
echo "============================================================"
node "$ROOT_DIR/scripts/simulate_dual_phone.mjs"

echo "============================================================"
echo "4/6 Android Kotlin E2E Tests against Live Cloudflare Worker"
echo "============================================================"
(
  cd "$ANDROID_DIR"
  ./gradlew :app:testDebugUnitTest --rerun --no-daemon \
    -Dnotisync.liveServerUrl=http://127.0.0.1:8787 \
    -Dnotisync.mockFcmPort=8788
)

echo "============================================================"
echo "5/6 Android Standalone Unit & Embedded E2E Tests"
echo "============================================================"
(
  cd "$ANDROID_DIR"
  ./gradlew :app:testDebugUnitTest --rerun --no-daemon
)

echo "============================================================"
echo "6/6 Building & Verifying Debug + Signed Release APKs"
echo "============================================================"
(
  cd "$ANDROID_DIR"
  ./gradlew assembleDebug assembleRelease --no-daemon
)

RELEASE_APK="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"
DEBUG_APK="$ANDROID_DIR/app/build/outputs/apk/debug/app-debug.apk"
ANDROID_SDK_DIR="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}"
BUILD_TOOLS_DIR="$(ls -d "$ANDROID_SDK_DIR/build-tools/"* 2>/dev/null | sort -V | tail -n 1 || true)"

if [[ -n "$BUILD_TOOLS_DIR" && -x "$BUILD_TOOLS_DIR/aapt2" ]]; then
  APK_TO_INSPECT="$RELEASE_APK"
  if [[ ! -f "$APK_TO_INSPECT" ]]; then
    APK_TO_INSPECT="$DEBUG_APK"
  fi
  if [[ -f "$APK_TO_INSPECT" ]]; then
    "$BUILD_TOOLS_DIR/aapt2" dump badging "$APK_TO_INSPECT" | grep -E "package:|sdkVersion:|targetSdkVersion:|uses-permission:" || true
  fi
  if [[ -f "$ANDROID_DIR/keystore/noti-sync-release.jks" && -f "$RELEASE_APK" && -x "$BUILD_TOOLS_DIR/apksigner" ]]; then
    "$BUILD_TOOLS_DIR/apksigner" verify --verbose "$RELEASE_APK"
  else
    echo "Release keystore not present; skipping apksigner verify."
  fi
fi

echo "============================================================"
echo "ALL SIMULATIONS, E2E TESTS, AND RELEASE APK CHECKS PASSED!"
echo "============================================================"
