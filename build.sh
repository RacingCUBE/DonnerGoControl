#!/bin/sh
# Builds DonnerGoControl.apk without Gradle: javac -> d8 -> aapt2 -> zipalign -> apksigner.
# Run from Git Bash:  sh /c/DonnerGoAndroid/build.sh [install]
set -e
ROOT=/c/DonnerGoAndroid
JDK="/c/AndroidBuild/jdk-17.0.21.1+2"
BT=/c/AndroidBuild/sdk/build-tools/34.0.0
JAR="C:/AndroidBuild/sdk/platforms/android-34/android.jar"
ADB=/c/Android/platform-tools/adb.exe
export JAVA_HOME="C:/AndroidBuild/jdk-17.0.21.1+2"
export PATH="$JDK/bin:$PATH"
cd "$ROOT"

rm -rf out && mkdir -p out/classes out/dex

echo "1/5 javac"
javac -encoding UTF-8 -source 11 -target 11 -Xlint:-options -classpath "$JAR" -d out/classes $(find src -name '*.java')

echo "2/5 d8"
"$BT/d8.bat" --release --min-api 23 --lib "$JAR" --output out/dex $(find out/classes -name '*.class')

echo "3/5 aapt2 link"
"$BT/aapt2.exe" compile --dir res -o out/res.zip
"$BT/aapt2.exe" link -o out/base.apk -I "$JAR" --manifest AndroidManifest.xml out/res.zip
(cd out/dex && jar uf0M ../base.apk classes.dex 2>/dev/null || "$JDK/bin/jar" uf ../base.apk classes.dex)

echo "4/5 zipalign"
"$BT/zipalign.exe" -f 4 out/base.apk out/aligned.apk

echo "5/5 sign"
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Donner Go Control" >/dev/null
"$BT/apksigner.bat" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
    --out DonnerGoControl.apk out/aligned.apk
echo "Built $ROOT/DonnerGoControl.apk"

if [ "$1" = "install" ]; then
    "$ADB" install -r DonnerGoControl.apk
fi
