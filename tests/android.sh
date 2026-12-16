#!/usr/bin/env bash
# Run after build.sh with JDK 21 and Maven. All fixtures stay outside the APK.
set -euo pipefail
cd "$(dirname "$0")/.."
# Robolectric 4.14 still links FingerprintManager, removed from the API 37 stubs.
# The APK itself is built against 37. Only the test harness uses the older stubs.
SDK_PLATFORM=${ANDROID_TEST_PLATFORM:-"$ANDROID_HOME/platforms/android-36/android.jar"}
work=${ANDROID_TEST_WORK:-"$PWD/build/android-tests"}
mkdir -p "$work"/{jars,bin,testclasses/com/android/tools}
mvn -q -B -ntp -f tests/android/pom.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies -DoutputDirectory="$work/jars"
for a in "$work"/jars/*.aar;do unzip -p "$a" classes.jar > "${a%.aar}-classes.jar";done
cat > "$work/testclasses/com/android/tools/test_config.properties" <<PROPERTIES
android_resource_apk=$PWD/build/base.apk
android_merged_manifest=$PWD/app/src/main/AndroidManifest.xml
android_custom_package=net.droidlan
PROPERTIES
javac -proc:none -cp "$SDK_PLATFORM:build/classes:build/tools/zxing-core.jar:$work/jars/*" -d "$work/testclasses" tests/host/DeviceKey.java tests/android/*.java
install -m 755 tests/android/fake-su "$work/bin/su"
export PATH="$work/bin:$PATH"
test "$(command -v su)" = "$work/bin/su"
DROIDLAN_TEST_SSID_FILE=$(mktemp "$work/ssid.XXXXXX")
export DROIDLAN_TEST_SSID_FILE
trap 'rm -f "$DROIDLAN_TEST_SSID_FILE" "$DROIDLAN_TEST_SSID_FILE.probe" "$DROIDLAN_TEST_SSID_FILE.local-probe" "$DROIDLAN_TEST_SSID_FILE.local-count"' EXIT
java -Xmx700m -Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2 \
    -cp "$work/testclasses:build/classes:build/tools/zxing-core.jar:$work/jars/*:$SDK_PLATFORM" org.junit.runner.JUnitCore net.droidlan.AppUpdateTest net.droidlan.HomeUiTest net.droidlan.TrafficUiTest net.droidlan.CanvasUiTest net.droidlan.LiveSettingsTest net.droidlan.LocalApTest
