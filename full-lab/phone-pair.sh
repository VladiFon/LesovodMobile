#!/usr/bin/env bash
# Запустить из корня проверенной ветки на одноразовом облачном стенде.
set -euo pipefail
umask 077
base=7723494e206be5dd77e3ba3884b52b9cfc50ed38
git merge-base --is-ancestor "$base" HEAD
out=$(mktemp -d "$PWD/../phone-pair.XXXXXX")
lab=$(mktemp -d)
trap 'rm -rf -- "$lab"' EXIT
export ANDROID_USER_HOME="$lab/.android" ANDROID_SDK_HOME="$lab"
export JAVA_TOOL_OPTIONS="-Duser.home=$lab"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
tools="$ANDROID_HOME/build-tools/34.0.0"
for n in 39 40; do
  ref=$base
  if [ "$n" = 40 ]; then ref=HEAD; fi
  mkdir "$lab/$n"
  git archive "$ref" app/src/main app/build.gradle.kts build.gradle.kts gradle.properties settings.gradle.kts | tar -x -C "$lab/$n"
  (
    cd "$lab/$n"
    test ! -e keystore
    sed -i '/include(":kubaturnik")/d' settings.gradle.kts
    sed -i '/^    signingConfigs {/,/^    }/d; /applicationId =/a\        applicationIdSuffix = ".lab"
      s/versionCode = 39/versionCode = '"$n"'/' app/build.gradle.kts
    if grep -Eq 'storeFile|storePassword|keyPassword' app/build.gradle.kts; then exit 1; fi
    sed -i '/INSTALL_PACKAGES/d; s/android:allowBackup="true"/android:allowBackup="false"/' app/src/main/AndroidManifest.xml
    sed -i 's/>Лесовод</>Лесовод LAB '"$n"'</' app/src/main/res/values/strings.xml
    cfg=app/src/main/java/com/lesovod/mobile/data/network/ServerConfig.kt
    sed -i 's@const val DEFAULT_OSNOVNOY = .*@const val DEFAULT_OSNOVNOY = "http://127.0.0.1:18092/"@
      /val rewriteInterceptor = Interceptor { chain ->/a\        if (osnovnoy != DEFAULT_OSNOVNOY || _active.value != DEFAULT_OSNOVNOY || zapasnoy != null || chain.request().url.host != "lesovod.server") throw IOException("Только стенд USB")
    ' "$cfg"
    grep -q 'Только стенд USB' "$cfg"
    gradle --stacktrace --offline --no-daemon --max-workers 2 :app:assembleDebug
    apk="$out/Lab-$n.apk"
    cp app/build/outputs/apk/debug/app-debug.apk "$apk"
    "$tools/aapt" dump badging "$apk" >badging
    grep -F "package: name='com.lesovod.mobile.lab' versionCode='$n'" badging
    "$tools/apksigner" verify --print-certs "$apk" | grep 'certificate SHA-256 digest:' > "$lab/$n.cert"
  )
done
cmp "$lab/39.cert" "$lab/40.cert"
(cd "$out" && sha256sum *.apk > SHA256SUMS)
echo "Готово $out"
