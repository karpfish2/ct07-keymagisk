#!/bin/bash
# Установка на CT07: обход «режима мыши», доступ к памяти и root для самого KeyMagisk.
# Root выдаётся записью в magisk.db через adb (shell уже имеет root): окна запроса без оригинального
# приложения Magisk нет, а с ним KeyMagisk не должен зависеть от его диалога.
set -e
PKG=io.github.keymagisk
"$(dirname "$0")/scripts/ct07-install.sh" "$(dirname "$0")/build/app.apk" .MagiskActivity
S=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-/ {print $1; exit}')
for p in READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE; do
    adb -s "$S" shell pm grant $PKG android.permission.$p
done
UID_=$(adb -s "$S" shell dumpsys package $PKG | sed -n 's/.*userId=\([0-9]*\).*/\1/p' | head -1)
[ -z "$UID_" ] && { echo "не найден uid $PKG"; exit 1; }
adb -s "$S" shell "su -c 'magisk --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES($UID_,2,0,1,1)\"'"
echo "• root выдан uid $UID_"
adb -s "$S" shell am force-stop $PKG
adb -s "$S" shell am start -n $PKG/.MagiskActivity
