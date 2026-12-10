#!/usr/bin/env bash
# Calls the sample's App Functions through the system service and checks the captured events.
# Needs a running API 37+ emulator.
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
PORT=8787
OUT=$(mktemp)
PKG=com.posthog.android.sample

python3 "$DIR/mock_server.py" "$PORT" "$OUT" &
trap 'kill $!' EXIT
adb reverse "tcp:$PORT" "tcp:$PORT"

call() {
    adb shell "cmd app_function execute-app-function --package $PKG --function '$1' --parameters '$2'" || true
}

install() {
    POSTHOG_HOST="http://127.0.0.1:$PORT" ./gradlew -q :posthog-samples:posthog-android-sample:installDebug "$@"
}

install
call "$PKG.appfunctions.BaseNotesAppFunctionService#createNote" '{"title":"e2e"}'
call "$PKG.appfunctions.BaseNotesAppFunctionService#deleteNote" '{"id":"missing"}'

install -PplatformAppFunctions=true
call platformEcho '{"message":"e2e"}'
call platformEcho '{"message":"fail"}'

sleep 5
python3 "$DIR/check_events.py" "$OUT"
