set -eu
adb install -r queue-lab/build/outputs/apk/debug/*.apk
adb install -r queue-lab/build/outputs/apk/androidTest/debug/*.apk
for phase in write read; do
  adb shell am force-stop test.queue
  adb shell am instrument -w -e phase "$phase" test.queue.test/androidx.test.runner.AndroidJUnitRunner | tee result.txt
  grep -F 'OK (1 test)' result.txt
done
