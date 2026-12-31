#!/usr/bin/env bash
# Builds build/Owlbit.apk (ARM64). OWLBIT_ABI=x86_64 builds build/Owlbit-x86_64.apk (emulators, Chromebooks).
#
# Needs: JDK 17+, Python 3, curl, unzip, and the Android build tools (aapt2, d8, zipalign, apksigner) on PATH.
# The native runtime (Bun, the OpenCode engine, ripgrep, ICU, ONNX Runtime, the speech bridge) is downloaded as a
# pinned release asset (see runtime.lock). On an ARM64 phone with the matching Termux packages installed,
# tools/pack.py rebuilds it from those packages instead.
set -euo pipefail
cd "$(dirname "$0")"
PY=${PYTHON:-python3}
mkdir -p build/tools build/classes build/dex libs
abi=${OWLBIT_ABI:-arm64-v8a}
case "$abi" in
    arm64-v8a) runtime=build/native.zip; apk=build/Owlbit.apk ;;
    x86_64) runtime=build/native-x86_64.zip; apk=build/Owlbit-x86_64.apk ;;
    *) echo "Unsupported ABI: $abi" >&2; exit 1 ;;
esac

sdk="$PWD/build/tools/android.jar"
if ! test -s "$sdk"; then
    curl -fsSL --retry 3 https://dl.google.com/android/repository/platform-36_r02.zip -o build/tools/platform.zip
    echo '37607369a28c5b640b3a7998868d45898ebcb777565a0e85f9acf36f29631d2e  build/tools/platform.zip' | sha256sum -c -
    unzip -p build/tools/platform.zip '*/android.jar' > "$sdk"
    rm build/tools/platform.zip
fi

# ONNX Runtime Java API (MIT), used by the reply voice.
ort=1.32.0
if ! test -s "libs/onnxruntime-android-$ort.jar"; then
    curl -fsSL --retry 3 "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/$ort/onnxruntime-android-$ort.aar" -o build/tools/ort.aar
    unzip -p build/tools/ort.aar classes.jar > "libs/onnxruntime-android-$ort.jar"
    if test -n "${PREFIX:-}" && test -d "$PREFIX/lib/opencode"; then
        mkdir -p build/lib/arm64-v8a
        unzip -o -j build/tools/ort.aar 'jni/arm64-v8a/*' -d build/lib/arm64-v8a
        rm -f build/native.zip
    fi
    rm build/tools/ort.aar
fi

# Native runtime
if test "$abi" = arm64-v8a && test -n "${PREFIX:-}" && test -d "$PREFIX/lib/opencode"; then
    if ! test -f build/assets/revision.txt || test tools/pack.py -nt build/assets/revision.txt; then
        $PY tools/pack.py
    fi
    if ! test -f build/native.zip || test build/assets/revision.txt -nt build/native.zip; then
        $PY - <<'PY'
from pathlib import Path
import zipfile
with zipfile.ZipFile('build/native.zip','w',zipfile.ZIP_DEFLATED,compresslevel=4) as z:
    for folder in ['lib','assets']:
        for f in Path('build',folder).rglob('*'):
            if f.is_file(): z.write(f,f.relative_to('build'),zipfile.ZIP_STORED if f.suffix=='.zip' else zipfile.ZIP_DEFLATED)
PY
    fi
elif ! test -f "$runtime"; then
    . ./runtime.lock
    url=$RUNTIME_URL sum=$RUNTIME_SHA256
    if test "$abi" = x86_64; then url=$RUNTIME_X86_64_URL sum=$RUNTIME_X86_64_SHA256; fi
    curl -fsSL --retry 3 "$url" -o "$runtime.part"
    echo "$sum  $runtime.part" | sha256sum -c -
    mv "$runtime.part" "$runtime"
fi

# Lightpanda (AGPL-3.0): the agent's headless browser, the unmodified upstream static binary shipped as a separate
# program in lib/<abi>/liblightpanda.so (source: https://github.com/lightpanda-io/browser, licenses/lightpanda.txt).
lpv=1.0.11
case "$abi" in
    arm64-v8a) lpa=aarch64 lps=268c9038ea8cdc0764a1fd55bbaa036bc22fed42722f7a948cfcaa3af4c9130b ;;
    x86_64) lpa=x86_64 lps=4ca13ed80b1c0d5b144405874e17561bc3fac99ed2d8d64458ebc2d591f2e42e ;;
esac
mkdir -p build/tools
lp=build/tools/lightpanda-$lpv-$lpa
if ! test -s "$lp"; then
    curl -fsSL --retry 3 "https://github.com/lightpanda-io/browser/releases/download/$lpv/lightpanda-$lpa-linux-musl" -o "$lp.part"
    echo "$lps  $lp.part" | sha256sum -c -
    mv "$lp.part" "$lp"
fi
export LP_BIN="$lp" LP_ABI="$abi"

# Signing key: $OWLBIT_KEYSTORE / $OWLBIT_KEYSTORE_PASSWORD_FILE, else a local key created on first build.
# APKs signed with a different key can't update an installed copy.
umask 077
key=${OWLBIT_KEYSTORE:-$HOME/.local/share/owlbit-signing/owlbit.p12}
password=${OWLBIT_KEYSTORE_PASSWORD_FILE:-$(dirname "$key")/password}
alias=${OWLBIT_KEY_ALIAS:-pocket}
if ! test -f "$key"; then
    mkdir -p "$(dirname "$key")"
    test -s "$password" || $PY -c 'import secrets;print(secrets.token_hex(32))' > "$password"
    keytool -genkeypair -storetype PKCS12 -keystore "$key" -storepass:file "$password" -alias "$alias" \
        -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Owlbit local build'
fi
umask 022

rm -rf build/classes build/dex
mkdir -p build/classes build/dex
cp AndroidManifest.xml build/AndroidManifest.xml
aapt2 compile --dir res -o build/res.zip
aapt2 link -I "$sdk" --manifest build/AndroidManifest.xml -o build/base.apk build/res.zip
jars=$(for j in libs/*.jar; do printf ':%s' "$PWD/$j"; done)
javac -encoding UTF-8 --release 8 -Xlint:-options -classpath "$sdk$jars" -d build/classes $(find src -name '*.java')
d8 --min-api 29 --lib "$sdk" --output build/dex $(find build/classes -name '*.class') libs/*.jar
cp "$runtime" build/unsigned.apk
$PY - <<'PY'
import os, zipfile
with zipfile.ZipFile('build/unsigned.apk','a') as z, zipfile.ZipFile('build/base.apk') as base:
    for f in base.infolist(): z.writestr(f, base.read(f))
    z.write('build/dex/classes.dex','classes.dex',zipfile.ZIP_DEFLATED)
    z.write(os.environ['LP_BIN'],'lib/'+os.environ['LP_ABI']+'/liblightpanda.so',zipfile.ZIP_DEFLATED)
    have = set(z.namelist())
    for f in sorted(os.listdir('licenses')):
        if 'assets/licenses/'+f not in have: z.write('licenses/'+f,'assets/licenses/'+f,zipfile.ZIP_DEFLATED)
PY
zipalign -f -p 4 build/unsigned.apk build/aligned.apk
apksigner sign --ks "$key" --ks-pass "file:$password" --ks-key-alias "$alias" --out "$apk" build/aligned.apk
apksigner verify "$apk"
rm -f build/unsigned.apk build/aligned.apk "$apk.idsig"
ls -lh "$apk"
