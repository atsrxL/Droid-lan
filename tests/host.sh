#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
src=app/src/main/java/net/droidlan
json=${ANDROID_JSON_JAR:-/usr/share/java/com.android.json.jar}
out=build/host-tests
mkdir -p "$out"
javac --release 8 -Xlint:-options -cp "$json" -d "$out" tests/host/*.java \
    "$src"/{Profile,ProfileArchive,BackupCodec,RouterConfig,RouterSettings,RootPipe,HomeNetwork,HomePolicy,TrafficHistory}.java tests/{BackupCodecTest,RouterConfigTest}.java
for test in RouterConfigTest BackupCodecTest ProfileArchiveTest QuickCliTest HomeNetworkTest RootPipeTest TrafficHistoryTest; do
    java -cp "$out:$json" "net.droidlan.$test"
done
bash tests/lease.sh
