# Onda Musica

Lettore musicale per Android che riproduce i brani già presenti sul telefono.

- Copertine, info (album, anno, genere) e **testi sincronizzati** scaricati in automatico e salvati sul telefono
- Con **Home** e a **schermo spento** la musica continua; chiudendo l'app (Indietro o app recenti) si ferma
- Notifica, schermata di blocco, cuffie e Bluetooth
- Volume uniforme tra brani diversi
- Nessun tracker, nessuna pubblicità, nessun account

## Da dove arrivano i dati

| Cosa | Servizio |
|---|---|
| Copertine | copertina dentro il file, poi [Cover Art Archive](https://coverartarchive.org), poi iTunes |
| Info | [MusicBrainz](https://musicbrainz.org), poi iTunes |
| Testi | file `.lrc` accanto al brano (fino ad Android 12), poi [LRCLIB](https://lrclib.net) |

Online vengono inviati solo titolo, artista, album e durata del brano, sempre in HTTPS.

## Build e aggiornamenti

- Ogni push su `main` compila l'APK (Actions → *Build APK*).
- Cambiare `version.txt` su `main` (o Actions → *Rilascia versione*) pubblica una release firmata:
  l'app la trova da sola in Impostazioni → *Cerca aggiornamenti*.
- Firma: Secrets `KEYSTORE_BASE64` e `KEYSTORE_PASSWORD` (alias `ondamusica`).

Font Space Grotesk: SIL Open Font License (vedi `licenses/`).
