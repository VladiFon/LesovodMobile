set -euo pipefail
adb shell svc wifi disable
adb shell svc data disable
adb shell settings put global airplane_mode_on 1
pkg=com.lesovod.mobile.lab
phase(){
  adb shell am force-stop "$pkg"
  adb shell am instrument -w -e phase "$1" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee probe.log
  grep -F 'OK (1 test)' probe.log
  echo "PASS $1"
}
install(){
  adb install -r "$1"/app/build/outputs/apk/debug/*.apk
  adb install -r "$1"/app/build/outputs/apk/androidTest/debug/*.apk
}
screen(){
  adb shell am start -W -n "$1.lab/$1.MainActivity" | grep 'Status: ok'
  sleep 5
  adb shell pidof "$1.lab"
}
install old
phase seed
phase old
adb shell am force-stop "$pkg"
install .
phase upgrade
phase other
phase back
screen com.lesovod.mobile
test "$pkg" = com.lesovod.mobile.lab
adb shell pm clear "$pkg" | grep Success
phase seed
phase fresh
phase restart
adb install kubaturnik/build/outputs/apk/debug/*.apk
screen com.lesovod.kubaturnik
