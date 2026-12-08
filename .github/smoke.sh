#!/bin/bash
# Installa l'APK, aggiunge brani di prova, usa l'app e raccoglie eventuali crash.
set -x
mkdir -p smoke
adb install -r -g app.apk
for f in brano*.mp3; do adb push "$f" /sdcard/Music/; done
sleep 8
adb logcat -c
P=it.ondamusica.app

dump() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
}
shot() {
  adb exec-out screencap -p > "smoke/$1.png"
  dump
  echo "----- SCHERMO $1 -----"
  python3 - <<'PY'
import re
x = open('/tmp/ui.xml', encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*>', x):
    n = m.group(0)
    t = re.search(r' text="([^"]*)"', n).group(1)
    d = re.search(r'content-desc="([^"]*)"', n).group(1)
    rid = re.search(r'resource-id="([^"]*)"', n).group(1).split('/')[-1]
    if t or d:
        print(f"{rid:18} | {t} | {d}")
PY
}
# Tocca l'elemento con questo testo o descrizione
tap() {
  dump
  XY=$(python3 - "$1" <<'PY'
import re, sys
want = sys.argv[1]
x = open('/tmp/ui.xml', encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*>', x):
    n = m.group(0)
    if f'text="{want}"' in n or f'content-desc="{want}"' in n:
        a, b, c, d = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups())
        print((a + c) // 2, (b + d) // 2)
        break
PY
)
  echo "TAP '$1' -> $XY"
  [ -n "$XY" ] && adb shell input tap $XY
}

adb shell wm size
adb shell am start -W -n $P/.MainActivity
# aspetta che Android abbia indicizzato i brani
for i in $(seq 1 20); do
  dump; grep -q 'text="Brano di prova 1"' /tmp/ui.xml && break; sleep 3
done
shot 1-avvio
for i in 1 2 3; do
  tap "Brano di prova 1"; sleep 5; dump
  grep -q 'resource-id="it.ondamusica.app:id/miniTitle"' /tmp/ui.xml && break
done
shot 2-player
tap "Brano successivo"; sleep 4; shot 3-dopo-successivo
tap "Brano successivo"; sleep 4; shot 4-dopo-successivo-2
tap "Brano precedente"; sleep 4; shot 5-dopo-precedente
tap "Coda"; sleep 3; shot 5b-coda
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell dumpsys media_session | grep -iE "state=|description|queue" | head -20
tap "Chiudi player"; sleep 2
adb shell input keyevent KEYCODE_HOME; sleep 3
adb shell am start -W -n $P/.MainActivity; sleep 6; shot 6-riapertura
SIZE=$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1); W=${SIZE%x*}; H=${SIZE#*x}
adb shell input swipe $((W/2)) $((H/2)) $((W/2)) $((H/2)) 900; sleep 3; shot 7-menu-brano
adb shell input keyevent KEYCODE_BACK; sleep 2
tap "Impostazioni"; sleep 3; shot 8-impostazioni

adb logcat -d -b crash > smoke/crash.txt
adb logcat -d > smoke/logcat.txt
echo "===== CRASH ====="
cat smoke/crash.txt
echo "===== FINE CRASH ====="
exit 0
