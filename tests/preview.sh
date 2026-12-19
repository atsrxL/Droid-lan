#!/usr/bin/env bash
# Run in a separate build workspace with the same Android toolchain as build.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
# A fresh source copy keeps removed Java and Go files out of repeat builds.
mkdir -p build/preview/{build/tools,out}
work=$(mktemp -d "$PWD/build/preview-src.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
cp -R app native build.sh "$work/"
cd "$work"
ln -s ../preview/build build
ln -s ../preview/out out
cp ../tools/{wireguard-tools-*.tar.xz,zxing-core.jar,ZXing-LICENSE.txt} build/tools/
f=app/src/main/java/net/droidlan/MainActivity.java
sed -i -e 's/if(profile.publicKey().isEmpty())generate();/preview();/' -e '$d' "$f"
grep -Fq 'preview();' "$f"
cat ../../tests/Preview.java.inc >> "$f"
echo '}' >> "$f"
sed -i 's/net.droidlan/net.droidlan.preview/g' app/src/main/java/net/droidlan/*.java app/src/main/AndroidManifest.xml
./build.sh
