# BMW CarPlay Probe (`Faza 1 + 2A + 4A ✓` → `Faza 4B: CarPlay Wi-Fi Zvuk + Zrcaljenje + Dock`)

Samostalna Android aplikacija (`io.bimmergestalt.bmwcarplay`) koja pretvara nerootani **Samsung Galaxy S25 (`SM-S931B`, Android 17)** u bežični CarPlay pošiljatelj za **BMW X1 F48 (`HU_ENTRYNAV2` / `BMW 04990`)** — bez roota, bez Shizukua, bez Google Android Auta i uz paralelni 5G mobilni internet!

## Što donosi `v0.5.0` (Faza 4B — Zvuk aplikacija na BMW zvučnike + ispravak rotacije)
1. **Nativni CarPlay Wi-Fi zvuk aplikacija (`type=102` AAC-LC 48/44.1 kHz + `type=100` PCM fallback)**:
   - Hvata zvuk aplikacija (Google Karte, Waze, Spotify, TuneIn Pro, YouTube Music) preko Android `AudioPlaybackCapture` API-ja (mikrofon se ne snima), hardverski kodira sirove `1024`-uzorčne AAC-LC okvire (`256 kbps`), kriptira ChaCha20-Poly1305 i šalje preko `carNetwork` UDP RTP + `PT=0xD4` AudioSync izravno na zvučnike BMW-a!
   - Ugrađena opcija **Utišaj zvučnik mobitela dok svira u BMW-u** (automatski sprema i vraća glasnoću po završetku) i podrška za BMW `changeModes` preuzimanje/vraćanje zvuka.
2. **Ispravak povremenog bježanja slike pri rotaciji zaslona**:
   - Atomski SurfaceFlinger rebind (`vd.surface = null` → `SurfaceTexture.setDefaultBufferSize` + novi `Surface` → `vd.resize` → `vd.surface = novi` + `onCapturedContentResize` + `350 ms` settle provjera) te glatko ograničenje na `60 fps` za 120 Hz zaslon Galaxy S25.
3. **Potvrđeno uživo u BMW X1 F48 (`v0.4.0`, `session_20261128_150752.log`)**:
   - **6 min 49 s neprekidnog zrcaljenja (`22.950+` H.264 okvira)** na `1280×480`, Smart Crop (`122 px`) i 1:1 Fit (`240 px`) OEM CarPlay Dock (Lijevo/Desno), klizači rezanja Gore/Dolje (`0–200 px`), 4 korisnički odabrane aplikacije, dodir/povlačenje Google Karti na BMW ekranu, iDrive i tipke volana.
4. **Stalni potpis (`app/debug.keystore`)**: instalira se izravno preko `v0.4.0` bez deinstalacije!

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
- **v0.5.0 (Faza 4B — aktualno)** — Nativni CarPlay Wi-Fi zvuk aplikacija (`type=102` AAC-LC 48/44.1 kHz ChaCha20 UDP RTP + `PT=0xD4` AudioSync), atomski SurfaceFlinger rebind pri rotaciji zaslona i `60 fps` pacing za 120 Hz zaslon Galaxy S25.
