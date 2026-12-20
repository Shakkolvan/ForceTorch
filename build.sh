#!/usr/bin/env bash
# Builds ForceTorch.apk without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/35.0.0"
JAR="$SDK/platforms/android-35/android.jar"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdk/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"

rm -rf build && mkdir -p build/res build/gen build/classes build/dex

"$BT/aapt2" compile --dir res -o build/res/res.zip
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml \
    --min-sdk-version 26 --target-sdk-version 34 \
    --version-code 3 --version-name 1.2 \
    --java build/gen -o build/unsigned.apk build/res/res.zip

javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
    -bootclasspath "$JAR:$BT/core-lambda-stubs.jar" -d build/classes \
    $(find src build/gen -name '*.java')

"$BT/d8" --release --min-api 26 --lib "$JAR" --output build/dex \
    $(find build/classes -name '*.class')

python3 -c "import zipfile; zipfile.ZipFile('build/unsigned.apk', 'a', zipfile.ZIP_DEFLATED).write('build/dex/classes.dex', 'classes.dex')"
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

if [ ! -f signing.keystore ]; then
    keytool -genkeypair -keystore signing.keystore -storepass forcetorch -keypass forcetorch \
        -alias forcetorch -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Force Torch" >/dev/null
fi
"$BT/apksigner" sign --ks signing.keystore --ks-pass pass:forcetorch \
    --out ForceTorch.apk build/aligned.apk
"$BT/apksigner" verify ForceTorch.apk
echo "Built $(pwd)/ForceTorch.apk"
