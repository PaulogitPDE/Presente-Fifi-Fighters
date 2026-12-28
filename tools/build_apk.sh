#!/usr/bin/env bash
# Monta o APK do Fifi Fighters (app Android): o jogo inteiro vai dentro do app, funciona sem internet.
# Uso: tools/build_apk.sh [versionCode] [versionName]
# Precisa do Android SDK (build-tools 36 e plataforma android-34) em $ANDROID_SDK (padrão /opt/android-sdk)
# e do JDK. A chave de assinatura fica em android/fifi.keystore, fora do git (uma cópia está no Google Drive
# do dono do jogo): use sempre a mesma, senão o celular não aceita instalar a versão nova por cima da antiga.
# Sem ela, o script cria uma chave nova (aí é preciso desinstalar o app antes de instalar o novo APK).
# A senha da chave vem de FIFI_KS_PASS.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_SDK:-/opt/android-sdk}"
BT="$SDK/bt36/android-16"       # build-tools 36 (a pasta do zip se chama assim); o d8 do 34 quebra com o javac 21
[ -d "$BT" ] || BT="$SDK/build-tools/36.0.0"
JAR="$SDK/android-34/android.jar"
[ -f "$JAR" ] || JAR="$SDK/platforms/android-34/android.jar"
VC="${1:-1}"; VN="${2:-1.0}"
OUT="$ROOT/build/apk"
rm -rf "$OUT"; mkdir -p "$OUT/assets/www" "$OUT/classes" "$OUT/dex"

# 1) o jogo (sem os sprites antigos, que o app não usa)
cd "$ROOT"
cp -r index.html controle.html controle.webmanifest css js "$OUT/assets/www/"
mkdir -p "$OUT/assets/www/assets"
for d in assets/*; do [ "$d" = assets/sprites ] || cp -r "$d" "$OUT/assets/www/assets/"; done
cp android/www/app.html "$OUT/assets/www/"

# 2) recursos e manifesto
"$BT/aapt2" compile --dir android/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$JAR" --manifest android/AndroidManifest.xml -A "$OUT/assets" \
  --min-sdk-version 24 --target-sdk-version 34 --version-code "$VC" --version-name "$VN" \
  -0 mp3 -0 png -0 jpg "$OUT/res.zip"

# 3) código
javac -nowarn -Xlint:-options -source 8 -target 8 -bootclasspath "$JAR" -classpath "$BT/core-lambda-stubs.jar" -d "$OUT/classes" $(find android/src -name '*.java')
"$BT/d8" --release --min-api 24 --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
(cd "$OUT/dex" && zip -q -j "$OUT/base.apk" classes.dex)

# 4) alinhar e assinar
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/aligned.apk"
KS="$ROOT/android/fifi.keystore"; PASS="${FIFI_KS_PASS:-fififighters}"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias fifi -keyalg RSA -keysize 2048 -validity 36500 \
    -storepass "$PASS" -keypass "$PASS" -dname "CN=Fifi Fighters" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" --out "$ROOT/build/FifiFighters.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$ROOT/build/FifiFighters.apk"
ls -la "$ROOT/build/FifiFighters.apk"
