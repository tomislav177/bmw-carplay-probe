# BMW CarPlay Probe (`v1.0.0` — Produkcija · BMW X1 F48 `HU_ENTRYNAV2`)

Samostalna Android aplikacija (`io.bimmergestalt.bmwcarplay`) koja pretvara nerootani **Samsung Galaxy S25 (`SM-S931B`, Android 17)** u bežični CarPlay pošiljatelj za **BMW X1 F48 (`HU_ENTRYNAV2` / `BMW 04990`)** — bez roota, bez Shizukua, bez Google Android Auta i uz paralelni 5G mobilni internet!

## Što donosi `v1.0.0` (Produkcijska verzija za vožnju)
1. **Redizajnirani tvornički OEM CarPlay Dock (omjeri `122×480` / `240×480` 100% očuvani)**:
   - Uklonjen razvojni natpis `Dodir OK` — umjesto njega čist, veći sat (`29 px`) i **OEM vektorska ikona baterije + postotak** (zelena s munjom `⚡` na punjaču, crvena ispod 20%; upozorenje `⚠ Dodir OFF` prikazuje se samo ako Pristupačnost nije uključena).
   - **Full-bleed Apple CarPlay squircle ikone** bez dvostrukog okvira, elegantan BMW-plavi aktivni indikator, tamni *carbon-obsidian* gradijent i oštri vektorski gumbi **Natrag / Početna**.
2. **Automatski 1× tihi oporavak pri ranom RTSP `EOF` kod ponovnog spajanja**:
   - Ako BMW zatvori RTSP odmah pri ponovnom spajanju dok čisti staru sesiju (a Wi-Fi je i dalje aktivan), aplikacija sama pokreće jedan miran ponovni pokušaj nakon `2,2 s` bez diranja mobitela u vožnji.
3. **Čisti logovi za duge vožnje**:
   - Prigušeno ponavljajuće logiranje BMW `eNOTIFICATION_NO_USER_INPUT` događaja dok se lista iDrive izbornik.
4. **Potvrđeno uživo u BMW X1 F48 (`v0.6.1`, 4 loga, 16.062+ sličica, 0 padova)**:
   - 4 uzastopna ciklusa **CarPlay zvuk ↔ BMW FM radio** (`RTSP TEARDOWN type=102 -> 200 OK` za 8–15 ms, `/feedback 162 B → 0 B`, automatski `SETUP [mid-session]` povrat kad krene TuneIn/NewPipe), 10+ rotacija bez zamrzavanja i `IPv4-first` spajanje iz 1. pokušaja.

## Izgradnja i testovi
```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Gotovi Debug APK za sideload automatski se objavljuje na GitHub Release tagu [`latest_build`](https://github.com/tomislav177/bmw-carplay-probe/releases/tag/latest_build) (stalni potpis `app/debug.keystore` — nadogradnja bez deinstalacije).

## Povijest verzija
- **v0.1.3–v0.1.7 (Faza 1 ✓)** — BT RFCOMM, iAP2, MFi CP2.0C 20 B, `0x5703`, foreground `WifiNetworkSpecifier` uz 5G, `GET /info` 200 OK.
- **v0.2.0–v0.2.2 (Faza 2A ✓)** — `1280×480 @ 60 fps` H.264, `VirtualIap2Tunnel`, potvrđeni 1:1 BMW Touch + 4-smjerni iDrive kotačić i `MENU` povratak.
- **v0.3.0 (Faza 3A — arhiviran AAP test)** — potvrđeno doma na S25 da Google Android Auto (`127.0.0.1:5277`) odgovara `AAP 1.7`, ali strogo zahtijeva zatvoreni Google Automotive Link CA certifikat; uvedeni stalni potpis (`app/debug.keystore`), `MENU` povratak i `Auto-connect`.
- **v0.4.0 (Faza 4A ✓)** — potvrđeno uživo u BMW X1 F48 (6m49s, `22.950+` okvira): `MediaProjection` + OpenGL ES 2.0 `MirrorDockGlRenderer`, Smart Crop (`122 px`) & 1:1 Fit (`240 px`) CarPlay Dock, Lijevo/Desno, klizači rezanja, birač 4 aplikacije i `BmwTouchAccessibilityService`.
- **v0.5.0–v0.5.1 (Faza 4B ✓)** — Nativni CarPlay Wi-Fi zvuk aplikacija (`type=102` AAC-LC 48 kHz ChaCha20 UDP RTP + phase-locked `PT=0xD4` AudioSync), `AudioPlaybackCapture`, atomski SurfaceFlinger rebind pri rotaciji, RTSP `CSeq` usklađivanje i otpornost `/feedback` keep-alivea.
- **v0.6.0–v0.6.1 (Faza 4B ✓)** — Sigurno `ADJUST_MUTE` utišavanje mobitela, `AudioOwnershipStateMachine`, dinamički audio-only `RTSP TEARDOWN` + `modesChanged` kod FM tipki 1–8 bez pucanja slike, mid-session `RTSP SETUP` povrat za TuneIn/NewPipe, IPv4-first spajanje i ispravak rotacije.
- **v1.0.0 (Produkcija — aktualno)** — Tvornički OEM redizajn CarPlay Docka (vektorska baterija s punjenjem, uklonjen `Dodir OK`, full-bleed squircle ikone, vektorski Natrag/Početna), automatski 1× oporavak nakon ranog RTSP `EOF` i čistiji logovi za duga putovanja.
