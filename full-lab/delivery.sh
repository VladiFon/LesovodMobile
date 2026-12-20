set -euo pipefail
adb shell svc wifi disable
adb shell svc data disable
pkg=com.lesovod.mobile.lab
python queue-lab/serve.py > "$RUNNER_TEMP/lab.log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
adb install -r app/build/outputs/apk/debug/*.apk
adb install -r app/build/outputs/apk/androidTest/debug/*.apk
curl --retry 30 --retry-connrefused --retry-delay 1 -fsS http://127.0.0.1:18091/api/health
for phase in login click deliver; do
  adb shell am force-stop "$pkg"
  if [ "$phase" = click ]; then adb reverse --remove tcp:18092; else adb reverse tcp:18092 tcp:18091; fi
  adb shell am instrument -w -e class lab.Delivery -e phase "$phase" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee result.txt
  grep -F 'OK (1 test)' result.txt
  echo "PASS $phase"
done
curl -fsS http://127.0.0.1:18092/check-breakdown | grep ONE_BREAKDOWN_ONE_PHOTO
