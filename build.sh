#!/bin/zsh
# Builds Wall Panel Companion without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#
# Needs a JDK 17 and the Android SDK (platform 30 + build-tools 34.0.0), e.g. on macOS:
#   brew install openjdk@17 android-commandlinetools
#   sdkmanager --sdk_root=$HOME/Library/Android/sdk "platforms;android-30" "build-tools;34.0.0"
#
# The APK is signed with app/release.keystore, created on the first build. Keep it: Android only
# installs an update signed with the same key.
set -e
cd "$(dirname "$0")"
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}
export PATH=$JAVA_HOME/bin:$PATH
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
BT=$SDK/build-tools/34.0.0
JAR=$SDK/platforms/android-30/android.jar
VER=$(sed -n 's/.*VERSION = "\(.*\)".*/\1/p' app/src/com/charlie/wallpanel/BuildInfo.java)
CODE=$(echo $VER | awk -F. '{print $1*10000+$2*100+$3}')
KS=app/release.keystore
KS_PASS=${KS_PASS:-wallpanel}

rm -rf build && mkdir -p build/classes build/dex dist
$BT/aapt2 link -o build/base.apk -I $JAR --manifest app/AndroidManifest.xml \
  --min-sdk-version 30 --target-sdk-version 30 --version-code $CODE --version-name $VER
javac -source 8 -target 8 -bootclasspath $JAR:$BT/core-lambda-stubs.jar -classpath $JAR \
  -Xlint:-options -encoding UTF-8 -d build/classes $(find app/src -name '*.java')
$BT/d8 --min-api 30 --lib $JAR --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -q ../base.apk classes.dex)
$BT/zipalign -f -p 4 build/base.apk build/aligned.apk

[[ -f $KS ]] || keytool -genkeypair -keystore $KS -storepass $KS_PASS -keypass $KS_PASS \
  -alias wallpanel -keyalg RSA -keysize 2048 -validity 20000 -dname "CN=Wall Panel Companion" >/dev/null
# No v4 signature: with a .idsig next to the APK, adb installs incrementally (incfs), and this
# panel's kernel panics remounting incfs at boot (docs/HARDWARE.md).
$BT/apksigner sign --v4-signing-enabled false --ks $KS --ks-pass pass:$KS_PASS --out dist/wallpanel-$VER.apk build/aligned.apk
echo "built dist/wallpanel-$VER.apk ($(stat -f %z dist/wallpanel-$VER.apk) bytes)"
