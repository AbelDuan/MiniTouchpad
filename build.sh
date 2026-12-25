#!/usr/bin/env bash
# 迷你触控板离线构建（arm64 proot；工具链唯一真源 ~/.dsh/toolchain）
# aapt2(资源+清单) → javac(JDK17) → d8 → zip(dex) → zipalign → apksigner
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
. /root/.dsh/toolchain/env.sh

KS_DIR=$HERE/keystore
KS=$KS_DIR/minitp.jks
VCODE=65
VER=3.4.0
OUT=$HERE/build
SRC=$HERE/app/src/main
LIBS=$HERE/app/libs

rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/gen" "$OUT/java" "$OUT/dex" "$HERE/dist"

echo "== 1/7 manifest 副本（写入版本号）=="
python3 - "$HERE" "$VCODE" "$VER" <<'PY'
import sys,re
root,vc,ver=sys.argv[1],sys.argv[2],sys.argv[3]
s=open(root+'/app/src/main/AndroidManifest.xml').read()
# 独立 aapt2 需要 package 属性（AGP 用 namespace 省略了它）
s=s.replace('<manifest xmlns:android="http://schemas.android.com/apk/res/android">',
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.mitp.pad">',1)
s=re.sub(r'(android:versionCode=")[^"]*"',r'\g<1>'+vc+'"',s,count=1)
s=re.sub(r'(android:versionName=")[^"]*"',r'\g<1>'+ver+'"',s,count=1)
open(root+'/build/AndroidManifest.xml','w').write(s)
PY

echo "== 2/7 aapt2 compile =="
( cd "$HERE" && "$AAPT2" compile --dir ./app/src/main/res -o ./build/res.zip )

echo "== 3/7 aapt2 link（API 37 资源表，aapt2 2.20 原生支持）=="
( cd "$HERE" && "$AAPT2" link -o ./build/base.apk -I "$ANDROID_JAR" \
    --manifest ./build/AndroidManifest.xml -R ./build/res.zip \
    --auto-add-overlay --java ./build/gen \
    --min-sdk-version 26 --target-sdk-version 37 \
    --version-code "$VCODE" --version-name "$VER" )

echo "== 4/7 javac =="
find "$SRC/java" -name '*.java' > "$OUT/sources.txt"
echo "  sources: $(wc -l < "$OUT/sources.txt")"
"$JAVA_HOME/bin/javac" -nowarn -source 17 -target 17 -encoding UTF-8 \
    -classpath "$ANDROID_JAR:$OUT/gen:$LIBS/*" \
    -d "$OUT/java" @"$OUT/sources.txt"

echo "== 5/7 d8 =="
"$JAVA_HOME/bin/java" -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" \
    --output "$OUT/dex" $(find "$OUT/java" "$OUT/gen" -name '*.class') "$LIBS"/*.jar

echo "== 6/7 组装 APK =="
cp -f "$OUT/base.apk" "$OUT/app-unsigned.apk"
( cd "$OUT/dex" && zip -q -X "$OUT/app-unsigned.apk" $(ls classes*.dex) )
"$ZIPALIGN" -f -p 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"

echo "== 7/7 签名 =="
mkdir -p "$KS_DIR"
if [ ! -f "$KS" ]; then
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -alias minitp -keyalg RSA -keysize 2048 \
        -validity 10000 -storepass android -keypass android \
        -dname "CN=MiniTouchpad,O=LittleCodeSauce,C=CN" 2>/dev/null
fi
APK="$HERE/dist/MiniTouchpad-v$VER.apk"
"$JAVA_HOME/bin/java" -jar "$APKSIGNER_JAR" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --out "$APK" "$OUT/app-aligned.apk"
"$JAVA_HOME/bin/java" -jar "$APKSIGNER_JAR" verify "$APK" >/dev/null && echo "  签名校验通过"

echo
echo "产物：$APK"
ls -lh "$APK"
