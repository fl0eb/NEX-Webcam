#!/bin/sh
# build.sh: builds the kernel modules, runs the tests and builds build/Webcam.apk
# Needs: arm-none-eabi-gcc, JDK, aapt, zipalign, apksigner on PATH, JAVA_HOME,
#        ANDROID_JAR (android.jar of API 23), R8_JAR (r8.jar, for d8), and ./linux (see prepare-kernel.sh) or KERNEL_DIR.
# TEST_ACCESS=1 builds a version that lets the computer run root commands on the camera over USB. Never pass it on.
set -e
cd "$(dirname "$0")"
top=$PWD kernel=${KERNEL_DIR:-$PWD/linux} key=${KEYSTORE:-$PWD/debug.keystore}
[ -f "$ANDROID_JAR" ] && [ -f "$R8_JAR" ] || { echo "Set ANDROID_JAR and R8_JAR."; exit 1; }
[ -f "$kernel/include/linux/utsrelease.h" ] || { echo "Run prepare-kernel.sh first."; exit 1; }
rm -rf build
mkdir -p build/kernel build/stubs build/classes build/test build/dex build/assets

cp -r kernel/. build/kernel/
cp app/assets/* build/assets/
for m in usbg_uvc previewmem poke replug; do
	make -C "$kernel" ARCH=arm CROSS_COMPILE=arm-none-eabi- LOCALVERSION=-alp_nl M="$top/build/kernel/$m" TEST_ACCESS=$TEST_ACCESS modules
	arm-none-eabi-strip --strip-debug build/kernel/$m/$m.ko
	cp build/kernel/$m/$m.ko build/assets/
done

cd app
javac --release 8 -nowarn -classpath "$ANDROID_JAR" -d ../build/stubs $(find stubs -name '*.java')
javac --release 8 -nowarn -classpath "$ANDROID_JAR:../build/stubs" -d ../build/classes $(find src -name '*.java')
S=src/io/github/fl0eb/nexwebcam
javac -d ../build/test $S/FrameStats.java $S/TestLog.java $S/Exposure.java $S/Settings.java test/*.java
for t in FrameStatsTest ExposureTest SettingsTest; do java -Djava.awt.headless=true -cp ../build/test io.github.fl0eb.nexwebcam.$t; done
java -cp "$R8_JAR" com.android.tools.r8.D8 --release --min-api 10 --lib "$ANDROID_JAR" --classpath ../build/stubs \
	--output ../build/dex $(find ../build/classes -name '*.class')
sh jni/build.sh "$top/build/jni"
aapt package -f -M AndroidManifest.xml -S res -A ../build/assets -I "$ANDROID_JAR" -F ../build/unaligned.apk
cd ../build
(cd dex && aapt add ../unaligned.apk classes.dex >/dev/null)
(cd jni && aapt add ../unaligned.apk lib/armeabi/libwebcamsetup.so >/dev/null)
zipalign -f 4 unaligned.apk aligned.apk
[ -f "$key" ] || keytool -genkeypair -keystore "$key" -storepass android -keypass android -alias key -keyalg RSA \
	-sigalg SHA1withRSA -keysize 2048 -validity 10000 -dname CN=NEX-Webcam
apksigner sign --ks "$key" --ks-pass pass:android --v1-signing-enabled true --v2-signing-enabled false \
	--v3-signing-enabled false --min-sdk-version 10 --out Webcam.apk aligned.apk
echo "built build/Webcam.apk"
