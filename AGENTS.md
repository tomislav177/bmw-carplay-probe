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
6. **FAZA 5 (`v1.1.1-spotify`, grana `feat/spotify-connect`) — Ugrađeni Spotify Connect prijemnik (`librespot` Rust JNI → CarPlay Audio Sink)**:
   - Čista MIT-licencirana Rust JNI knjižnica (`rust/spotify-connect-jni/`, `libbmw_spotify_connect.so`, `arm64-v8a`, `0x4000` 16 KB ELF alignment za Android 15–17 / Galaxy S25) bazirana na `librespot-org/librespot` (`dev` commit `15e02e8`, čisti Rust `rustls-tls-webpki-roots` + `symphonia` Ogg Vorbis 320 kbps dekoder — 0 vanjskih C/OpenSSL/ALSA ovisnosti, 0 heap alokacija u real-time JNI PCM čitanju, `shutdown_notify` za trenutno gašenje bez ANR-a).
   - **Kritični Android `login5` fix (`v1.1.1-spotify`, potvrđen živim logom `session_20261201_154544.log`)**: upstream `librespot-core` na `target_os = "android"` u `spclient.rs` hardcodira `ANDROID_CLIENT_ID` za `client_token`, dok `login5.rs` šalje `KEYMASTER_CLIENT_ID`, zbog čega Spotify odbija `Spirc::new` s `Login request was denied: BAD_REQUEST` odmah nakon uspješnog `Authenticated as ...`. Patchiran vendored MIT `rust/spotify-connect-jni/vendor/librespot-core/src/config.rs` (`#[cfg(target_os = "android")] pub const OS: &str = "linux";`) preko Cargo `[patch]` tako da `client_token`, `login5`, `Discovery` (Zeroconf) i `DeviceAuthClient` (`spotify.com/pair`) svi dosljedno koriste `KEYMASTER_CLIENT_ID` i `desktop_linux` identitet (identično Raspotifyju).
   - **Dvojna prijava bez DRM blokade**: jednokratni službeni OAuth Device Authorization Flow (`https://spotify.com/pair?code=XXXXXX`) **+** lokalni LAN-only Zeroconf HTTP/mDNS (`librespot-discovery` + Android `NsdManager` `_spotify-connect._tcp`, isključuje `rmnet`/`tun`/`172.16.222.*`). Trajni `reusable_credentials` u `filesDir/spotify_cache/credentials.json` (bez volume cachea → uvijek 100% digitalni nivo prema BMW-u) omogućuju čisti **5G Cloud Spotify Connect** u BMW-u bez nepotrebnog mDNS prometa na 2,4 GHz CarPlay Wi-Fi-ju.
   - **Izravni PCM put u BMW CarPlay RTP (`type=102`)**: `CarPlayPcmSink` → thread-safe `PcmRingBuffer` s adaptivnim backpressureom → 4-točkasti Catmull-Rom `SpotifyPcmResampler` (44,1 → 48 kHz) → `PcmAudioMixer` → postojeći `CarPlayAudioSender` (`AacLcAudioEncoder` + ChaCha20 UDP RTP + `PT=0xD4` sync).
   - **FM handoff + volan/dock + kućni test + 0% u mirovanju**: BMW FM `take` automatski pauzira Spotify (`Spirc::pause()`), ponovni Play ili promjena pjesme u Spotifyju vraća CarPlay audio s FM-a (`SETUP type=102`), tipke na volanu i docku pametno upravljaju Spotifyjem kad svira (a TuneIn/NewPipe zadržavaju kontrolu kad je Spotify pauziran), u aplikaciji je dostupan **kućni test na zvučniku mobitela** (`SpotifyLocalPreviewPlayer`), a nakon jednokratnog uparivanja ili zaustavljanja sesije Rust motor se 100% gasi (0,0% baterije u mirovanju).

---

## 4. Arhitektura paketa (`io.bimmergestalt.bmwcarplay`)

```text
app/src/main/java/io/bimmergestalt/bmwcarplay/
├── ProbeApp.kt                       # Globalni disk crash-logger + crash-safe povrat glasnoće + zadane dock ikone (0% u mirovanju)
├── config/
│   └── ProbePrefs.kt                 # Postavke (BT MAC, ciljani BMW, izvor slike, raspored, dock L/D, rezanje G/D, 4 dock appa, CarPlay zvuk + utišavanje + FM TEARDOWN handoff, auto-spajanje, MFi, RFCOMM, HomeKit Ed25519)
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
│   ├── CarWifiConnector.kt           # Foreground WifiNetworkSpecifier (bez bindProcessToNetwork -> 5G ostaje živ!)
│   └── IpSubnetMatcher.kt            # Provjera podmreže (CIDR + 169.254/16 AutoIP)
├── mirror/
│   ├── MirrorLayoutConfig.kt         # MirrorLayoutMode (Smart Crop 122px / 1:1 Fit 240px), DockSide (L/D), MirrorDisplayConfig
│   ├── MirrorLayoutMath.kt           # Čista Kotlin 0%-distorzija geometrija, OpenGL UV/NDC i točni inverz BMW->Mobitel dodira
│   ├── CarPlayDockLayout.kt          # Čista Kotlin geometrija i hit-testing za tanki (122px) i širi (240px) OEM dock
│   ├── DockAppCatalog.kt             # Popis instaliranih aplikacija, pametni S25 prijedlozi, ikone i BAL-sigurno pokretanje
│   ├── CarPlayDockRenderer.kt        # Canvas crtanje tamnog OEM BMW/CarPlay docka (sat, baterija, 4 ikone, fokus, mediji, Natrag/Početna)
│   ├── ScreenCaptureManager.kt       # Android 14–17 MediaProjection + atomski SurfaceFlinger rebind (280/450ms One UI debounce) + token za AudioPlaybackCapture
│   └── MirrorDockGlRenderer.kt       # EGL14/GLES20 hardverski kompozitor (OES zrcaljenje + 2D Dock + 60 fps pacing + updateTexImage drain + live reload)
├── audio/
│   ├── AudioOwnershipStateMachine.kt # Čisti Kotlin state machine (take/untake/borrow/unborrow, audioStreamOpen, TEARDOWN/SETUP, 1.2s potvrda bez mutinga)
│   ├── DrmSilenceDetector.kt         # Detekcija tišine kod DRM aplikacija (Spotify/Netflix) dok je aktivna reprodukcija
│   ├── CarPlayAudioNegotiator.kt     # Čisti Kotlin parser /info audioFormats/audioLatencies + RTSP SETUP i audio-only TEARDOWN builder
│   ├── CarPlayAudioFraming.kt        # Čisti Kotlin ChaCha20-Poly1305 RTP audio okvir + 20B PT=0xD4 AudioSyncPacket + PCM peak metrika
│   ├── AacLcAudioEncoder.kt          # MediaCodec PCM16-LE -> sirovi 1024-uzorčni AAC-LC okviri (256/192 kbps)
│   └── CarPlayAudioSender.kt         # AudioPlaybackCapture -> AAC-LC/PCM UDP RTP + phase-locked AudioSync + suspend/reattach transporta + siguran mute/focus/volume guard
├── input/
│   ├── TouchGestureEngine.kt         # Čista Kotlin state-mašina za streaming continueStroke (tap, live drag, long-press, double-tap, watchdog)
│   ├── BmwTouchAccessibilityService.kt # AccessibilityService (canPerformGestures, BAL-sigurno pokretanje appova, pasivno praćenje aktivne app)
│   └── BmwMirrorInputRouter.kt       # Usmjeravanje BMW dodira, iDrive kotačića/tipki i tipki volana na Dock i zrcaljene aplikacije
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
│       ├── TimingServer.kt           # UDP NTP timing server (0xD2 -> 0xD3) na carNetwork
│       ├── VirtualIap2Tunnel.kt      # Virtualni Wi-Fi iAP2 handoff preko iAPSendMessage (FIFO worker)
│       ├── RtspMessageMatching.kt    # Čisti Kotlin CSeq usklađivač RTSP odgovora i politika /feedback timeout-a
│       ├── CarPlayHidDecoder.kt      # Fleksibilni top-level/params hidSendReport ekstraktor + strukturirani BMW Touch/Knob/Media/Phone dekoder
│       └── CarPlayRtspSession.kt     # Kompletan CarPlay RTSP + Event + MENU povratak + dinamički audio TEARDOWN/SETUP + 3x Keep-Alive + Video & Audio orkestrator
├── video/
│   ├── CarPlayVideoFraming.kt        # 128-bajtno zaglavlje (VideoConfig/VideoFrame/KeepAlive opcode=5), avcC, SPS level 40
│   ├── CarPlayVideoSender.kt         # MediaCodec H.264 (6.5 Mbps, BT.709, B=0) -> ChaCha20 TCP dataPort
│   └── TestPatternRenderer.kt        # Faza 2A dijagnostička slika (2 px obrub, gradijenti, Touch križić + iDrive)
├── session/
│   ├── ProbeSessionState.kt          # Stanje 7 vizualnih koraka, audio upozorenja i MediaProjection status
│   └── ProbeOrchestrator.kt          # Orkestrator BT -> iAP2 -> Wi-Fi -> mDNS -> /info -> CarPlay Video, Mirror & Audio
├── service/
│   └── ProbeForegroundService.kt     # ForegroundService (connectedDevice|mediaProjection), PARTIAL_WAKE_LOCK, gumb Zaustavi
├── spotify/
│   ├── SpotifyNativeBridge.kt        # Sigurni JNI wrapper za libbmw_spotify_connect.so (Rust librespot 0.8.0)
│   ├── SpotifyPcmResampler.kt        # Čisti Kotlin 4-točkasti Catmull-Rom resampler (44.1 kHz -> 48 kHz)
│   ├── PcmAudioMixer.kt              # Saturirajući PCM16-LE mikser (AudioPlaybackCapture + Spotify Connect)
│   ├── SpotifyNsdAdvertiser.kt       # Nativni Android NsdManager (_spotify-connect._tcp) + MulticastLock
│   ├── SpotifyLocalPreviewPlayer.kt  # Opcionalni 44.1 kHz AudioTrack player za kućni test bez BMW-a
│   └── SpotifyConnectManager.kt      # Lifecycle, StateFlow, spotify.com/pair, Spirc naredbe (0% u mirovanju)
└── ui/
    └── MainActivity.kt               # Material 3 sučelje na hrvatskom, klizači rezanja, 4 dock ikone, CarPlay zvuk, Spotify Connect, Pristupačnost, live log
```

Rust JNI projekt: `rust/spotify-connect-jni/` (`pcm_ring.rs`, `sink.rs`, `jni_callbacks.rs`, `engine.rs`, `lib.rs`) + `scripts/build_rust_android.sh`.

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
