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
# centro dell'n-esimo elemento con quell'id, testo o descrizione: "x y" (vuoto se non c'è)
pos() {
  dump
  python3 - "$1" "${2:-1}" <<'PY'
import re, sys
want, nth = sys.argv[1], int(sys.argv[2])
x = open('/tmp/ui.xml', encoding='utf-8').read()
k = 0
for m in re.finditer(r'<node [^>]*>', x):
    n = m.group(0)
    if f'text="{want}"' in n or f'content-desc="{want}"' in n or f'id/{want}"' in n or f'class="{want}"' in n:
        k += 1
        if k == nth:
            a, b, c, d = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups())
            print((a + c) // 2, (b + d) // 2)
            break
PY
}
queue_titles() { dump; python3 - "$1" <<'PY'
import re, sys
x = open('/tmp/ui.xml', encoding='utf-8').read()
i = x.find('id/queueList"')
print(sys.argv[1], [re.search(r' text="([^"]*)"', m.group(0)).group(1) for m in re.finditer(r'<node [^>]*id/title"[^>]*>', x[i:])] if i >= 0 else "coda non visibile")
PY
}
titles() { dump; grep -o 'resource-id="it.ondamusica.app:id/title"[^>]*' /tmp/ui.xml >/dev/null; python3 - <<'PY'
import re
x = open('/tmp/ui.xml', encoding='utf-8').read()
print("ORDINE:", [re.search(r' text="([^"]*)"', m.group(0)).group(1) for m in re.finditer(r'<node [^>]*id/title"[^>]*>', x)])
PY
}

# niente tastiera a schermo: coprirebbe i pulsanti delle finestre
for ime in $(adb shell ime list -s); do adb shell ime disable "$ime"; done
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
# Gesti sulla copertina
read CX CY <<< "$(pos playerCover)"; echo "COPERTINA $CX $CY"
adb shell input swipe $((CX+80)) $CY $((CX-120)) $CY 150; sleep 3; nowplaying; echo "(atteso: successivo)"
adb shell input swipe $((CX-80)) $CY $((CX+120)) $CY 150; sleep 3; nowplaying; echo "(atteso: precedente)"
pause; shot 4b-dopo-gesti

tap "Coda"; sleep 3; shot 5-coda
titles
# trascina la maniglia della 2a riga sotto la 4a
read DX DY <<< "$(pos Sposta 2)"; read EX EY <<< "$(pos Sposta 4)"; echo "TRASCINA $DX,$DY -> $EX,$EY"
adb shell input swipe $DX $DY $DX $((EY+10)) 1500; sleep 3; titles
# scorri di lato la 3a riga per toglierla
read RX RY <<< "$(pos Sposta 3)"; echo "TOGLI riga a y=$RY"
adb shell input swipe 200 $RY 5 $RY 120; sleep 3; shot 6-coda-dopo-modifiche
echo "CODA DOPO: $(grep -o 'text="Libreria · Brani · [0-9]* successiv[io]"' /tmp/ui.xml)"
read HX HY <<< "$(pos "In coda")"; echo "TITOLO CODA $HX,$HY"
adb shell input swipe $HX $HY $HX $((HY+330)) 350; sleep 3; dump
echo "CODA CHIUSA COL GESTO: $(grep -c 'id/queueContext' /tmp/ui.xml)  (0 = chiusa)"
# Riproduzione casuale: anche qui si deve poter riordinare
tap "Riproduzione casuale"; sleep 2
tap "Coda"; sleep 3
queue_titles "CASUALE PRIMA:"
read DX DY <<< "$(pos Sposta 2)"; read EX EY <<< "$(pos Sposta 4)"
adb shell input swipe $DX $DY $DX $((EY+10)) 1500; sleep 2
queue_titles "CASUALE DOPO:"
sleep 4; queue_titles "CASUALE DOPO 4s:"; shot 6b-coda-casuale
adb shell input keyevent KEYCODE_BACK; sleep 2
tap "Brano successivo"; sleep 3; nowplaying; echo "(atteso: il 2o della lista CASUALE DOPO)"
pause
tap "Riproduzione casuale"; sleep 1
tap "Testo"; sleep 3; shot 7-testo
tap "Copertina"; sleep 2
# trascina giù per chiudere il player
read CX CY <<< "$(pos playerCover)"
adb shell input swipe $CX $((CY-60)) $CX $((CY+260)) 200; sleep 3; shot 8-libreria-con-mini
echo "PLAYER CHIUSO COL GESTO: $(grep -c 'id/playerTitle' /tmp/ui.xml)  (0 = chiuso)"
tap "Casuale"; sleep 4; nowplaying; pause
tap "Coda"; sleep 3; queue_titles "CODA CASUALE (prima = in ascolto):"
adb shell input keyevent KEYCODE_BACK; sleep 1
tap "Chiudi player"; sleep 2

# "Riproduci dopo questo" con la riproduzione casuale attiva
playnext() {
  tap "Cerca brani, album, artisti"; sleep 1
  adb shell input text "${1// /%s}"; sleep 2
  read LX LY <<< "$(pos title 1)"; echo "TENGO PREMUTO '$1' $LX,$LY"
  adb shell input swipe $LX $LY $LX $LY 900; sleep 2
  tap "Riproduci dopo questo"; sleep 2
  tap "Annulla"; sleep 1
  read MX MY <<< "$(pos miniTitle)"; adb shell input tap $MX $MY; sleep 3
  tap "Coda"; sleep 3; queue_titles "$2"
  adb shell input keyevent KEYCODE_BACK; sleep 1
  tap "Brano successivo"; sleep 3; nowplaying; echo "(atteso: $1)"; pause
}
CUR=$(adb shell dumpsys media_session | grep -m1 -o 'description=[^,]*' | sed 's/description=//')
T1="Brano di prova 5"; [ "$CUR" = "$T1" ] && T1="Brano di prova 6"
playnext "$T1" "DOPO RIPRODUCI-DOPO (casuale), 2o atteso $T1:"
tap "Riproduzione casuale"; sleep 2   # spegne la casuale
tap "Chiudi player"; sleep 2
playnext "Brano di prova 4" "DOPO RIPRODUCI-DOPO (normale), 2o atteso Brano di prova 4:"
tap "Chiudi player"; sleep 2

# Ricerca: il brano cercato e poi tutta la libreria in ordine casuale
tap "Cerca brani, album, artisti"; sleep 1
adb shell input text "prova%s7"; sleep 2; adb shell input keyevent KEYCODE_BACK; sleep 1
tap "Brano di prova 7"; sleep 4; nowplaying; pause
tap "Coda"; sleep 3; queue_titles "CODA DA RICERCA:"
dump; echo "RICERCA: $(grep -o 'id/queueContext"[^>]*' /tmp/ui.xml | grep -o 'text="[^"]*"')"
adb shell input keyevent KEYCODE_BACK; sleep 1

# Correzione di titolo e artista scritta nel file
adb shell input keyevent KEYCODE_BACK; sleep 1   # chiude il player se aperto
read MX MY <<< "$(pos miniTitle)"; echo "MINI $MX,$MY"; adb shell input tap $MX $MY; sleep 3
tap "Info brano"; sleep 3
# su uno schermo piccolo i pulsanti sono in fondo: scorre la pagina
adb shell input swipe 160 520 160 120 300; sleep 1; adb shell input swipe 160 520 160 120 300; sleep 1
shot 9-info
tap "Correggi titolo"; sleep 2
shot 9a0-finestra
read TX TY <<< "$(pos android.widget.EditText 1)"; echo "CAMPO TITOLO $TX,$TY"
adb shell input tap $TX $TY; sleep 1; adb shell input keycombination 113 29; adb shell input text "Titolo%sCorretto"; sleep 1
read AX AY <<< "$(pos android.widget.EditText 2)"; echo "CAMPO ARTISTA $AX,$AY"
adb shell input tap $AX $AY; sleep 1; adb shell input keycombination 113 29; adb shell input text "Artista%sNuovo"
sleep 1; shot 9a-correzione
read BX BY <<< "$(pos button1)"; echo "PULSANTE $BX,$BY"; adb shell input tap $BX $BY; sleep 4; shot 9b-permesso
read BX BY <<< "$(pos button1)"; echo "PERMESSO $BX,$BY"; [ -n "$BX" ] && adb shell input tap $BX $BY
sleep 15; shot 9c-dopo-correzione
echo "NEL FILE:"; adb shell content query --uri content://media/external/audio/media --projection title:artist | grep -iE "Corretto|Nuovo|prova 7"
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
tap "Impostazioni"; sleep 2; shot 9-impostazioni
tap "Escludi i brani brevi"; sleep 2; shot 10-durata-minima
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
SIZE=$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1); W=${SIZE%x*}; H=${SIZE#*x}
adb shell input swipe $((W/2)) $((H*2/3)) $((W/2)) $((H*2/3)) 900; sleep 2; shot 11-menu-brano
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_HOME; sleep 3; nowplaying
adb shell am start -W -n $P/.MainActivity; sleep 4; pause; shot 12-riapertura
# Riprendi da dove eri: chiusura forzata e nuova apertura
nowplaying
adb shell am force-stop $P; sleep 3
adb shell am start -W -n $P/.MainActivity; sleep 10; shot 13-ripresa
echo "RIPRESA: $(grep -o 'id/miniTitle"[^>]*' /tmp/ui.xml | head -1)"; nowplaying

adb logcat -d -b crash > smoke/crash.txt
adb logcat -d > smoke/logcat.txt
echo "===== CRASH ====="
cat smoke/crash.txt
echo "===== FINE CRASH ====="
exit 0
