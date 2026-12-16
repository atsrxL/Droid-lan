#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out=build
mkdir -p "$out/tools"
# Pin the data set and its license. Only domain suffixes are used, never upstream addresses.
cnBase=https://raw.githubusercontent.com/felixonmars/dnsmasq-china-list/b44ef0e836079f8064f0ba2e2e23839659795c8a
pinnedAsset(){
  local url=$1 digest=$2 target=$3
  if ! echo "$digest  $target" | sha256sum --check --status 2>/dev/null; then
    curl -fsSL --retry 2 --max-time 45 "$url" -o "$target.tmp"
    echo "$digest  $target.tmp" | sha256sum --check -
    mv "$target.tmp" "$target"
  fi
}
pinnedAsset "$cnBase/accelerated-domains.china.conf" 446b9989e451ed1ca9c3d5d78cb8bc7081aa594cd8c255ec4c53c066bbd50582 "$out/tools/accelerated-domains.china.conf"
pinnedAsset "$cnBase/LICENSE" f9e00539c44942d94e3c6d20f0c90e63e810ea181b10f16a252c93e4ea5cefd7 "$out/tools/cn-domains-LICENSE"
awk -F/ '$1=="server=" {print tolower($2)}' "$out/tools/accelerated-domains.china.conf" | gzip -9n > "$out/tools/domestic.gz"
cp "$out/tools/domestic.gz" native/route/data/domestic.gz
cnRoutes=https://raw.githubusercontent.com/misakaio/chnroutes2/6d22b0e9b0322e54b340b819a07f036713961d36
gfwBase=https://raw.githubusercontent.com/gfwlist/gfwlist/5916fc6c4f7e6766908e6463495fadd3f3ade2c1
pinnedAsset "$cnRoutes/chnroutes.txt" 4a5a51f4051c5f4e5a36ba51b8fa806cab1ce7518f04f61c4891b2c9b2ce1563 "$out/tools/chnroutes.txt"
pinnedAsset "$gfwBase/gfwlist.txt" 5dc3df9e7102e5da6d77e9dd67e63f3ddefa28527755bb70938c3894e1369845 "$out/tools/gfwlist.b64"
pinnedAsset "$gfwBase/COPYING.txt" dc626520dcd53a22f727af3ee42c770e56c97a64fe3adb063799d8ab032fe551 "$out/tools/GFWList-COPYING.txt"
tr -d '[:space:]' < "$out/tools/gfwlist.b64" | base64 -d > "$out/tools/gfwlist.txt"
if [ "${1:-}" = --prepare-rules ]; then exit 0; fi
qr="$out/tools/zxing-core.jar"
pinnedAsset https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar 8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82 "$qr"
pinnedAsset https://raw.githubusercontent.com/zxing/zxing/zxing-3.5.3/LICENSE 3f62881f0566227a24b12e5a754cc79f39aaa94883038e95c94812e1f50af42f "$out/tools/ZXing-LICENSE.txt"
: "${SDK_PLATFORM:=$ANDROID_HOME/platforms/android-37.0/android.jar}"
: "${BUILD_TOOLS:=$ANDROID_HOME/build-tools/35.0.0}"
: "${CROSS:=aarch64-linux-gnu-}"
: "${KEYSTORE:=$HOME/.android/debug.keystore}"
: "${KEY_ALIAS:=androiddebugkey}"
export STORE_PASS="${STORE_PASS:-android}"
export KEY_PASS="${KEY_PASS:-$STORE_PASS}"
src=app/src/main
tools=wireguard-tools-1.0.20210914
mkdir -p out
if [ ! -f "$out/tools/$tools.tar.xz" ]; then
  curl -fLSs --retry 2 "https://git.zx2c4.com/wireguard-tools/snapshot/$tools.tar.xz" -o "$out/tools/$tools.tar.xz"
fi
echo "942ed32d1d6631932c82ff86c91ae8428d4c90bfec231a14ebdf6c29f068e60b  $out/tools/$tools.tar.xz" | sha256sum -c -
if [ ! -d "$out/tools/$tools" ]; then tar -xJf "$out/tools/$tools.tar.xz" -C "$out/tools"; fi
rm -rf "$out"/{classes,pack,assets,generated}
mkdir -p "$out"/{classes,pack/lib/arm64-v8a,assets,generated}
cc -std=c11 -O2 -Wall -Wextra -Werror native/vxlan.c -o "$out/vxtest"
"$out/vxtest" --selftest
"${CROSS}gcc" -O2 -Wall -Wextra -Werror -std=c11 -static -s native/vxlan.c -o "$out/pack/lib/arm64-v8a/libvxlan.so"
make -s -C "$out/tools/$tools/src" -j4 CC="${CROSS}gcc" LDFLAGS="-static -s" wg
cp "$out/tools/$tools/src/wg" "$out/pack/lib/arm64-v8a/libwg.so"
cp "$out/tools/$tools/COPYING" "$out/assets/WireGuard-COPYING.txt"
cp "$src"/assets/* "$out/assets/"
cp "$out/tools/cn-domains-LICENSE" "$out/assets/cn-domains-LICENSE.txt"
cp "$out/tools/ZXing-LICENSE.txt" "$out/assets/"
cp native/route/data/NOTICE "$out/assets/cn-domains-NOTICE.txt"
(
  cd native/route
  go test -mod=readonly ./...
  CGO_ENABLED=0 go build -mod=readonly -o ../../build/policy-test .
  CGO_ENABLED=0 GOARCH=arm64 GOOS=linux go build -mod=readonly -trimpath -ldflags="-s -w" -o ../../build/pack/lib/arm64-v8a/libdroute.so .
  goRoot=$(go env GOROOT)
  license="$goRoot/LICENSE"
  if [ ! -f "$license" ]; then
    license="$goRoot/../../share/doc/golang-$(go env GOVERSION | cut -d. -f1-2 | sed 's/^go//')-go/copyright"
  fi
  cp "$license" ../../build/assets/Go-LICENSE.txt
  for mod in github.com/miekg/dns github.com/vishvananda/netlink github.com/vishvananda/netns golang.org/x/net golang.org/x/sys; do
    cp "$(go list -m -f '{{.Dir}}' "$mod")/LICENSE" "../../build/assets/${mod//\//-}-LICENSE.txt"
  done
)
"$out/policy-test" --check white < "$out/tools/chnroutes.txt"
"$out/policy-test" --check black < "$out/tools/gfwlist.txt"
cp "$out/tools"/{chnroutes.txt,gfwlist.txt,GFWList-COPYING.txt} "$out/assets/"
"$BUILD_TOOLS/aapt2" compile --dir "$src/res" -o "$out/resources.zip"
"$BUILD_TOOLS/aapt2" link -o "$out/base.apk" -I "$SDK_PLATFORM" --manifest "$src/AndroidManifest.xml" -A "$out/assets" --java "$out/generated" "$out/resources.zip"
find "$src/java" "$out/generated" -name '*.java' > "$out/sources"
javac -encoding UTF-8 --release 8 -classpath "$SDK_PLATFORM:$qr" -d "$out/classes" @"$out/sources"
jar cf "$out/classes.jar" -C "$out/classes" .
"$BUILD_TOOLS/d8" --min-api 33 --lib "$SDK_PLATFORM" --output "$out/pack" "$out/classes.jar" "$qr"
(cd "$out/pack" && jar uf ../base.apk classes.dex lib)
"$BUILD_TOOLS/zipalign" -f 4 "$out/base.apk" "$out/aligned.apk"
if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -keystore "$KEYSTORE" -storepass:env STORE_PASS -alias "$KEY_ALIAS" -keypass:env KEY_PASS -dname CN=DroidLAN -keyalg RSA -keysize 2048 -validity 10000
fi
"$BUILD_TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" --ks-pass env:STORE_PASS --key-pass env:KEY_PASS --out out/DroidLAN.apk "$out/aligned.apk"
"$BUILD_TOOLS/apksigner" verify --verbose out/DroidLAN.apk
sha256sum out/DroidLAN.apk
