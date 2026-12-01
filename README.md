# BMW CarPlay Probe (`Faza 1 + 2A + 4A + 4B ✓` — `v0.6.1`)

Samostalna Android aplikacija (`io.bimmergestalt.bmwcarplay`) koja pretvara nerootani **Samsung Galaxy S25 (`SM-S931B`, Android 17)** u bežični CarPlay pošiljatelj za **BMW X1 F48 (`HU_ENTRYNAV2` / `BMW 04990`)** — bez roota, bez Shizukua, bez Google Android Auta i uz paralelni 5G mobilni internet!

## Što donosi `v0.6.1` (Čista predaja zvuka BMW FM radiju + povrat na TuneIn/SmartTube)
1. **Dinamički `RTSP TEARDOWN` (samo audio `type=102`) + `modesChanged` kod prebacivanja na BMW FM/DAB radio (tipke 1–8)**:
   - Kad BMW preuzme `mainAudio` (`changeModes resourceID=2, transferType=1`), aplikacija trenutno obustavlja `AudioRecord` i UDP utičnice, šalje `RTSP TEARDOWN { streams: [{ type: 102 }] }` (zatvara samo audio kanal, **video `type=110` ostaje aktivan bez rušenja!**), šalje potvrdu `modesChanged (mainScreen=iPhone, mainAudio=BMW)`, pauzira medij na mobitelu i vraća glasnoću zvučnika mobitela da Google Karte ostanu čujne dok svira FM radio.
2. **Automatski povrat zvuka u BMW kad korisnik pokrene TuneIn / SmartTube / NewPipe**:
   - Kad korisnik na FM radiju pokrene medijsku aplikaciju (`AUDIOFOCUS_LOSS` + potvrda aktivnog `USAGE_MEDIA` unutar `10 s` prozora za 5G buffering), aplikacija šalje `modesChanged (mainAudio=take)` + otvara svježi mid-session audio stream (`RTSP SETUP type=102`, novi `connId` i ChaCha20 ključ — bez duplog `RECORD`), te čeka `1,2 s` potvrdu bez protupreuzimanja prije utišavanja zvučnika mobitela.
   - Google Karte i Radarbot koriste kratki transient fokus pa **nikad ne kradu FM radio**.
3. **Brže spajanje (IPv4 prije IPv6 link-local)** — `AirPlayInfoClient` sortira IPv4 (`172.16.222.49`) ispred mDNS IPv6 (`fe80::...`), štedeći `2,5 s` timeout pri svakom spajanju.
4. **Ispravak povremenog zamrzavanja slike pod ~35° pri rotaciji mobitela** — duži One UI debounce (`280 ms` / `450 ms`) i pražnjenje `SurfaceTexture.updateTexImage()` prije zamjene `Surface`-a.
5. **Uklonjena nekorištena Google TTS provjera** (prema želji korisnika) + **stalni potpis (`app/debug.keystore`)** za direktnu instalaciju bez deinstalacije.

## Izgradnja i testovi
```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Gotovi Debug APK za sideload automatski se objavljuje na GitHub Release tagu [`latest_build`](https://github.com/tomislav177/bmw-carplay-probe/releases/tag/latest_build).

## Povijest verzija
- **v0.1.3–v0.1.7 (Faza 1 ✓)** — BT RFCOMM, iAP2, MFi CP2.0C 20 B, `0x5703`, foreground `WifiNetworkSpecifier` uz 5G, `GET /info` 200 OK.
- **v0.2.0–v0.2.2 (Faza 2A ✓)** — `1280×480 @ 60 fps` H.264, `VirtualIap2Tunnel`, potvrđeni 1:1 BMW Touch + 4-smjerni iDrive kotačić i `MENU` povratak.
- **v0.3.0 (Faza 3A — arhiviran AAP test)** — potvrđeno doma na S25 da Google Android Auto (`127.0.0.1:5277`) odgovara `AAP 1.7`, ali strogo zahtijeva zatvoreni Google Automotive Link CA certifikat; uvedeni stalni potpis (`app/debug.keystore`), `MENU` povratak i `Auto-connect`.
- **v0.4.0 (Faza 4A ✓)** — potvrđeno uživo u BMW X1 F48 (6m49s, `22.950+` okvira): `MediaProjection` + OpenGL ES 2.0 `MirrorDockGlRenderer`, Smart Crop (`122 px`) & 1:1 Fit (`240 px`) CarPlay Dock, Lijevo/Desno, klizači rezanja, birač 4 aplikacije i `BmwTouchAccessibilityService`.
- **v0.5.0–v0.5.1 (Faza 4B ✓)** — Nativni CarPlay Wi-Fi zvuk aplikacija (`type=102` AAC-LC 48 kHz ChaCha20 UDP RTP + phase-locked `PT=0xD4` AudioSync), `AudioPlaybackCapture`, atomski SurfaceFlinger rebind pri rotaciji, RTSP `CSeq` usklađivanje i otpornost `/feedback` keep-alivea.
- **v0.6.0 (Faza 4B ✓)** — Sigurno `ADJUST_MUTE` utišavanje mobitela sa sinkronim spremanjem na disk, `AudioOwnershipStateMachine` (`take`/`untake`/`borrow`/`unborrow`), privremeno odutišavanje za Google Asistenta/Bixbyja, čuvar tipke glasnoće i `DrmSilenceDetector` (Spotify/Netflix upozorenje).
- **v0.6.1 (Faza 4B — aktualno)** — Dinamički audio-only `RTSP TEARDOWN` + `modesChanged` kod prebacivanja na BMW FM radio (tipke 1–8) bez pucanja video sesije, mid-session `RTSP SETUP` povrat zvuka kad krene TuneIn/SmartTube, IPv4-first spajanje i ispravak zamrzavanja slike pod ~35° pri rotaciji.
