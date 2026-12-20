set -eu
root=$PWD
for path in old .; do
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
 cp "$root/full-lab/Probe.kt" app/src/androidTest/java/lab/
 if [ "$path" = . ]; then sed -i 's/versionCode = 39/versionCode = 40/' app/build.gradle.kts; fi
 gradle :app:assembleDebug :app:assembleDebugAndroidTest :kubaturnik:assembleDebug
 )
done
