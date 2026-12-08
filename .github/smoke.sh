#!/bin/bash
# Installa l'APK, aggiunge brani di prova, apre l'app e raccoglie eventuali crash.
set -x
mkdir -p smoke
adb install -r -g app.apk
for f in brano*.mp3; do adb push "$f" /sdcard/Music/; done
sleep 8
adb logcat -c
P=it.ondamusica.app

shot() {
  adb exec-out screencap -p > "smoke/$1.png"
  echo "----- SCHERMO $1 -----"
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]*"' | grep -v 'text=""' | head -40
}

adb shell am start -W -n $P/.MainActivity
sleep 12; shot 1-avvio
# tocca il primo brano della lista (metà schermo)
SIZE=$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1); W=${SIZE%x*}; H=${SIZE#*x}
adb shell input tap $((W/2)) $((H/2)); sleep 6; shot 2-player
adb shell input keyevent KEYCODE_BACK; sleep 2; shot 3-indietro
adb shell input keyevent KEYCODE_HOME; sleep 3
adb shell am start -W -n $P/.MainActivity; sleep 8; shot 4-riapertura
adb shell am force-stop $P; sleep 2
adb shell am start -W -n $P/.MainActivity; sleep 10; shot 5-dopo-chiusura
adb shell input swipe $((W/2)) $((H*3/4)) $((W/2)) $((H/4)) 300; sleep 3; shot 6-scorri
adb shell input swipe $((W/2)) $((H/2)) $((W/2)) $((H/2)) 900; sleep 3; shot 7-menu-brano
adb shell input keyevent KEYCODE_BACK; sleep 2

adb logcat -d -b crash > smoke/crash.txt
adb logcat -d > smoke/logcat.txt
echo "===== CRASH ====="
cat smoke/crash.txt
echo "===== FINE CRASH ====="
grep -E "AndroidRuntime|FATAL|$P" smoke/logcat.txt | grep -iE "exception|error|fatal|at " | head -80
exit 0
