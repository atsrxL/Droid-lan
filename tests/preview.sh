#!/usr/bin/env bash
# Run in a separate build workspace with the same Android toolchain as build.sh.
set -eu
mkdir -p build/preview
cp -R app native build.sh build/preview/
cd build/preview
mkdir -p build/tools
cp ../tools/*.tar.xz build/tools/
cp ../tools/zxing-core.jar build/tools/
cp ../tools/{*.txt,gfwlist.b64,accelerated-domains.china.conf,cn-domains-LICENSE} build/tools/
f=app/src/main/java/net/droidlan/MainActivity.java
sed -i -e 's/if(profile.publicKey().isEmpty())generate();/preview();/' -e '$d' "$f"
cat ../../tests/Preview.java.inc >> "$f"
echo '}' >> "$f"
sed -i 's/net.droidlan/net.droidlan.preview/g' app/src/main/java/net/droidlan/*.java app/src/main/AndroidManifest.xml
./build.sh
