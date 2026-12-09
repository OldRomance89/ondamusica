#!/bin/bash
# Installa l'APK, aggiunge brani di prova, usa l'app e raccoglie eventuali crash.
set -x
mkdir -p smoke
adb shell wm size
adb install -r -g app.apk
# aspetta che la memoria del telefono virtuale sia pronta, poi copia i brani (con un nuovo tentativo se serve)
for i in $(seq 1 30); do adb shell ls /sdcard/Music >/dev/null 2>&1 && break; sleep 2; done
adb shell mkdir -p /sdcard/Music
for f in brano*.mp3; do
  adb push "$f" "/sdcard/Music/$f" || { sleep 3; adb push "$f" "/sdcard/Music/$f"; }
done
adb shell ls -l /sdcard/Music
sleep 8
adb logcat -c
P=it.ondamusica.app

# Legge la gerarchia dello schermo; se Android non è "fermo" la lettura fallisce e il file resta vuoto.
dump() {
  rm -f /tmp/ui.xml
  adb shell rm -f /sdcard/ui.xml
  for i in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 && adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1 && return 0
    sleep 1
  done
  echo "(lettura dello schermo non riuscita)"; touch /tmp/ui.xml
}
nowplaying() { echo "IN RIPRODUZIONE: $(adb shell dumpsys media_session | grep -m1 -o 'description=[^,]*')"; }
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
pause() { adb shell input keyevent KEYCODE_MEDIA_PAUSE; sleep 2; }

adb shell am start -W -n $P/.MainActivity
for i in $(seq 1 20); do
  dump; grep -q 'text="Brano di prova 1"' /tmp/ui.xml && break; sleep 3
done
shot 1-libreria
tap "Brano di prova 1"; sleep 5; nowplaying
pause; shot 2-player
tap "Brano successivo"; sleep 3; nowplaying; pause; shot 3-dopo-successivo
tap "Brano successivo"; sleep 3; nowplaying; pause
tap "Brano precedente"; sleep 3; nowplaying; pause; shot 4-dopo-precedente
tap "Coda"; sleep 3; shot 5-coda
tap "Togli dalla coda"; sleep 2; shot 6-coda-dopo-rimozione
adb shell input keyevent KEYCODE_BACK; sleep 2
tap "Testo"; sleep 3; shot 7-testo
tap "Chiudi player"; sleep 2; shot 8-libreria-con-mini
tap "Impostazioni"; sleep 2; shot 9-impostazioni
tap "Escludi i brani brevi"; sleep 2; shot 10-durata-minima
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
SIZE=$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1); W=${SIZE%x*}; H=${SIZE#*x}
adb shell input swipe $((W/2)) $((H*2/3)) $((W/2)) $((H*2/3)) 900; sleep 2; shot 11-menu-brano
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_HOME; sleep 3; nowplaying
adb shell am start -W -n $P/.MainActivity; sleep 4; pause; shot 12-riapertura

adb logcat -d -b crash > smoke/crash.txt
adb logcat -d > smoke/logcat.txt
echo "===== CRASH ====="
cat smoke/crash.txt
echo "===== FINE CRASH ====="
exit 0
