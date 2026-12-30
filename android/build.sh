#!/usr/bin/env bash
# Build manual do BlueTube em Kotlin (sem Gradle).
# Requer JDK 17 e Android SDK (build-tools 34 + platform android-34) e
# Kotlin — ajuste JAVA_HOME/ANDROID_HOME/KOTLIN_HOME se necessário.
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-C:/Program Files/Eclipse Adoptium/jdk-17.0.21.10002-hotspot}"
export ANDROID_HOME="${ANDROID_HOME:-C:/Android}"
if [ -z "${KOTLIN_HOME:-}" ]; then
  KOTLIN_HOME="C:/Android/kotlin/kotlinc"
fi
BT="$ANDROID_HOME/build-tools/34.0.0"
PLATFORM="$ANDROID_HOME/platforms/android-34/android.jar"
KOTLINC="$KOTLIN_HOME/bin/kotlinc"
KOTLIN_STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
export PATH="$JAVA_HOME/bin:$PATH"

rm -rf build && mkdir -p build/compiled build/classes build/dex build/gen

echo "== aapt2 compile =="
"$BT/aapt2" compile --dir res -o build/compiled/res.zip

echo "== aapt2 link =="
"$BT/aapt2" link -o build/app-unsigned.apk \
  -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 26 --target-sdk-version 34 \
  build/compiled/res.zip

echo "== javac (R.java) =="
find build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -classpath "$PLATFORM" \
  -d build/classes @build/sources.txt

echo "== kotlinc =="
# shellcheck disable=SC2046
"$KOTLINC" -jvm-target 1.8 -language-version 1.9 -api-version 1.9 -classpath "$PLATFORM;build/classes" \
  -d build/classes $(find src -name '*.kt')

echo "== R8 (encolhe classes + kotlin-stdlib; APK leve) =="
cat > build/keep.pro <<'KEEP'
-keep class com.bluetube.app.** { *; }
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
# sem isso o R8 remove as anotacoes e o WebView injeta o objeto
# BlueTube VAZIO (window.BlueTube existe mas sem nenhum metodo)
-keepattributes *Annotation*
-dontwarn **
KEEP
# shellcheck disable=SC2046
java -cp "$ANDROID_HOME/cmdline-tools/latest/lib/r8.jar" com.android.tools.r8.R8 \
  --release --min-api 26 --lib "$PLATFORM" --pg-conf build/keep.pro \
  --output build/dex $(find build/classes -name '*.class') "$KOTLIN_STDLIB"

echo "== empacotar dex =="
(cd build/dex && jar uf ../app-unsigned.apk classes*.dex)

echo "== zipalign =="
"$BT/zipalign" -f 4 build/app-unsigned.apk build/app-aligned.apk

echo "== assinar =="
# A keystore fica FORA do Git (ver .gitignore). Nunca publique este arquivo.
# Senha da keystore fica em .keystore-pass (fora do Git).
KS_PASS="$(cat .keystore-pass 2>/dev/null || true)"
if [ ! -f bluetube.keystore ]; then
  if [ -z "$KS_PASS" ]; then
    KS_PASS="$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')"
    echo "$KS_PASS" > .keystore-pass
  fi
  keytool -genkeypair -keystore bluetube.keystore -alias bluetube \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=BlueTube, O=Diego, C=BR"
fi
"$BT/apksigner.bat" sign --ks bluetube.keystore \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out BlueTube.apk build/app-aligned.apk

"$BT/apksigner.bat" verify --verbose BlueTube.apk
"$BT/aapt2" dump badging BlueTube.apk | head -20
ls -lh BlueTube.apk
echo "OK: BlueTube.apk"
