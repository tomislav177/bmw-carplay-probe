# AGENTS.md — BMW CarPlay Probe (`tomislav177/bmw-carplay-probe`)

> **Trajna memorija projekta za AI agente i buduće faze razvoja.**
> Ovo je samostalna, osobna Android aplikacija za sideload (`applicationId = "io.bimmergestalt.bmwcarplay"`).
> **STROGO PRAVILO**: Nikada ne diraj niti mijenjaj postojeći repozitorij `tomislav177/bmw` (`io.bimmergestalt.bmwmirror.v3`) niti `tomislav177/bmw-carplay-bridge`.

---

## 1. Pravila komunikacije i rada

- **Jezik komunikacije**: Uvijek odgovaraj korisniku na **hrvatskom jeziku** (jasno, konkretno, praktično).
- **Kod i komentari**: Nazivi klasa, metoda, varijabli i tehnički komentari u kodu na **engleskom**.
- **UI i dijagnostika**: Svi tekstovi u korisničkom sučelju i dijagnostičke poruke na **hrvatskom**.
- **Osobna sideload aplikacija (NIJE za Google Play Store)**:
  - `minifyEnabled = false` (bez R8/ProGuarda).
  - **0.0% potrošnje baterije u mirovanju**: bez `BOOT_COMPLETED` receivera, bez `WorkManager`-a i bez skrivenih pozadinskih servisa kada sesija nije pokrenuta.
- **Licencna higijena**: Čista vlastita Kotlin implementacija prema iAP2 / AirPlay / AAP specifikaciji i MIT referencama (`shaonialife/cardeck`, `HaToan/carplay-wifi-extractor`). Bez kopiranja GPL-3.0 koda (`xcertplay`, `DiPlay`, `DroidCar`) i bez ugrađivanja tuđih Apple/Carlinkit privatnih ključeva ili certifikata (iAP2 autentifikacija je jednosmjerna — mobitel u iPhone/sender ulozi ne treba MFi čip ni Apple certifikat).

---

## 2. Potvrđeni ciljani hardver (100% uživo verificirano u vozilu)

### Vozilo (100% potvrđeno živim logovima `v0.1.3`–`v0.2.2`)
- **Model**: BMW X1 sDrive18i (F48)
- **Head Unit**: Alpine `HU_ENTRYNAV2` (EntryEvo, model `F48-EntryEVO-0317`, firmware `EntryEVO_O2014C1R`, AirPlay `AirTunes/280.33.8`)
- **HMI Firmware**: `BMW ID6L / EntryEvo_ID5_2007_Release ID5_2007-510-2012A Build 33 - Rev:210125 2020-03-12 10:34:41`
- **Zaslon (`displays[0]` iz kriptiranog `/info`)**: **`1280×480` px @ `60 fps`** (fizički `209×78 mm`, puni BMW Fullscreen, `primaryInputDevice = 1` Touchscreen, `features = 26` = Knobs + High-Fidelity Touch + Touchpad)
- **Tvorničke opcije**: `6UN` (Navigacija), `6CP` (Apple CarPlay Preparation — **AKTIVNO**), `6NW` (Wireless Charging)
- **Hardverska činjenica**: USB-C utor ispod naslona za ruku ima **samo napajanje** (nema podatkovnih vodova do `HU_ENTRYNAV2`). Žičani CarPlay / USB adapteri ne rade. Jedini brzi video kanal je **bežični CarPlay** (`Bluetooth RFCOMM iAP2 -> Car Wi-Fi -> AirPlay H.264`).
- **Bluetooth ime auta**: `BMW 04990`
- **Bluetooth BR/EDR MAC adresa auta**: `F8:30:02:FC:79:A4`
- **CarPlay Wi-Fi AP auta (WiFiman + `0x5703` potvrđeno)**:
  - SSID: `BMW 04990 CarPlay`, BSSID: `F8:30:02:FC:79:A5` (Texas Instruments WiLink8), WPA/WPA2-PSK (32-znakovna lozinka iz `0x5703`)
  - **Frekvencija i brzina**: **2,4 GHz, kanal 11 (20 MHz), 802.11n (Wi-Fi 4), 72 Mbps PHY** (vršni kapacitet 150 Mbps), signal **`-37` do `-39 dBm`** u kabini
  - **IP podmreža**: BMW gateway `172.16.222.49:7000`, mobitel `172.16.222.50/28` (plus IPv6 link-local `fe80::fa30:2ff:fefc:79a5%wlan0`)
- **Potvrđeni iAP2 serijski broj head unita (iz `0x1D01`)**: `AL07FFL0665583` (`PPID = 2GA5JE4AXM`)
- **Audio mogućnosti auta (iz kriptiranog `/info`)**:
  - `type=100` (`default`, `telephony`, `speechRecognition`, `alert`, output latency `65 ms` / `209.6 ms`, input latency `205.5 ms`), `type=101` (`default`, `65 ms`), `type=102` (`media`, `65 ms`, `audioOutputFormats=12582912`).

### Mobitel (100% potvrđeno)
- **Model**: Samsung Galaxy S25 (`SM-S931B`), Android 17 (SDK 37), One UI, `2340×1080` OLED, **NEROOTAN** (bez roota i bez Shizukua!)
- **Stvarna Bluetooth MAC adresa mobitela**: `7C:7B:BF:74:40:67`
  - **Kritično ograničenje Androida 12–17**: `BluetoothAdapter.getAddress()` na nerootanom mobitelu uvijek vraća lažni `02:00:00:00:00:00`. Head unit uspoređuje MAC unutar iAP2 (`0x4300`, `0x4E0E`) i Bonjour `_carplay-ctrl._tcp` (`id=`) sa stvarnom BT RFCOMM adresom; lažna adresa uzrokuje tiho odbacivanje sesije. Stvarna MAC adresa se čuva u postavkama aplikacije (zadano `7C:7B:BF:74:40:67`).
- **Uređaji koje skener MORA ignorirati**: `Galaxy Watch6 Classic (M77L)` (`AC:80:FB:DA:A7:CB`) te svi pametni satovi i slušalice.
- **Google Android Auto (potvrđeno u postavkama S25)**: *Postavke razvojnog programa* otključane, `Bežični Android Auto` uključen; službeni lokalni *Head Unit Server* (`127.0.0.1:5277`) pokreće se bez roota i bez Shizukua iz izbornika `⋮ → Pokreni poslužitelj glavne jedinice`.

---

## 3. Status i plan razvoja po fazama

1. **FAZA 1 (`v0.1.3`–`v0.1.7`) — GOTOVO I 100% POTVRĐENO U AUTU ✓**:
   - BT RFCOMM (`...cafe` / `...291a` / `...0a77`), iAP2 Link Layer, jednosmjerni MFi (CP2.0C 20 B), `0x1D01` identifikacija (`AL07FFL0665583`), `0x5702 -> 0x5703` Wi-Fi vjerodajnice, foreground `WifiNetworkSpecifier` (uz aktivan 5G internet!), mDNS/Bonjour (`_carplay-ctrl._tcp`, `_device-info._tcp`, `_airplay._tcp`) i RTSP `GET /info`.
2. **FAZA 2A (`v0.2.0`–`v0.2.2`) — GOTOVO I 100% POTVRĐENO U AUTU ✓**:
   - Full HomeKit Pairing (`/pair-setup` M1–M6 + `/pair-verify` M1–M4 → ChaCha20-Poly1305, MTU ≤ `1422 B`).
   - Kriptirani `GET /info` → dinamički **`1280×480 @ 60 fps`** Fullscreen + 4 HID uređaja.
   - `modesChanged`, Screen Stream `110`, `RECORD`, 3 neovisna keep-alivea (UDP 5s, `/feedback` 1s, Video `opcode=5` `bplist00` stats 1s) + `6.5 Mbps` `BT.709` hardware `MediaCodec` H.264 stream (**dokazano 8+ minuta bez ijednog pada pri 60–62 fps u vožnji!**).
   - `VirtualIap2Tunnel` (Wi-Fi iAP2 handoff gotov za **0,37 s** → BMW trajno pamti S25 i sam se spaja za 0,5–1,6 s bez ponovnog uparivanja, uredno gasi BT RFCOMM i preuzima sve preko Wi-Fi-ja kao pravom iPhoneu).
   - **100% verificiran 1:1 Touchscreen (`1280×480`, 5B `top-level` `hidSendReport`) i 4-smjerni iDrive kotačić (4B `top-level` `hidSendReport`: `LIJEVO`, `DESNO`, `GORE`, `DOLJE`, `KOTAČIĆ +/-`, `OTPUŠTENO`)** (`session_20261127_193530.log`).
3. **FAZA 3 (`v0.3.0`) — TESTIRANO DOMA & ARHIVIRANO (Pivot na Fazu 4A)**:
   - Živi kućni test na Galaxy S25 potvrdio je da lokalni Google Android Auto Head Unit Server (`127.0.0.1:5277`) odgovara `AAP 1.7 (status=0)` za 190 ms, ali na mTLS 1.2 strogo odbija samopotpisane certifikate (`Premature EOF`) i zahtijeva zatvoreni certifikat potpisan Google Automotive Link CA lancem (koji ne ugrađujemo).
   - Iz `v0.3.0` su zadržani stalni potpis APK-a (`app/debug.keystore`), trenutni povratak iz BMW `MENU` (`requestUI` / `changeModes eNOTIFICATION_DONE`), strukturirani `CarPlayHidDecoder` i `Auto-connect`, dok je `aap/` paket čisto uklonjen u `v0.4.0`.
4. **FAZA 4A (`v0.4.0`) — POTVRĐENO UŽIVO U BMW X1 F48 ✓ (`session_20261128_150752.log`)**:
   - **6 min 49 s neprekidnog zrcaljenja (`22.950+` H.264 okvira, 0 padova!)** uz aktivan 5G internet.
   - Potvrđen rad OEM CarPlay Docka (Google Karte, Spotify, TuneIn Pro, Telefon, `63% • Dodir OK`, sat), pokretanje aplikacija dodirom na BMW ekranu, povlačenje/pan Google Karti (`17` kontinuiranih dodirnih točaka) i tipka Početna (`GLOBAL_ACTION_HOME`).
   - Otkriven i dijagnosticiran povremeni Android 14–17 SurfaceFlinger bug kod `VirtualDisplay.resize()` pri rotaciji (stara projekcija `1080×2340` ostajala u novom `2340×1080` bufferu) te 120 Hz prebrzo slanje s S25 LTPO ekrana (120–150 fps prema 60 fps dekoderu).
5. **FAZA 4B (`v0.5.0`–`v0.6.1`) — CarPlay Wi-Fi zvuk aplikacija + dinamička FM/TuneIn predaja zvuka (POTVRĐENO UŽIVO & AKTIVNO)**:
   - **`v0.5.0`–`v0.5.1` (potvrđeno uživo u BMW X1 F48)**: Nativni `type=102/media` AAC-LC 48 kHz ChaCha20 UDP RTP + phase-locked `PT=0xD4` AudioSync radi stabilno i čisto bez pucanja na BMW zvučnicima (SmartTube, TuneIn, NewPipe). Uvedeno RTSP `CSeq` usklađivanje (`RtspMessageMatching`) i otpornost `/feedback` keep-alivea na prolazne timeout-ove.
   - **`v0.6.0` (potvrđeno uživo u BMW X1 F48, `session_20261201_103231_1.log`)**:
     - Sigurno utišavanje zvučnika mobitela (`ADJUST_MUTE` + sinkroni `commit()` na disk + crash recovery u `ProbeApp`), `AudioOwnershipStateMachine` (`take`/`untake`/`borrow`/`unborrow`), privremeno odutišavanje za `USAGE_ASSISTANT` (Google Asistent/Bixby), 2× čuvar tipke glasnoće i `DrmSilenceDetector` (Spotify/Netflix blokiraju `AudioPlaybackCapture` na Androidu bez root-a).
     - Live test s `expModesReply=true` + pritiskom tipki FM1/FM2 dokazao je **točan uzrok pada CarPlay sesije na BMW `HU_ENTRYNAV2`**: nakon `changeModes (audio=1)` + `modesChanged (entity=2)` BMW je odgovorio `200 OK`, ali `/feedback` je i dalje vraćao `162 B` (audio stream `type=102` ostao otvoren bez RTP paketa!), pa je BMW nakon `3,34 s` srušio cijelu sesiju i automatski se ponovno spojio.
   - **`v0.6.1` (100% POTVRĐENO UŽIVO u BMW X1 F48, `session_20261201_132935_1.log`..`134237.log`)**:
     - **4 uzastopna ciklusa CarPlay ↔ BMW FM radio bez ijednog pada** (7 min, `16.062` video okvira, `10.136` audio paketa, `0` UDP/enc gubitaka): `RTSP TEARDOWN type=102 -> 200 OK` (8–15 ms), `/feedback` odmah pada `162 B → 0 B`, `modesChanged [fm-handoff] -> 200 OK`, a povrat preko TuneIn/NewPipe otvara `SETUP [mid-session] -> 200 OK` za ~1,5 s.
     - Potvrđeno da BMW `HU_ENTRYNAV2` ne dopušta istovremenu BT vezu drugog mobitela dok je CarPlay aktivan (šalje `0xAE02`/`0x4159`/`0x4156` i zatvara CarPlay).
     - Potvrđen rad SoundAssistant kombinacije (`utišajMob=false`, Google Karte/Radarbot 100%, NewPipe/TuneIn 0%): `AudioPlaybackCapture` hvata puni signal (`maxPeak=29.280`) za BMW dok navigacija i kamere pričaju na zvučniku mobitela bez eha.
   - **`v1.0.0` (Produkcija — `main`)**:
     - **OEM redizajn CarPlay Docka (`CarPlayDockRenderer`)** bez promjene `122×480` / `240×480` omjera: uklonjen `Dodir OK`, dodan čist veći sat + vektorska baterija s munjom punjenja `⚡` (upozorenje `⚠ Dodir OFF` samo pri grešci), full-bleed squircle ikone bez dvostrukog okvira, carbon-obsidian gradijent i oštri vektorski Natrag/Početna gumbi.
     - **Automatski 1× tihi oporavak nakon `2,2 s`** ako BMW pošalje rani RTSP `EOF` pri ponovnom spajanju dok je Wi-Fi živ (`ProbeOrchestrator`), te prigušivanje ponavljajućeg `eNOTIFICATION_NO_USER_INPUT` spama u logu (`CarPlayRtspSession`).
6. **FAZA 5 (`v1.1.0-spotify-web`–`v1.1.4-spotify-web`, grana `feat/spotify-web-player`) — Ugrađeni službeni Spotify Web Player (`WebView` + Widevine EME → CarPlay Audio, 100 % POTVRĐENO UŽIVO U BMW X1 F48 ✓)**:
   - **Ključni nalazi živog testiranja na Galaxy S25 (Android 17) + BMW X1 F48**:
     - Službena Spotify Android aplikacija blokira `AudioPlaybackCapture` (`allowAudioPlaybackCapture="false"`).
     - Arhivirana grana `feat/spotify-connect` (`v1.1.1-spotify`, MIT Rust `librespot` JNI) uspješno se spaja, ali Spotify poslužitelji trajno odbijaju legacy eSDK v1 `audio_key` (`error audio key 0 1`) za novije račune (potvrđeno 19. 11. 2026., `librespot#1649`).
     - **Potvrđeno uživo u BMW-u**: ugrađeni službeni `https://open.spotify.com` (Desktop način + službeni Widevine EME DRM) svira čisto na BMW zvučnicima, a korisnik njime daljinski upravlja iz službene Spotify Android aplikacije (`Web Player (Chrome)`).
   - **Čista Android `WebView` implementacija (`spotifyweb/`)**:
     - Dinamički Desktop Linux Chrome User-Agent iz stvarne verzije instaliranog Android System WebViewa (`SpotifyWebPolicy.buildDesktopChromeUserAgent`, uživo potvrđeno `Chrome/157.0.8103.50` na S25), `<meta name="viewport" content="width=1024">` na `open.spotify.com`, striktno odobrenje samo `RESOURCE_PROTECTED_MEDIA_ID` (službeni Widevine EME DRM), blokiranje `spotify:` / `intent:` preusmjeravanja.
     - **Opcijski prekidač `Automatski pokreni u pozadini kad se BMW spoji`** (`ProbePrefs.autoStartSpotifyWebOnConnect`, `v1.1.1-spotify-web`): čim se BMW CarPlay spoji (Korak 7), tiho pokreće `WebView` u nevidljivom ne-interaktivnom sidru (`NonInteractiveBgContainer` iza `MainActivity`) da se `Web Player (Chrome)` sam pojavi u službenom Spotify appu bez ručnog otvaranja, a pri gašenju sesije uništava `WebView` (0,0% baterije u mirovanju).
     - **`v1.1.2`–`v1.1.3-spotify-web` stabilizacija**:
       - Popravljen FM-retake deadlock iz `session_20261201_182340.log` (tiho re-naoružavanje `AudioFocus`-a nakon 10 s — potvrđeno uživo u `session_20261201_200336_1.log`!) i dvosmjerno usklađivanje `aktivanMedij ↔ AUDIOFOCUS_LOSS` (`2,5 s` unazad za Chromium WebView koji šalje `aktivanMedij=true` ~133 ms prije `AUDIOFOCUS_LOSS`, `10 s` unaprijed za TuneIn).
       - `HTMLMediaElement.prototype.play` hook (za odvojene `new Audio()` Widevine elemente koje Spotify ne stavlja u DOM) + Spotify `playback-position` / `control-button-playpause` detekcija u `JS_INSTALL_STATE_OBSERVER` i `PAUSE`, tako da Spotify Web sam pouzdano preuzima zvuk s BMW FM radija i uredno se pauzira pri FM1/FM2 (potvrđeno uživo u `session_20261201_202046.log`).
       - `configChanges` na `MainActivity` + `onVisibilityAggregated` u `BackgroundAudioWebView` za neprekidnu dugotrajnu pozadinsku reprodukciju i glatke rotacije mobitela.
     - **`v1.1.4-spotify-web` (Otklanjanje mikro-prekida zvuka + ujednačavanje glasnoće Spotify Web vs TuneIn, na temelju `session_20261201_202046.log`)**:
       - **RTCP Retransmit + `controlPort` otkrivenje**: BMW `172.16.222.49:6011` vraćao je `ICMP PortUnreachable` na svaki `0xD4` paket (dokazano 8/8 puta: `AudioSync #2` uvijek na `rtpTs=93184` = 91. okvir umjesto 46.!), a nismo oglašavali lokalni `controlPort` u `SETUP`-u. Sada prije audio `SETUP`-a otvaramo lokalni UDP `controlPort` na `carNetwork`, oglašavamo ga BMW-u, keširamo zadnjih `512` kriptiranih RTP paketa (`RtpResendRingBuffer`) i trenutno ponavljamo izgubljene pakete na BMW RTCP `0xD5`/`0xD6` zahtjeve, uz automatsko gašenje `0xD4` slanja na `PortUnreachableException`.
       - **Veći buffer + metronomski pacer + mirniji 2,4 GHz video**: `audioLatencyMs` povećan sa `125 ms` → `220 ms` (10,3 AAC okvira za 2,4 GHz Wi-Fi + RTCP retransmit), odvojen `carplay-audio-pacer` thread s `2`-okvirnim predpunjenjem (`AudioPacerPolicy`, eliminira AudioFlinger `960 vs 1024` ritmičke nalete), video smanjen s `4,2 Mbps VBR / I=2s` (`89–111 KB` IDR skokovi!) na `3,2 Mbps CBR / I=4s` + `64 KB` TCP send buffer, `TimingServer` na `DSCP EF` + `URGENT_AUDIO`, i dekodiranje BMW `162 B` `/feedback` bplist telemetrije u log.
       - **Glasnoća Spotify Weba (`maxPeak 9.202` vs TuneIn `19.976`)**: `HTMLMediaElement.prototype.volume` setter zaključan na `100%` (`1.0` za sve `> 0.01`) uz logiranje sirove `webVol` vrijednosti + čisti headroom-svjesni `SpotifyAudioLeveler` (do `1,75×` / `+4,86 dB` samo dok svira Spotify Web, automatsko spuštanje prema `1,0×` na glasnim pjesmama i soft-knee limiter bez klipinga; TuneIn/NewPipe bit-točan bypass `1,0×`).
     - **`v1.1.5` (Stabilnost za duga putovanja 3+ h + zaštita od zaključavanja zaslona + audio/WebView/session hardening)**:
       - **Zaštita od zaključavanja mobitela u SVIM aplikacijama**: `ProbeForegroundService` obnavlja `PARTIAL_WAKE_LOCK` + `SCREEN_BRIGHT_WAKE_LOCK` svakih 30 min (umjesto 60-min isteka), u paru s 1×1 px nevidljivim `TYPE_ACCESSIBILITY_OVERLAY` (`FLAG_KEEP_SCREEN_ON`) u `BmwTouchAccessibilityService` — mobitel se nikada ne zaključava čak ni kad su Google Karte, TuneIn, Spotify ili početni zaslon u prvom planu; live prekidač `switchKeepScreenOn` odmah ažurira servis.
       - **Audio & RTCP/pacer/leveler**: ispravljen RTCP retransmit na kanonski AirTunes `0xD6` odgovor preko `controlPort`-a (strogi `0xD5` parser), hvatanje Android 17 `SocketException(ECONNREFUSED)` za trenutno gašenje suvišnog `0xD4` synca (0 izgubljenih iznimki), donja granica razmaka u `AudioPacerPolicy` protiv burst-ova nakon zastoja 22–120 ms, tihi noise-gate + brzi 1,3 ms attack + sporiji release bez pumpanja + stereo L/R simetrija u `SpotifyAudioLeveler`, 500 ms debounce + zaštita pri telefonskom pozivu u FM-retakeu, trenutno pauziranje Spotify Weba na gašenju CarPlay sesije.
       - **WebView & sesija**: `onRenderProcessGone` (sprečava rušenje cijelog CarPlay procesa ako LMK ubije Chromium renderer), stroga HTTPS host allowlista + `open.spotify.com` provjera za Widevine DRM i JS bridge, kompaktni 1024×600 `GONE` pozadinski sidreni kontejner, `webWasLastActivePlayer` zaštita tipki volana, generation-stamped `ProbeOrchestrator` životni ciklus (popravljen rani reset `videoActiveNow` i čisto gašenje na gubitku Wi-Fi-ja), strogi FIFO TX red u `Iap2LinkChannel`, te neblokirajući pozadinski `DiagnosticLogger` s rotacijom na 10 MB i sigurnim clipboard tail čitanjem.
     - **`v1.1.6` (Popravci iz jutarnjeg BMW loga `session_20261202_044907_1.log`)**:
       - **Idempotentno pauziranje Spotify Weba bez fantomskog otimanja zvuka**: `PAUSE` JS odmah resetira `lastPosAdvanceMs = 0`, direktno pauzira `<audio>` elemente i štiti `control-button-playpause` 1,2 s click-debounceom protiv dvostrukog klika; `SpotifyWebPlayerHost` dodaje 1,2 s pause debounce i 1,5 s suzbijanje zakašnjelih JavaBridge `playing=true` odjeka (koje se odmah ukida čim JS potvrdi `playing=false`, uz automatski resync nakon prozora).
       - **FM-take settle zaštita za Spotify Web + uklonjeni dupli pause pozivi**: `CarPlayRtspSession` blokira povrat zvuka iz Spotify Weba unutar 1,5 s nakon što BMW pošalje `changeModes (audio=1)`, a `ProbeOrchestrator` više ne zove redundantni `pausePlayback()` u `onFailure`/`onEnded`.
       - **Popravljen 2,2 s automatski oporavak nakon `EOF`-a na kriptiranom `GET /info`**: `fetchEncryptedDisplayAndHidInfo()` više ne guta zatvoreni kontrolni socket u `Fallback 800×480` → `Broken pipe`, a `RtspMessageMatching.shouldAutoRetryEarlySessionError()` sada prepoznaje i `Broken pipe` / `EPIPE` / `ECONNRESET` uz reset `earlyConnectAutoRetryUsed` kod svježeg BMW `0x5703` reconnecta.
     - **`v1.1.7` (Popravak mrtve BMW Wi-Fi mreže `ENONET` / `ECONNABORTED` iz povratnog loga `session_20261203_163026.log`)**:
       - **4-slojna detekcija mrtvog `carNetwork` handlea kad Android/One UI propusti `onLost`**: pasivni `NetworkCallback.onLost(activeNetwork)` u `CarWifiConnector` više ne guta gubitak dok je `specifierCallback` aktivan; dodani `isNetworkStillAlive()` i atomski `invalidateDeadNetwork()`; `ProbeOrchestrator` provjerava živost `carNetwork` na `onEnded`/`onFailure` (`Software caused connection abort`), mDNS `onServiceLost`, `0x5703` i `0x4301` prije ponovnog korištenja.
       - **Trenutni prekid `ENONET` petlje u `AirPlayInfoClient`**: čim `createSocket()`/`connect()` dobije `ENONET (Machine is not on the network)` / `ENETDOWN` / `ENODEV`, prekida `/info` petlju u 1 ms (umjesto 45 s uzaludnih pokušaja) i odmah okida svježe Wi-Fi spajanje (`CarWifiHealthPolicy`).
       - **Tiho pozadinsko ponovno spajanje u vožnji s 6 s rezervnom obavijesti**: ako je ista BMW Wi-Fi mreža već bila spojena u istoj vožnji dok je `MainActivity` u pozadini (npr. Google Karte na ekranu), `ProbeOrchestrator` odmah pokušava tiho `WifiNetworkSpecifier` ponovno spajanje bez diranja mobitela, a tek ako ne prođe unutar 6 s šalje heads-up obavijest za jednododirni oporavak.

---

## 4. Arhitektura paketa (`io.bimmergestalt.bmwcarplay`)

```text
app/src/main/java/io/bimmergestalt/bmwcarplay/
├── ProbeApp.kt                       # Globalni disk crash-logger + crash-safe povrat glasnoće + lazy SpotifyWebPlayerHost + zadane dock ikone (0% u mirovanju)
├── config/
│   └── ProbePrefs.kt                 # Postavke (BT MAC, ciljani BMW, izvor slike, raspored, dock L/D, rezanje G/D, 4 dock appa, CarPlay zvuk + utišavanje + FM TEARDOWN handoff, auto-spajanje, auto-Spotify Web, MFi, RFCOMM, HomeKit Ed25519)
├── diag/
│   ├── DiagnosticLogger.kt           # Live log + automatsko spremanje filesDir/logs/session_*.log (zadnjih 10)
│   └── HexDump.kt                    # Čitljiv HEX/ASCII ispis i sanitizacija NUL bajtova
├── bt/
│   ├── BluetoothConstants.kt         # CarPlay SDP UUID-ovi (...cafe / ...caff / ...291a / ...0a77 / ...88ec)
│   ├── DeviceFilter.kt               # Filtriranje BMW uređaja i strogo odbacivanje satova/slušalica
│   ├── BluetoothEventMonitor.kt      # Dinamički ACL / Bond BroadcastReceiver (samo dok sesija radi)
│   ├── BluetoothProfileGuard.kt      # Provjera/odspajanje samo HFP/A2DP za BMW (nikad usred dolaznog RFCOMM-a)
│   ├── DuplexByteStream.kt           # Odvojeni RX i TX lockovi za BluetoothSocket streamove
│   └── RfcommTransport.kt            # Dvostruka RFCOMM uloga s atomskim generationId i listom socketa
├── iap2/
│   ├── link/
│   │   ├── Iap2LinkPacket.kt         # FF55/FF5A zaglavlje, checksum, LinkSyncPayload, FrameStreamScanner
│   │   ├── Iap2LinkEngine.kt         # Čisti state machine (BMW SYN/SYN|ACK, maxOut prozor, dinamički SID)
│   │   └── Iap2LinkChannel.kt        # I/O petlja + heartbeat ACK + retransmit timer
│   └── csm/
│       ├── Iap2MessageIds.kt         # Registar CSM ID-ova (0x1Dxx, 0xAAxx, 0x57xx, 0x43xx, 0x4Exx, 0x68xx, 0xEAxx)
│       ├── Iap2CsmCodec.kt           # 0x4040 okvir, TLV enkoder/dekoder, CsmReassembler, HEX/TLV dump
│       ├── Iap2Parsers.kt            # 0x1D01, X.509 certifikat, 0x5703, 0x4301, iPhone 0x1D01 builder
│       └── Iap2SessionCoordinator.kt # Cijeli BT iAP2 tok + trajni keep-alive pump
├── net/
│   ├── CarWifiConnector.kt           # Foreground WifiNetworkSpecifier + liveness/dead-network invalidacija (bez bindProcessToNetwork -> 5G ostaje živ!)
│   ├── CarWifiHealthPolicy.kt        # Čista Kotlin klasifikacija ENONET/ECONNABORTED grešaka i politika Wi-Fi oporavka
│   └── IpSubnetMatcher.kt            # Provjera podmreže (CIDR + 169.254/16 AutoIP)
├── mirror/
│   ├── MirrorLayoutConfig.kt         # MirrorLayoutMode (Smart Crop 122px / 1:1 Fit 240px), DockSide (L/D), MirrorDisplayConfig
│   ├── MirrorLayoutMath.kt           # Čista Kotlin 0%-distorzija geometrija, OpenGL UV/NDC i točni inverz BMW->Mobitel dodira
│   ├── CarPlayDockLayout.kt          # Čista Kotlin geometrija i hit-testing za tanki (122px) i širi (240px) OEM dock
│   ├── DockAppCatalog.kt             # Popis instaliranih aplikacija + ugrađena Spotify Web (BMW) ikona, pametni S25 prijedlozi i BAL-sigurno pokretanje
│   ├── CarPlayDockRenderer.kt        # Canvas crtanje tamnog OEM BMW/CarPlay docka (sat, baterija, 4 ikone, fokus, mediji, Natrag/Početna)
│   ├── ScreenCaptureManager.kt       # Android 14–17 MediaProjection + atomski SurfaceFlinger rebind (280/450ms One UI debounce) + token za AudioPlaybackCapture
│   └── MirrorDockGlRenderer.kt       # EGL14/GLES20 hardverski kompozitor (OES zrcaljenje + 2D Dock + 60 fps pacing + updateTexImage drain + live reload)
├── audio/
│   ├── AudioOwnershipStateMachine.kt # Čisti Kotlin state machine (take/untake/borrow/unborrow, audioStreamOpen, TEARDOWN/SETUP, 1.2s potvrda bez mutinga)
│   ├── DrmSilenceDetector.kt         # Detekcija tišine kod DRM aplikacija (Spotify/Netflix) dok je aktivna reprodukcija
│   ├── CarPlayAudioNegotiator.kt     # Čisti Kotlin parser /info audioFormats/audioLatencies + RTSP SETUP (220ms, localControlPort), TEARDOWN i /feedback bplist sažetak
│   ├── CarPlayAudioFraming.kt        # Čisti Kotlin ChaCha20-Poly1305 RTP audio okvir + 20B PT=0xD4 AudioSyncPacket + PCM peak metrika
│   ├── CarPlayAudioResilience.kt     # Čisti Kotlin RTCP 0xD5/0xD6 retransmit parser, 512-paketni RtpResendRingBuffer i AudioPacerPolicy
│   ├── SpotifyAudioLeveler.kt        # Čisti Kotlin headroom-svjesni soft-limited makeup gain za Spotify Web (bit-točan bypass 1.0x za ostale appove)
│   ├── AacLcAudioEncoder.kt          # MediaCodec PCM16-LE -> sirovi 1024-uzorčni AAC-LC okviri (192/128 kbps)
│   └── CarPlayAudioSender.kt         # AudioPlaybackCapture -> AAC-LC/PCM + pacer thread + RTCP retransmit + adaptivni 0xD4 + Spotify leveler + siguran mute/focus/volume guard
├── spotifyweb/
│   ├── NonInteractiveBgContainer.kt  # Nevidljivi, ne-interaktivni prozor-sidro iza MainActivity za auto-pokretanje bez krađe dodira/fokusa
│   ├── SpotifyWebPolicy.kt           # Čiste Kotlin politike: Desktop UA, Widevine-only dozvole, blokiranje spotify:/intent:, 100% line-out glasnoća, auto-start, usmjeravanje tipki i JS naredbe
│   ├── SpotifyWebPlayerHost.kt       # Lazy singleton WebView host s pozadinskom reprodukcijom, auto-startom pri BMW spajanju i 0% u mirovanju (shutdown)
│   └── SpotifyWebPlayerActivity.kt   # Tamni full-screen player s kompaktnom BMW gornjom trakom (Natrag, Osvježi, Pozadina, Ugasi)
├── input/
│   ├── TouchGestureEngine.kt         # Čista Kotlin state-mašina za streaming continueStroke (tap, live drag, long-press, double-tap, watchdog)
│   ├── BmwTouchAccessibilityService.kt # AccessibilityService (canPerformGestures, BAL-sigurno pokretanje appova, pasivno praćenje aktivne app)
│   └── BmwMirrorInputRouter.kt       # Usmjeravanje BMW dodira, iDrive kotačića/tipki i tipki volana na Dock, Spotify Web i zrcaljene aplikacije
├── airplay/
│   ├── BinaryPlist.kt                # Čisti Kotlin bplist00 enkoder/parser (unsigned portovi, root na offsetu 8)
│   ├── AirPlayFeatures.kt            # Parsiranje 64-bitnog features polja i detekcija bita 38 (HK_PAIRING)
│   ├── CarPlayCtrlServer.kt          # TCP server + NSD oglašavanje _carplay-ctrl._tcp i _device-info._tcp
│   ├── AirPlayMdnsBrowser.kt         # NSD otkrivanje _airplay._tcp vezano uz carNetwork (IPv4 + IPv6 link-local)
│   ├── AirPlayInfoClient.kt          # Neenkriptirani RTSP GET /info s IPv4-first sortiranjem + fallback na gateway:7000
│   ├── crypto/
│   │   ├── Tlv8Codec.kt              # Kodiranje i spajanje fragmentiranih TLV8 zapisa (>255 B)
│   │   ├── AirPlayCrypto.kt          # ChaCha20-Poly1305, X25519, Ed25519, HKDF-SHA512, AES-128-CTR (BouncyCastle)
│   │   ├── HomeKitSrp6a.kt           # RFC 5054 3072-bit SRP-6a SHA-512 (PIN "3939")
│   │   ├── AirPlayPairingClient.kt   # Adaptivni HomeKit Pairing (Full / Transient 0x10 / Fast-Path)
│   │   └── RtspControlCipher.kt      # ChaCha20-Poly1305 RTSP kriptiranje (strogi MTU <= 1422 B)
│   └── rtsp/
│       ├── TimingServer.kt           # UDP NTP timing server (0xD2 -> 0xD3, DSCP EF + URGENT_AUDIO) na carNetwork
│       ├── VirtualIap2Tunnel.kt      # Virtualni Wi-Fi iAP2 handoff preko iAPSendMessage (FIFO worker)
│       ├── RtspMessageMatching.kt    # Čisti Kotlin CSeq usklađivač RTSP odgovora i politika /feedback timeout-a
│       ├── CarPlayHidDecoder.kt      # Fleksibilni top-level/params hidSendReport ekstraktor + strukturirani BMW Touch/Knob/Media/Phone dekoder
│       └── CarPlayRtspSession.kt     # Kompletan CarPlay RTSP + Event + MENU povratak + dinamički audio TEARDOWN/SETUP + RTCP controlPort + /feedback dekoder + 3x Keep-Alive
├── video/
│   ├── CarPlayVideoFraming.kt        # 128-bajtno zaglavlje (VideoConfig/VideoFrame/KeepAlive opcode=5), avcC, SPS level 40
│   ├── CarPlayVideoSender.kt         # MediaCodec H.264 (3.2 Mbps CBR, I=4s, 64KB TCP buf, BT.709, B=0) -> ChaCha20 TCP dataPort
│   └── TestPatternRenderer.kt        # Faza 2A dijagnostička slika (2 px obrub, gradijenti, Touch križić + iDrive)
├── session/
│   ├── ProbeSessionState.kt          # Stanje 7 vizualnih koraka, audio upozorenja i MediaProjection status
│   └── ProbeOrchestrator.kt          # Orkestrator BT -> iAP2 -> Wi-Fi -> mDNS -> /info -> CarPlay Video, Mirror & Audio
├── service/
│   └── ProbeForegroundService.kt     # ForegroundService (connectedDevice|mediaProjection), PARTIAL_WAKE_LOCK, gumb Zaustavi
└── ui/
    └── MainActivity.kt               # Material 3 sučelje na hrvatskom, klizači rezanja, 4 dock ikone, CarPlay zvuk, Spotify Web Player, Pristupačnost, live log
```

---

## 5. Kritične BMW/iAP2/AirPlay zamke koje kod rješava (100% potvrđene uživo)

1. **Lažna BT MAC adresa (`02:00:00:00:00:00`)**: Nikad ne koristi `BluetoothAdapter.getAddress()` za protokol — koristi stvarnu spremljenu MAC adresu (`7C:7B:BF:74:40:67`).
2. **Zombi RFCOMM dretve**: Svaki `BluetoothServerSocket` i `BluetoothSocket` registrira se prije blokirajućeg `accept()`/`connect()` uz atomski `generationId`.
3. **RX/TX deadlock**: `DuplexByteStream` koristi zasebne `rxLock` i `txLock` objekte.
4. **BMW višestruki čisti `SYN`**: Svaki novi čisti `SYN` dobiva `SYN|ACK` s novim `sentSequence` i `ack = peerSynSeq`, bez prethodnog golog ACK-a. Identični duplikat `SYN` ponavlja isti `SYN|ACK` bez povećanja `sentSequence`. Na dolazni `SYN|ACK` nikada se ne šalje `SYN|ACK`.
5. **Dinamički Control Session ID i verzija (`Control SID=1`)**: Koristi se ID koji BMW predloži u tablici sesija (`1`, ne fiksni `10`). U Control v1 MFi (`0xAA00..0xAA05`) MORA ići prije identifikacije (`0x1D00..0x1D02`).
6. **MFi 2.0C (CP2.0C) 20-bajtni izazov**: `BMW 04990` šalje Apple MFi 2.0C X.509 certifikat (`908 B`, `SHA1withRSA / RSA`, `CN=IPA_2222AA190918AA06AA7612AA285231`), koji prima **strogo 20-bajtni** izazov (`AUTO` mod automatski počinje s 20 B za RSA certifikate).
7. **Pozdravni burst i obavezno slanje `0x5702`**: Odmah nakon `0xAA05` i `0x1D02` šalje se pozdravni niz, zatim `0x5702` i `0x4300`.
8. **Ne prekidati BT iAP2 kod Wi-Fi spajanja**: Bluetooth RFCOMM ostaje otvoren dok BMW sam ne završi Wi-Fi iAP2 handoff i sam ne zatvori BT.
9. **NUL-padding u stringovima (`0x4301` IP adrese)**: Svi TLV stringovi brišu završne `0x00` bajtove.
10. **Paralelni 5G internet + CarPlay Wi-Fi (i Tailscale napomena)**: Nikada ne pozivati globalni `bindProcessToNetwork(carNetwork)` — umjesto toga svi CarPlay TCP/UDP socketi koriste izravno `carNetwork.socketFactory` / `carNetwork.bindSocket(...)`, pa 5G na Galaxy S25 ostaje 100% aktivan za Google Maps / TuneIn tijekom cijele vožnje! Ako korisnik koristi VPN (npr. Tailscale), BMW CarPlay Probe mora biti izuzet (split-tunnel) ili VPN ne smije preusmjeravati `172.16.222.0/28`.
11. **BinaryPlist predznak portova**: Portovi `32768..65535` kodiraju se u 4 bajta (`0x12`), 1/2/4-bajtni integeri dekodiraju se bez predznaka, root objekt počinje na bajtu 8.
12. **Prozor slanja `maxOut=5`**: `Iap2LinkEngine` strogo poštuje `maxOutgoingWindow()` (`pendingControlQueue`).
13. **HFP/A2DP profili**: `BluetoothProfileGuard` odspaja HFP/A2DP samo prije pokretanja RFCOMM-a (nikad usred prihvaćene dolazne veze).
14. **`0xEA00` samo za CarPlay EA protokol** (`com.bmw.carplay`).
15. **CarPlay SDP UUID-ovi**: `RfcommTransport` registrira sva 3 Apple SDP UUID-a (`...cafe`, `...291a`, `...0a77`) — obavezno da BMW prihvati uređaj kao CarPlay (Profile B, Control v2).
16. **Foreground `WifiNetworkSpecifier` + pasivni monitor**: Nikad ne odjavljivati aktivni `specifierCallback` iz pasivnog monitora (ruši Wi-Fi nakon ~1 s!).
17. **Kriptirani RTSP + H.264 (`AirTunes/280.33.8`)**: Full `/pair-setup` + `/pair-verify` za ~0,3 s, `1422 B` ChaCha MTU, kriptirani `GET /info` bez `qualifier` filtra otključava `displays[0] = 1280×480 @ 60 fps` i `hidDevices[0..3]`, 3 neovisna keep-alivea (UDP 5s, `/feedback` 1s, Video `opcode=5` `bplist00` stats 1s), `VideoConfig` `SPS level_idc = 40` + `float32 LE` dimenzije.
18. **Virtualni Wi-Fi iAP2 handoff (`VirtualIap2Tunnel`, potvrđeno u `v0.2.1`–`v0.2.2`)**:
    - BMW odmah nakon `RECORD` pokreće virtualni iAP2 na Event kanalu (`iAPSendMessage FF 55 02 00 EE 10`). Odgovor šaljemo na **`Control :7000`**; handoff prolazi za **0,37–0,43 s**, BMW uredno zatvara BT RFCOMM/ACL i **trajno pamti mobitel u ConnectedDriveu** (sva iduća spajanja idu automatski za 0,5–1,6 s bez ponovnog uparivanja, čak i nakon reinstalacije APK-a!).
    - Nakon završetka virtualnog iAP2 handoffa, `hidSetInputMode` re-arm MORA ići isključivo neblokirajuće na **Event kanal** (nikad sinkroni `Control :7000` unutar virtualnog iAP2 callbacka, jer usred BT ACL zatvaranja može izazvati 5s `Read timed out`).
19. **TOČNA STRUKTURA BMW `hidSendReport` PAKETA (`session_20261127_193530.log`, `v0.2.2` — 100% POTVRĐENO UŽIVO!)**:
    - **KRITIČNA RAZLIKA BMW `AirTunes/280.33.8`**: BMW šalje `hidSendReport` ključeve na **VRHU bplist rječnika (`top-level`), BEZ ugniježđenog `"params"` rječnika!**
      ```text
      {
        type: "hidSendReport"
        uuid: "e5f7a68d-7b0f-4305-984b-974f677a22cc"   // ili ...15aa za iDrive kotačić
        hidReport: <Data 5 B ili 4 B>
      }
      ```
    - **Touchscreen (`TouchDescriptor`, `uuid = ...22cc`, 5 bajtova)**:
      - `[tip_u8 (0x01=dolje, 0x00=gore)][X_u16LE (0..1280)][Y_u16LE (0..480)]`
      - Primjer iz loga: `01 AD 00 EF 00` → `DODIR DOLJE (173, 239)`, `00 53 00 B0 00` → `DODIR GORE (83, 176)` — savršena 1:1 kalibracija u pikselima zaslona!
    - **iDrive kotačić (`KnobDescriptor`, `uuid = ...15aa`, 4 bajta)**:
      - `[buttons (bit0=Klik, bit1=Home, bit2=Back)][X_s8][Y_s8][Wheel_s8]`
      - Potvrđeno iz loga: `LIJEVO` = `00 81 00 00` (`X=-127`), `DESNO` = `00 7F 00 00` (`X=+127`), `GORE` = `00 00 81 00` (`Y=-127`), `DOLJE` = `00 00 7F 00` (`Y=+127`), `KOTAČIĆ +2 ↻` = `00 00 00 02`, `OTPUŠTENO` = `00 00 00 00`!
20. **Povratak iz BMW `MENU` natrag u CarPlay (`v0.3.0+`)**:
    - Kad vozač stisne `MENU`, BMW šalje `changeModes (reasonStr="eNOTIFICATION_URGENT", resourceID=1, transferType=3)` (privremeno posuđuje ekran, stream i dalje živi).
    - Kad se vozač vrati na `Apple CarPlay`, BMW šalje `changeModes (reasonStr="eNOTIFICATION_DONE", resourceID=1, transferType=4)` i zatim **`requestUI (params={ url: "" })`**.
    - Na `requestUI` i `changeModes (eNOTIFICATION_DONE)` odmah šaljemo `modesChanged` (uključujući `mainAudio` **samo** ako `!takenByCar`) + `requestKeyFrame()`.
21. **Dinamičko upravljanje BMW audio streamom `type=102` (potvrđeno u `session_20261201_103231_1.log`, `v0.6.1`)**:
    - Kad vozač na BMW-u pritisne FM tipke `1–8`, BMW šalje `changeModes (resourceID=2, transferType=1 / TAKE)`. Samo pauziranje UDP RTP paketa (čak i uz `modesChanged entity=2`) ostavlja audio stream `type=102` otvorenim (`/feedback` ostaje `162 B`), zbog čega BMW `HU_ENTRYNAV2` nakon `3,34 s` ruši cijelu CarPlay sesiju!
    - Rješenje (`v0.6.1`): odmah zaustaviti `AudioRecord` + UDP utičnice, poslati **`RTSP TEARDOWN`** isključivo za audio stream (`{ streams: [{ type: 102 }] }`, NIKAD `{}`!), zatim `modesChanged (resourceID=1: entity=1, resourceID=2: entity=2)`. `/feedback` tada pada sa `162 B` na `0 B`, FM radio svira bez prekida, a video stream `110` ostaje aktivan!
    - Kad korisnik kasnije pokrene TuneIn/SmartTube (`AUDIOFOCUS_LOSS` + `USAGE_MEDIA` unutar 10 s), šaljemo `modesChanged (mainAudio=take)` + svježi mid-session **`RTSP SETUP`** (`type=102`, novi `connId` + ChaCha20 ključ — bez drugog `RECORD`!), ponovno spajamo transport i tek nakon `1,2 s` bez protupreuzimanja utišavamo zvučnik mobitela.
22. **Android bez root-a — audio ograničenja i korisničke preferencije**:
    - `AudioPlaybackCapture` prihvaća samo `USAGE_MEDIA`, `USAGE_GAME`, `USAGE_UNKNOWN`; Spotify DRM blokira hvatanje; Google Karte koriste `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` (ne ide kroz `AudioPlaybackCapture`). Korisnik je izričito zatražio da **ne** ugrađujemo Google Maps TTS u aplikaciju.
    - Kad je CarPlay zvuk isključen u aplikaciji (ili je predan BMW FM-u), drugi mobitel (npr. suprugin) može normalno biti spojen na BMW Bluetooth za glazbu i pozive dok naš S25 prikazuje Google Karte na CarPlay ekranu.
