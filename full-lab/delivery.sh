set -euo pipefail
adb shell svc wifi disable
adb shell svc data disable
adb shell pm list features | grep -F android.hardware.camera
pkg=com.lesovod.mobile.lab
python queue-lab/serve.py > "$RUNNER_TEMP/lab.log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
adb install -r app/build/outputs/apk/debug/*.apk
adb install -r app/build/outputs/apk/androidTest/debug/*.apk
curl --retry 30 --retry-connrefused --retry-delay 1 -fsS http://127.0.0.1:18091/api/health
probe(){
  adb shell am instrument -w -e class lab.Delivery -e phase "$1" -e count "${2:-0}" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee result.txt
  grep -F 'OK (1 test)' result.txt || return 1
  echo "PASS $1"
}
adb reverse tcp:18092 tcp:18091
probe login
failed=0
adb shell pm grant "$pkg" android.permission.ACCESS_COARSE_LOCATION
adb shell pm grant "$pkg" android.permission.ACCESS_FINE_LOCATION
probe report || failed=1
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
probe note || failed=1
adb shell pm grant "$pkg" android.permission.ACCESS_COARSE_LOCATION
adb shell pm grant "$pkg" android.permission.ACCESS_FINE_LOCATION
probe attendance || failed=1
test "$pkg" = com.lesovod.mobile.lab
adb shell pm clear "$pkg" | grep Success
probe login
curl -fsS http://127.0.0.1:18092/baseline
adb shell cmd connectivity airplane-mode enable
sleep 4
adb shell pm grant "$pkg" android.permission.CAMERA
adb reverse --remove tcp:18092
(
  for attempt in $(seq 1 60); do
    if adb shell run-as "$pkg" cat files/ready 2>/dev/null | grep -q yes; then
      adb reverse tcp:18092 tcp:18091
      adb shell cmd connectivity airplane-mode disable
      adb shell svc wifi enable
      adb shell svc data enable
      exit 0
    fi
    sleep 1
  done
  exit 1
) &
restore=$!
if probe click; then
  wait "$restore"
  curl -fsS http://127.0.0.1:18092/check-breakdown | grep ONE_BREAKDOWN_ONE_PHOTO && echo PASS_SERVER || failed=1
else
  failed=1
  wait "$restore" || true
fi
adb shell svc wifi disable
adb shell svc data disable
adb reverse --remove tcp:18092 || true
test "$pkg" = com.lesovod.mobile.lab
adb shell pm clear "$pkg" | grep Success
adb reverse tcp:18092 tcp:18091
probe login
adb reverse --remove tcp:18092
adb shell run-as "$pkg" mkdir -p files
count=0
for point in after_replace before_photo partial_photo synced_photo before_queue before_replace before_work; do
  adb shell "run-as $pkg sh -c 'echo $point > files/fault'"
  adb shell am instrument -w -e class lab.Delivery -e phase crash "$pkg.test/androidx.test.runner.AndroidJUnitRunner" >crash.log || true
  test "$(adb shell run-as "$pkg" cat files/hit | tr -d '\r')" = "$point"
  adb shell "run-as $pkg sh -c 'echo off > files/fault'"
  if [[ "$point" = after_replace || "$point" = before_work ]]; then count=$((count+1)); fi
  probe inspect "$count"
  echo "PASS $point"
done
exit "$failed"
