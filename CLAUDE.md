# CLAUDE.md - IEDNavigator PRO

## Project Overview

Java desktop application for IEC 61850 protocol exploration and IED (Intelligent Electronic Device) simulation. Developed by Emilio Medina.

Operates in two modes:
- **Client**: Connects to remote IEDs via MMS/ACSE, discovers models, reads/writes data, monitors values, controls switches/breakers.
- **Server**: Simulates IEDs from SCL files (ICD/CID/SCD), responds to MMS client requests.

Additionally supports GOOSE messaging (publish/subscribe) and a GOOSE-over-UDP encapsulation for
routed networks (a didactic, non-standard format: it is not R-GOOSE). Sampled Values are **not**
available in the desktop app.

## Tech Stack

- **Language**: Java 11+
- **Build**: Maven 3.6+ (`pom.xml`) + batch/PowerShell scripts for Windows
- **GUI**: Swing with FlatLaf 3.2 look-and-feel
- **IEC 61850 Protocol**: iec61850bean 1.9.0 (com.beanit)
- **Network Capture**: pcap4j 1.8.2 (requires Npcap on Windows)
- **Native Access**: JNA 5.14.0, used by pcap4j to talk to Npcap (without it there is no GOOSE).
  libiec61850 (`iec61850.dll`) was removed in v4.14: it was loaded and never used
- **ASN.1**: asn1bean 1.13.0, jasn1 1.11.3
- **Logging**: SLF4J 2.0.9 + slf4j-simple

## Project Structure

```
src/main/java/com/iednavigator/
  IEDNavigatorApp.java       # Main window, entry point, wiring (~5600 lines)
  IEC61850Client.java        # MMS client: model discovery, reads, control (SBO/direct/cancel),
                             #   preflight, keep-alive, DataSet recovery
  IEC61850Server.java        # IED simulation from SCL files
  ConnectionManager.java     # Connect/disconnect, CID download and "Guardar CID"
  SclExporter.java           # Rebuilds a CID from the model the IED exposed over MMS
  ValorBda.java              # Correct text for any BasicDataAttribute (see below)
  GoosePanel.java, GooseModelSync.java, GoosePublisher.java, GooseSubscriber.java,
  GooseUdpBridge.java, GooseMap*.java
  ModelTreeBuilder.java, MonitorManager.java, PollingManager.java
  *Panel.java                # Reports, Dataset, DataModel, SettingGroups, ProtectionSettings, SclCompare
  SclReferenceUtils.java     # FCDA <-> model references, BDA <-> GOOSE value conversion
  I18n.java                  # Bundles in src/main/resources/i18n (es, en, pt, zh)
  SessionLog.java            # Per-session log file (see "Logs")
  Iec61850Dictionary.java    # Descriptions of LN classes, DOs, ServiceErrors, AddCauses
  ARQUITECTURA.md            # Architecture notes of 2026-06, kept as history (this file is current)
  bridge/                    # Headless REST bridge (BridgeMain, api/)
test/                        # Standalone test programs (see "Tests")
lib/                         # Pre-packaged JARs
installer/                   # resources/ is versioned; output/ is gitignored
```

## Build & Run

```bash
# Maven build (alternative; the project builds with compile.ps1, below)
mvn clean package -DskipTests

# Run
java --enable-native-access=ALL-UNNAMED -Djna.library.path=lib -jar target/ied-navigator-1.0.0-jar-with-dependencies.jar

# Day-to-day (what the project actually uses)
.\compile.ps1                              # compiles com.iednavigator into classes\
run.bat / dev.bat                          # runs from classes\
.\build_installer.ps1 -Version X.Y.Z       # builds the package the user runs (see below)
```

`compile.ps1` rebuilds `classes\` from scratch: it compiles into `classes.nuevo\` and swaps it in only
if javac succeeds (exit code 1 otherwise, and `classes\` is left untouched). Never compile tests or
anything else into `classes\`: whatever is there goes into the package.

Maven artifact: `com.iednavigator:ied-navigator:1.0.0`
Main class: `com.iednavigator.IEDNavigatorApp`

## Architecture Notes

- **Package**: `com.iednavigator`, with sub-packages `mando` and `bridge`.
- **IEDNavigatorApp.java** was monolithic (~6600 lines) and has been split into panels and
  managers that receive a small `Context` interface from it. It went down to ~3700 lines and is
  back to ~5600 after the 2026-11 redesign (menus, context bar, view options).
- **Listener/callback patterns**: Client and Server use listener interfaces to notify the GUI of events (connections, value changes, errors).
- **CachedValue**: Inner class in IEC61850Client for tracking attribute values with timestamps.
- **Who does what** (verified 2026-10-11 in the code, not deduced from names):
  - MMS client and simulated server: iec61850bean.
  - Control decisions in server mode (since 2026-11-12): package `com.iednavigator.mando`, the
    same control engine as the Android IEDsimulatorPRO (`ControlEngine`, `ControlPolicy`,
    `EstadoLocal`, `Terminacion`), copied with only the package changed and `android.util.Log`
    replaced by a local `Log`. Keep both copies in step: a fix in one belongs in the other.
    `IEC61850Server.write()` delegates to it; `start()` runs `EstadoLocal.inicializarModoYSalud`
    and `normalizar` before creating the `ServerSap`.
  - Virtual breaker panel (since 2026-11-12): `InterruptorVirtualDialog` (Tools → Virtual
    breaker, server mode only). It drives one switching device of the served model through
    `IEC61850Server` (`listarAparatos`, `maniobrarLocal`, `ponerLlave`, `ponerAutoridad`,
    `ponerRespuesta`, `ponerSincronismo`, `forzarPosicion`, `ponerCalidadInvalida`) and logs
    MMS and panel events via `ObservadorMando`. Changes go out by reports and through
    `onClientWrite`, so the tree, the monitor and active GOOSE publishers follow them.
    The instructor can also set mechanism failures (opening/closing: the order is accepted,
    nothing moves, negative CommandTermination with AddCause 16 after `tiempoFallaMs`), a
    discharged spring (close rejected, AddCause 9, CBOpCap Open), SF6 alarm/lockout (InsAlm,
    InsBlk, Health) and separate opening/closing times that pass through intermediate; they
    live in `EstadoLocal` and `ControlPolicy` rule 4b; the simulator has the same code since
    2026-11-12 (its maneuver window has the buttons). `ordenarAparato(ref, cerrar, origen)` is the direct order to the coils (panel
    and GOOSE) and respects the same failures. `BobinasGoose` wires the opening/closing coils
    to boolean data of received GOOSE (rising edge only, so retransmissions and a signal
    already true do nothing), fed by `GoosePanel.agregarOyenteGoose`.
    A breaker modeled per pole (one XCBR per phase plus a three-pole one, a single CSWI) moves
    as one: `posicionesVinculadas` adds the XCBRs without their own CSWI when the LD has only
    one commanded XCBR (`test/TestInterruptorPolos`, `test_interruptor_polos.cid`).
    `test/TestInterruptorVirtual`, `TestFallasInterruptor`, `TestBobinasGoose`.
    Since 2026-11-19 the window follows the course reference tool: a fixed 360 px main
    window (identity, MMS / GOOSE Pub / GOOSE Sub LEDs, symbol, LOCAL|REMOTO, ABRIR/CERRAR,
    52a/52b, last event) and separate windows from its menu (instructor panel, event log,
    connection data, GOOSE subscription, GOOSE publishing). Widgets in `VintComponentes`
    (painted by hand: FlatLaf overrides the colors of a selected toggle). Local buttons work only
    in LOCAL and, like that tool, the panel and GOOSE reject "already in position", "moving" and a
    position forced by the instructor (MMS still goes through the control engine). GOOSE
    subscription is `SuscripcionGoose`: typed by hand (APPID hex, goCbRef, data index, optional
    source MAC), states from the frame's TAL, rising edge, first boolean of a structure; saved in
    Preferences `iednavigator/vint`; trip acts in LOCAL, close does not. `BobinasGoose` is kept
    for its test only. `test/TestSuscripcionGoose`, `TestVentanaInterruptor`,
    `TestGooseInterruptor` (real `GoosePanel` in internal loopback, fake `Context` by `Proxy`).
  - Mode and behaviour (since 2026-11-12): `Beh` is derived from the LD mode (`LLN0.Mod`) and
    the LN's own `Mod` as in IEC 61850-7-4 annex A (`EstadoLocal.comportamiento`), at start
    (`derivarComportamiento`), when a client operates a `Mod`, when `Mod.stVal` is edited in
    the tree, and from the server panel button "Modo test del IED" / the tree's right-click
    "Modo" submenus. A command on `Mod` itself skips the Beh/Test rules (otherwise an LN in
    test or off could not be brought back). `test/TestModoTest`. Same code in the simulator.
  - Substitution (2026-11-16, IEC 61850-7-3 FC=SV): `mando/Sustitucion` (same file in the
    simulator). With subEna the server publishes subVal/subMag/subCVal and subQ marked
    "substituted"; process changes meanwhile are kept, not published, and come back with
    subEna=false (`IEC61850Server.write`, `publicarCambiosDeMando`, `setDataValue`). The client
    tree menu has "Sustituir valor…" (DOs with subEna) and "Escribir valor…" (attributes with FC
    CF, DC, SP, SV, SE, BL; `IEC61850Client.escribirTexto` rejects text that does not fit the
    type instead of writing the old value). `test/TestSustitucion`, `TestSustitucionCliente`.
  - GOOSE capture and publishing: the project's own code (BER encoding, retransmission) on
    pcap4j/Npcap.
  - Sampled Values: not available (the SV tab is commented out in `IEDNavigatorApp`; the REST
    bridge's `/sv` route went with libiec61850). If ever done, it will be pcap4j and own code.
  - libiec61850: removed in v4.14 (`native_lib/`, `lib/iec61850.dll`, the bridge's `SvApi`, the
    startup check and its texts). JNA stays, because pcap4j needs it. `build_installer.ps1`
    replaces the template's `lib\` with the repo's, so the DLL does not come back from an old
    package.
- **Dependencies bundled in `lib/`**: JARs are committed to the repo alongside Maven; build scripts reference both.

## Main window layout (redesign of 2026-11)

UI only; no IEC 61850 logic changed. Colors and fonts live in `Estilo` (system fonts: Segoe UI and
Consolas, created with FlatLaf `FontUtils.getCompositeFont` so CJK text has a fallback; accent
#1F5FBF; dark title bar). Consolas only for references, values, the log and shortcuts. Cards have a
1 px border and 8 px radius; `TitledBorder` is restyled globally (bold 12 px title over a faint top
line, no box). Ver › Densidad compacta changes everything in `aplicarDensidad()`: tree rows 20/24,
tables 24/28 (monitor and any table still on the default height), outer margin and gaps 8/12. Text
and background pairs are kept at 4.5:1 or more (checked in a test); Consolas sits high when
centered, so the monitor value/time cells and the host:port field add top margin. The window is:

- Menu bar: Archivo (load, recent, export monitor/log, exit); Simulación in Server / Conexión in
  Client (title and items follow the mode: start/stop or connect F5; port, check, release; polling,
  interval, read all, timeout; mode radios); Ver (log Ctrl+L, tree, properties Ctrl+M,
  expand/collapse, group DO by FC, descriptions, compact density, theme: saved in Preferences
  `view.*`); Herramientas (get/save CID, HTML report, Compare SCL and GOOSE map in their own
  non-modal `JDialog`, created once and hidden on close; Language submenu; Preferences); Ayuda.
- `PanelPropiedades` (2026-11-15), under the tree in a vertical split, collapsible and with its
  height remembered (`view.props.*`): the selected node in the standard's terms (CDC with its
  origin, type, FC, value, quality, time). It replaced the Data Model explorer (a second tree of
  the same model whose Export XML wrote nothing); its CDC and descriptions come from
  `ArbolCeldaRenderer`, so the tree and the panel agree. Mnemonics come from the
  bundles (`menu.x.mn`). Simulación › Modo test del IED and Herramientas › Interruptor virtual…
  call `alternarModoTest()` / `abrirInterruptorVirtual()` (main was merged in on 2026-11-14).
- `BarraContexto`: one 48 px row. Left (grows): IED, "model · vendor · cfg", a fixed 220 px slot
  (Server: SCL file button; Client: editable `host:port` that writes `tfHost`/`tfClientPort`) and, in
  Server only, the Test mode toggle (sets LLN0.Mod of every LD; enabled while the server runs). Right (fixed widths, computed from the
  longest text of the four bundles so switching mode or language moves nothing): Server | Client,
  status pill (server running shows `IP:port`), main button (F5; accent fill to start/connect,
  outline to stop/disconnect). Port, timeout and polling are in the Simulación/Conexión menu; the
  old Server/Client panel fields still exist, unlaid out, because the rest of the code reads them.
  It reads the window state from a 400 ms Swing Timer (`refrescarContexto`). The library does not
  report connected clients. No bottom status bar (it is built but not shown: `lblStatus` carries
  the error the pill shows).
- Left card: the model tree. `ModelTreeBuilder` merges a DO's FC variants into one node
  (`NodeInfo.variantes`; control looks for the CO one; Ver › Agrupar DO por FC off restores one DO
  per FC). `ArbolCeldaRenderer` draws each row as symbol · name · FC · value · description. Symbols
  and colors come from `SimbolosArbol`, which the legend also uses (keep them in one place): icon per
  node type and per LN class group, breaker icon for a Pos and its stVal by state, value colored by
  state (substation convention: red closed/energized, green open/de-energized, orange warning;
  accent otherwise), violet name for FC=BL, blue
  for monitored, one color per FC tag. FC and `= value` only on DAs; `q` only when not good,
  `t` only as time of day with ms; description (SCL or dictionary, loaded in the background)
  always on LD/LN, on DOs only on hover or selection, never when it repeats the name or LN class,
  truncated first. `ArbolUI` (a `FlatTreeUI`) paints vertical indent guides only, full-width hover,
  a 2 px accent bar on the selection and an amber fade when a value changes (`NodeInfo.ponerValor`
  stamps `resaltarDesde`; every tree value update must go through it). Row height 20/24 px by
  density. `BuscadorArbol` filters (debounced 250 ms; index, matching and the lightweight copy model
  are built on its own background thread, the EDT only swaps the model; the real tree is untouched;
  `original(node)` maps back): 157k nodes search in ~100 ms with the EDT busy at most ~50 ms.
  Double-click, Enter and the context menu add to the monitor (no in-row button); read/edit stay in
  the context menu.
- Right: five tabs (Monitor, Reports, GOOSE, Ajustes = Setting Groups above + SP below, Datasets)
  with a `BotonRegistro` at the right end of the tab row (FlatLaf `JTabbedPane.trailingComponent`;
  badge = warnings/errors since the log was last opened, amber or red). `PanelRegistro` is hidden by
  default (Ver › Registro, Ctrl+L, the button, its ✕); open, it is docked below the tabs at ~190 px.
  The window keeps that height itself (`ajustarAltoRegistro` on resize; `recordarAltoRegistro` when
  the user releases the divider): the split's resizeWeight alone left it at its minimum. Levels are
  guessed from the text, filters, ×N grouping on screen only. `SessionLog` is unchanged.
- Monitor bar: in Client mode it also shows the watchlist count and its Clear (what polling reads).
- Empty tree: title, text, the `server.usage` steps (Server) and Load SCL / Connect.
- Monitor: a ~40 px bar with no title (count pill, Client watchlist | filter, FC, Remove enabled
  only with a selection, Clear… with confirmation); header 26 px, rows 24/28 px by density, faint
  horizontal separator, no vertical lines. `MonitorCeldaRenderer`; column 1 holds the `MonitorItem`
  (path, FC, change times); quality comes from the DO's `q`; changed rows fade from amber in 1.5 s
  (`timerResalte` runs only while a row is fading; `MonitorManager` starts it via `alResaltar`).
  The whole table is the drop zone; the drop hint is painted inside the empty table only.

## Key IEC 61850 Concepts in Code

- **SCL files** (ICD/CID/SCD): XML configuration files describing IED data models. Parsed by iec61850bean's `SclParser`.
- **Functional Constraints (FC)**: ST (status), MX (measurement), CO (control), CF (configuration), etc.
- **Data model hierarchy**: Server > LogicalDevice > LogicalNode > DataObject > DataAttribute.
- **Control operations**: `IEC61850Client.selectControl()` / `executeControl()` (SBO in two
  steps), `operateControl()` (direct), `cancelControl()`. `preflightControl()` reads the
  conditions that govern an order (Beh, Loc, CILO, blocks) before sending it.
- **GOOSE**: Generic Object Oriented Substation Event - Layer 2 multicast messaging (EtherType 0x88B8).
- **Sampled Values (SMV)**: Streaming measurement data at Layer 2. Not implemented in the desktop app.

## Important Conventions

- Windows-first development: batch/PowerShell scripts, Npcap dependency.
- Comments, log messages and the user-facing texts are in Spanish; this file is in English.
- Logging: see "Logs" below.
- GUI uses color-coded tree nodes for state indication.
- CSV export available for monitored data.
- Built installer packages land in `installer/output/`, which is **gitignored**. The
  installer sources that *are* versioned live in `installer/resources/`
  (`INSTALAR.bat`, `README.txt`, `LEAME.txt`); `build_installer.ps1` copies them from
  there, never from a previous release.

### Reading values: never `getValueString()`

`BasicDataAttribute.getValueString()` in iec61850bean 1.9.0 returns `null` for INT8U,
INT16, INT16U and INT64, and the raw bytes (`"[11, 0, 0, ...]"`) for FLOAT64. Use
`ValorBda.texto(bda)`, which reads each type with its own getter. Before it existed, those
values were blank in the tree and the monitor, and were dropped from exported CIDs.

### Types according to the standard: `CatalogoIec61850`

MMS carries encoding types, not IEC 61850 types: an ENUMERATED arrives as an 8-bit integer,
and Check and Dbpos are both a 2-bit bit-string (iec61850bean makes every 2-bit bit-string
outside FC CO a `BdaDoubleBitPos`, so an Ed2 tracking `Check` in FC SR becomes Dbpos). Do not
"fix" the object: `BdaCheck` hard-codes FC CO and the attribute would stop being readable.
`CatalogoIec61850` gives the standard type (`tipoNorma`) and the names of the standard
enumerations (`nombreEnumerado`, `valorPermitido`); the HTML report uses it. A 0 in
`Beh`/`Mod`/`Health`/`SIUnit` coming from an SCL file means "not configured", not a violation;
it only matters when it was read from the device.

`ConformidadIec61850` builds on it for the report's conformity column and summary: FC/type by
attribute name (checked against 6.2 million attributes of 163 vendor SCL files with no false
positives), standard enum values (not in FC CO, which are command parameters; substitution
values in FC SV are a warning), Quality validity, and 1970 / unsynchronized timestamps.

### Texts and i18n

All user-facing text goes through `I18n.t(key, args...)`, with the key present in the four
bundles (`messages.properties`, `_en`, `_pt`, `_zh`). `build_installer.ps1` runs a parity
check and fails if a key is missing. `I18n.t` uses `MessageFormat`, which puts a thousands
separator in integers: pass ports, counts meant as identifiers and milliseconds as
`String.valueOf(n)` (a port showed as `10,102` until this was fixed). No apostrophes in
the texts: `MessageFormat` eats them.

### Tests

There is no JUnit suite. `test/` holds standalone programs with a `main` that print
`OK` / `FALLA` and end with `TODO OK`. Compile and run one with:

```
.\compile.ps1
javac -encoding UTF-8 -cp "classes;lib\*;test" -d test test\TestX.java
java  -cp "classes;lib\*;test" TestX
```

Several start a local `ServerSap` on a high port; `TestHeartbeat.AgujeroNegro` is a TCP
proxy that stops forwarding without closing, to reproduce a silent link loss.
Relevant ones: `TestHeartbeat`, `TestCtlModelLectura`, `TestEnumAncho`, `TestI18n`.
`TestCabeceraIp` checks the server header follows an IP change (fake context, no network change).
`TestGooseReapertura` needs real hardware: a Wi-Fi adapter that rejects frames with a
foreign source MAC (pass its IP and its permanent MAC while Windows uses a random one).

### Logs

- `<package>\logs\session-*.log` is the **authoritative record** of a session: everything
  shown in the GUI log panel, written to disk first. Look here first.
- `iednavigator.log` next to the executable only captures standard output.
- `build_installer.ps1` preserves `logs\` across rebuilds and keeps it out of the ZIP
  (those logs contain IPs and site names).

### Connection keep-alive

Some IEDs abort the MMS association after a period with no requests (measured: 90 s on an
Ingeteam; a feeder relay reported on 2026-11-16 cut with RST about a minute after the 60 s
read). `IEC61850Client` sends a minimal read after 20 s of silence (`KEEPALIVE_MS`;
`test/TestInactividadEquipo` puts a proxy that cuts after 45 s idle in between). Every request to the IED
must go through `mms()`, `leer()` or `escribir()` in that class: they record the time of
the last traffic, and the keep-alive only fires in silence. Concurrent requests from
different threads are safe since the shadow `ClientAssociation` serializes them.

### Periodic tasks: `scheduleWithFixedDelay`, never `scheduleAtFixedRate`

On Windows `System.nanoTime` keeps counting while the PC hibernates, and
`scheduleAtFixedRate` catches up every missed execution back to back. After 6 days of
hibernation a simulated IED sent ~517,000 GOOSE heartbeats at ~340 frames/s for 25
minutes; with polling on, a real IED would have received thousands of read rounds in a
row. Every periodic task in `com.iednavigator` uses `scheduleWithFixedDelay`;
`test/TestPlanificadorHueco` checks it.

### Patched library classes

`src/main/java/com/beanit/iec61850bean/` shadows classes of iec61850bean 1.9.0 (they win
because `classes` comes first in the classpath). Each file says why and what changed:

- `Fc.java`: unknown functional constraints no longer take the whole Logical Node down.
- `ServerModel.java`: a Logical Device no longer lists the DataSets of another LD whose
  name starts the same (`Ln1` / `Ln1_X`). Original v1.9.0 source, verified instruction by
  instruction against the jar, one change.
- `SclParser.java`: original v1.9.0 source, verified against the jar compiled with
  `--release 8`, two changes:
  - each element of an array of attributes takes the value of its own DAI/SDI `ix` (the
    library gave all of them the first one's). Related: server mode no longer expands DA
    arrays into `crvPts00..NN` (`IEC61850Server.expandSclArrays`); SDO and BDA arrays are
    still expanded because the library does not build them;
  - every DA declared `fc="SG"` is also created as `SE` (the edit buffer of the same
    setting, IEC 61850-7-2). Without it, a DataSet with an `fc="SE"` FCDA rejected the
    whole file; the NARI's `dsSetting1` is one (`TestSgComoSe`).
- `ClientAssociation.java`: original v1.9.0 source, verified against the jar compiled with
  `--release 8` (only the `ldc`/`ldc_w` offsets differ), two changes. First: the receiver no longer
  discards the information reports that carry a list of variables. They are `LastApplError`
  (why a control was rejected, with its AddCause) and `CommandTermination` (how an operation
  with enhanced security, ctlModel 3 and 4, ended). They go to an
  `InformationReportListener`; `IEC61850Client` registers `TerminacionComando.Buzon` when a
  control starts, and the control dialog waits for the termination before reading `stVal`
  (`test/TestTerminacionComando`).
  Second change: `encodeWriteReadDecode()` is `synchronized`. The original allowed one
  request in flight but did not enforce it (shared output buffer, response queue and expected
  invoke id), so the polling thread, the control dialog and the keep-alive could cross
  responses and break the association (`test/TestPedidosConcurrentes`).
- `ServerAssociation.java` (since 2026-11-12): the IEDsimulatorPRO's patched copy, with only the
  reference to `Terminacion` moved to `com.iednavigator.mando`. Its changes are documented
  one by one in the simulator's `PARCHES-LIBRERIA.md` and marked `PARCHE IEDSimulator` in the
  file. In short: ctlModel 3 and 4, SBOw/SBO/Cancel and the full control structure now reach
  `write()` (the original answered "unsupported" and only passed `ctlVal`); a rejection sends
  `LastApplError` with AddCause and answers object-access-denied; an accepted Oper with
  ctlModel 3/4 sends `CommandTermination`, possibly deferred (`Terminacion`).
  `test/TestServidorMando` maneuvers a ctlModel-4 CSWI with the app's own client.
  Known: changing the command authority (`ponerAutoridad`) changes `Loc` in the model but the
  library cannot report it (`setValues` needs a mirror copy); the same happens in the simulator.
- `BdaReasonForInclusion.java` (since 2026-11-15): original v1.9.0 source rebuilt from the jar,
  one change. A report's ReasonCode is **sent** with 6 bits (`84 02 02 04` for GI) instead of
  7; the 7th bit (application-trigger) is sent only when set. With 7 bits the commercial tool
  dropped the association 1 ms after the first report (GI or integrity); its own simulator
  sends 6. The class size stays 7 so the client still **accepts** 6 and 7 bits
  (`setValueFromMmsDataObj` rejects a longer bit-string). `test/TestMotivoReporte`.

- `BdaSvOptFlds.java` (2026-12-08, own class): the `SvOptFlds` basic type (MSVCB/USVCB
  `optFlds`, `LTRK.MsvcbTrk.optFlds`), a 5-bit bit-string. The library did not know it and
  rejected every merging-unit CID (Hitachi SAM600) with "Invalid bType: SvOptFlds";
  `SclParser` creates it. Its `BdaType` is `OPTFLDS` (the library has no generic bit-string
  type); `TiposIec61850.bType(bda)` and `CatalogoIec61850.tipoNorma` recognize the class and
  say `SvOptFlds`, so the properties panel and `SclExporter` do not call it OptFlds.
- `DataDefinitionResParser.java` (2026-12-09): original v1.9.0 source (sources jar from Maven
  Central), one change. The client decoder only knew bit-strings of 13, 10, 6 and 2 bits:
  `retrieveModel()` failed with "Unknown data type received ....optFlds" against a merging unit
  (SAM600 `LTRK.MsvcbTrk.optFlds`, FC SR) or a server serving its CID. A 5-bit bit-string is
  now a `BdaSvOptFlds`. `test/TestSvOptFldsCliente` (optional CID argument).
- Own classes in the same package (not shadows), 2026-11-15: `NodoFcDeLn` (reading a whole
  FC of an LN, `LLN0$ST`, which the commercial tool does on discovery; hooked in `ServerModel`,
  `test/TestLecturaFcDeLn`) and `ReferenciasEnReporte` (inserts the data references when a
  report's OptFlds asks for data-reference; the library's Urcb announced them without sending
  them; hooked in `ServerAssociation.sendAnMmsPdu`, `test/TestReferenciasReporte`).
  `SclParser` also reads `dataRef`/`configRef` and creates the SGCB from `<SettingControl>`
  (`test/TestSgcbSimulador`).
- `ReportadorBrcb` (2026-11-15, own class): buffered reports. The library's `Brcb` holds data
  only: RptEna=true was accepted and nothing was ever sent. `ServerAssociation.getWriteResult`
  sends every FC=BR write to it (`fc == Fc.BR` branch) and `cleanUpConnection` tells it the
  association closed (RptEna goes false, buffering goes on). It extends `Urcb` only to sit in the
  library's `chgRcbs`/`dupdRcbs` lists. Buffer of 1000 entries (BufOvfl when an unsent entry is
  dropped), 8-byte EntryID, resync from the last sent entry or the EntryID the client writes,
  PurgeBuf, GI, IntgPd, BufTm. Engines live in `ServerModel.reportadoresBrcb`. The same commit
  fixed the URCB OptFlds write, which checked the current value instead of the written one and
  rejected every write once the SCL set dataRef/configRef. `test/TestBrcb`; checked with the commercial tool
  (GI, dchg and resync after reconnect). SqNum stays INT8U as the library models it (8-1 says
  INT16U for a BRCB).
  Client side (2026-11-15): `IEC61850Client` remembers the last EntryID received per BRCB
  (static map keyed `host:port|RptID`, so it survives a reconnect) and writes it before RptEna
  (`enableReportingRetomando` returns `Retoma` NINGUNA/RETOMADO/RECHAZADO; a rejected EntryID
  still enables). The Reports tab adds Entry time and EntryID columns, logs the resync and
  warns on BufOvfl. `test/TestBrcbCliente`. The RCB table reads each RCB's values in the
  background when loaded (`IEC61850Client.leerRcb`; before, DatSet/TrgOps showed defaults until
  enabled). A report's values are captured in the receiving thread (`ReportsPanel.Captura`):
  they are the client model's nodes and the next report overwrites them. A member that is a
  whole DO shows its main value (stVal, general, mag...). `test/TestValorMiembro`.

When upgrading iec61850bean, check whether each defect is still there before dropping
the shadow class.

## Releasing: order matters

`main` is not just the default branch — **pushing it publishes**. GitHub Pages serves
`index.html` from `main` at `/`, and release tags are cut from `main`. There is no
staging step.

Publish a release in this order, and do not reorder steps 3 and 4:

1. `.\build_installer.ps1 -Version X.Y.Z`
2. Verify the package: run `INSTALAR.bat` and launch `IEDNavigatorPRO.exe` from the
   built folder.
3. **Publish the GitHub release** with the ZIP as its asset.
4. **Only then** update the download link in `index.html` and push `main`.

The version the app shows (About, window title, session log header) comes from the
`-Version` of step 1: `build_installer.ps1` writes `classes\version.properties` (version and
commit, `+cambios` if the tree had uncommitted changes) and `Version.java` reads it. There is
nothing to edit in the code per release. Run from the repo it says "en desarrollo".

Doing 4 before 3 leaves the landing page's download button pointing at an asset that
does not exist yet — a 404 on the main call to action, live, for as long as the release
stays a draft. This happened with v4.13.2.

### Testing a change the user will try

`compile.ps1` writes to `classes\`. **That is not what the user runs.** The desktop
shortcut points into `installer\output\<version>_Setup\`, which only changes when
`build_installer.ps1` runs.

So "it compiles" is never the end of a change the user is about to test. Repackage
first, then confirm the class timestamp inside the package is newer than the edit:

```bash
ls -l installer/output/<version>_Setup/classes/com/iednavigator/<Changed>.class
```

This cost four rounds of "I tested it and nothing changed" in the week of
2026-09-07 alone. The user is not testing the repo; they are testing the package.

`build_installer.ps1` renames the package folder before deleting it: if anything holds it
(the app running from there, an Explorer window, a console whose current directory is
inside), it stops without deleting anything. Close whatever holds it and rerun.

### Driving the GUI for a test

The GUI can be tested from PowerShell (screenshots with `System.Drawing`, clicks with
`user32` `SetCursorPos`/`mouse_event`, keys with `SendKeys`). Two things that block it:

- An **elevated window** in the foreground (e.g. the network adapter properties) makes
  `SetCursorPos` return `False` and swallows every click. Ask the user to close it.
- If the user is working on the same desktop, clicks can land in their windows. Stop and
  ask before continuing.

### Branching

- **Chores** (`.gitignore`, config): straight to `main`. A branch buys ceremony, not
  protection.
- **Code, installer, landing** (`src/`, `build_installer.ps1`, `installer/resources/`,
  `index.html`): via branch. A mistake here reaches users immediately.

### Untracking files that are already committed

`git rm --cached <path>` does not delete anything *on the branch where you run it*, but
when that commit reaches `main`, git applies it as a deletion of tracked files and
**removes the working-tree copies** — including on anyone else's next `git pull`. Back
up first, or restore afterwards without re-adding to the index:

```bash
git restore --source=<commit-before> --worktree -- <path>
```

## Common Tasks

- **Dictionary (help dialog)**: hand-written entries live in `Iec61850Dictionary.java`; names
  the standard defines and were missing are in `src/main/resources/diccionario/norma.tsv`
  (LN, CDC, DO, DA, written from 7-4/7-3/7-2), and vendor DOs in `do_fabricante.tsv`
  (explained from the vendor's own SCL `desc` and manual, never invented). Load order is
  hand-written > norma > vendor, all with `putIfAbsent`. Vendor LN prefixes and LD names are
  the `vp(...)` and `VENDOR_LD_GROUPS` tables in the Java file. On top of that, the dialog
  shows the `desc` of the loaded SCL for the selected node (`DescripcionesScl`): in client
  mode that is the CID downloaded from the IED, if it serves one. The help never names
  brands. `test/TestDiccionarioTablas`, `test/TestDescripcionesScl`.
- **Add new data type formatting**: `ValorBda.texto()` for the raw text, `formatValue()` in
  `IEC61850Client.java` for enum decoding, `GoosePanel.formatEnumValue()` for SCL enums.
- **Modify GUI layout/tabs**: the tab content lives in its own `*Panel.java`; the frame and
  the wiring are in `IEDNavigatorApp.java`.
- **Add new protocol features**: Extend `IEC61850Client.java` or `IEC61850Server.java`.
- **Modify GOOSE behavior**: Edit `GoosePublisher.java` / `GooseSubscriber.java`.

## GOOSE-DataModel Bidirectional Sync Architecture

### Data Model -> GOOSE (forward)
When a value is changed in the server data model (via GUI tree), the change propagates to GOOSE publishers:

1. `setSelectedNodeValue()` / context menu dialog calls `server.setDataValue(ref, value)`
2. For single publisher: `updateGoosePublisherValues()` syncs all FCDA members from server model
3. For multi-publishers (`activePublishers`): `propagateValueToPublishers()` does the same per-GoCB

### GOOSE -> Data Model (reverse)
When a value is changed from "GoCBs del Modelo" (right-click context menu), it propagates back to the server data model:

1. `changeGoCBState()` / `setPublisherDataValue()` updates publisher and publishes GOOSE
2. Then calls `syncPublisherToServerModel(gcbIndex, dataIndex)` to write back to server model
3. Server model update triggers the monitor refresh via `updateServerMonitorValues()`

### Key helper methods (now split between `GoosePanel.java`, `GooseModelSync.java` and `SclReferenceUtils.java`):
- `buildModelRefFromFCDA(member)` - Converts FCDA string (`ldInst/LN.DO.DA [FC]`) to iec61850bean reference (`IEDNameLDInst/LN.DO.DA`) using `loadedIedName`
- `extractFcFromMember(member)` - Extracts Functional Constraint from `[FC]` suffix
- `convertBdaToPublisherValue(bda, targetType)` - Converts BDA value to GoosePublisher DataValue type (forward)
- `convertPublisherValueToString(dv)` - Converts publisher DataValue to string for server model (reverse)
- `findDataSetForGoCB(gcb)` - Finds the SclDataSet matching a GoCB's datSet name
- `syncPublisherToServerModel(gcbIndex, dataIndex)` - Writes publisher value back to server model

The `loadedIedName` field stores the IED name from the SCL file, set during `parseGoCBsFromScl()`.

## Known Considerations

- GOOSE Layer 2 multicast has limitations on Windows (noted in documentation).
- The connection timeout is configurable from the client panel ("Timeout (s)", default 10).
- iec61850bean drops the GO functional constraint: GoCBs are not in the MMS model. They are
  only known when the IED serves its CID as a file, and a CID rebuilt by `SclExporter` has
  no `GSEControl`.
- Over MMS a setting (FC=SG) only returns the active group. Reading the others requires
  `SelectEditSG`, an action on the relay; `SclExporter` deliberately exports only the
  active group, marked with `sGroup`.
- `IEC61850Client.recuperarDataSetsTolerante()` calls three private methods of
  `ClientAssociation` by reflection. When upgrading iec61850bean, check they still exist.
- Removed in v4.14 (2026-11-20), all still in git history: the old `com.iedexplorer` package
  (renamed to `com.iednavigator` in 2026-06), `lib/com` + `lib/META-INF` (a byte-identical
  unpacked copy of `iec61850bean-1.9.0.jar`, never on the classpath), and the 2026-06 v3.6
  package (`IEDNavigator_v3.6/`, `build_v36.ps1`).
- Open items, measurements and the history behind these notes are in `BITACORA.md`
  (not versioned: it contains IPs and site names).
