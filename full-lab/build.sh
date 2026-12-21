set -eu
root=$PWD
paths="old ."
if [ "${DELIVERY:-}" = yes ]; then paths=.; fi
for path in $paths; do
 (
 cd "$path"
 test ! -e keystore
 for m in app kubaturnik; do
   sed -i '/^    signingConfigs {/,/^    }/d; /applicationId =/a\        applicationIdSuffix = ".lab"
   /abiFilters/c\            abiFilters += "x86_64"
   ' "$m/build.gradle.kts"
   if grep -Eq 'storeFile|storePassword|keyPassword' "$m/build.gradle.kts"; then exit 1; fi
 done
 sed -i '/defaultConfig {/a\        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"' app/build.gradle.kts
 sed -i '/dependencies {/a\    androidTestImplementation("androidx.test:runner:1.6.2")\n    androidTestImplementation("androidx.test.ext:junit:1.2.1")' app/build.gradle.kts
 sed -i 's@const val DEFAULT_OSNOVNOY = .*@const val DEFAULT_OSNOVNOY = "http://127.0.0.1:18092/"@' app/src/main/java/com/lesovod/mobile/data/network/ServerConfig.kt
 mkdir -p app/src/androidTest/java/lab
 if [ "$path" = old ]; then
   # В старой версии нужны только создание сеанса и первичное сохранение.
   sed '/"upgrade" -> {/,/^            "fresh" -> send()/d' "$root/full-lab/Probe.kt" > app/src/androidTest/java/lab/Probe.kt
 else
   cp "$root/full-lab/Probe.kt" app/src/androidTest/java/lab/
 fi
 if [ "$path" = . ]; then sed -i 's/versionCode = 39/versionCode = 40/' app/build.gradle.kts; fi
 if [ "${DELIVERY:-}" = yes ]; then
   python full-lab/faults.py
   cp full-lab/Delivery.kt app/src/androidTest/java/lab/
   cp full-lab/Camera.kt app/src/androidTest/java/lab/
   sed -i '/<application/i\    <uses-permission android:name="android.permission.CAMERA" />' app/src/main/AndroidManifest.xml
   cat >>app/build.gradle.kts <<'GRADLE'

dependencies {
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
GRADLE
 fi
 gradle :app:assembleDebug :app:assembleDebugAndroidTest :kubaturnik:assembleDebug
 )
done
