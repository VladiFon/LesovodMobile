set -eu
python queue-lab/serve.py > "$RUNNER_TEMP/queue-server.log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
adb install -r queue-lab/build/outputs/apk/debug/*.apk
adb install -r queue-lab/build/outputs/apk/androidTest/debug/*.apk
curl --retry 30 --retry-connrefused --retry-delay 1 -fsS http://127.0.0.1:18091/api/health
for phase in offline lost retry; do
  adb shell am force-stop test.queue
  if [ "$phase" = lost ]; then adb reverse tcp:18092 tcp:18092; fi
  adb shell am instrument -w -e phase "$phase" test.queue.test/androidx.test.runner.AndroidJUnitRunner | tee result.txt
  grep -F 'OK (1 test)' result.txt
done
curl -fsS http://127.0.0.1:18092/check | grep ONE_REPORT_ONE_PHOTO
