# Catfish Battery UI checks

These tools exercise the production pages/APK. Browser fixtures contain only
unavailable telemetry and the normal default settings; never describe their
screenshots as live vehicle readings. The APK itself has no fixture data.

## Native pages on local firmware VMs

Test one firmware VM at a time, with its GUI visible: finish the current VM's checks,
restore its temporary settings, and close it before starting the next test VM.
Do not start multiple test VMs together or stop unrelated VMs owned by another task.
Use an explicit serial. Do not run
the legacy AVD sweep below while a firmware VM owns port 5580. From the repository
root, with the existing SDK and JDK available:

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
./gradlew :battery:testDebugUnitTest :battery:assembleRelease :battery:lintRelease \
  :battery:assembleReleaseAndroidTest
```

Install the release APK and
`battery/build/outputs/apk/androidTest/release/battery-release-androidTest.apk`
with `adb -s <serial> install -r --user <active-user> <apk>`. Both APKs must have
the same signer as the VM's existing app. If an older VM uses a different local
test signer, re-sign copies for that VM with its existing signer; never uninstall
or clear data to bypass a signature mismatch. An OEM install rejection needs an
error-specific solution; do not assume a failed or timed-out install succeeded.

```sh
python3 battery/tools/firmware-ui-check.py emulator-5594 out/ui-qa/p145
python3 battery/tools/firmware-ui-check.py emulator-5580 out/ui-qa/e245-n5
python3 battery/tools/firmware-ui-check.py emulator-5616 out/ui-qa/e371-a2
```

Confirm current profile/serial mappings before using those examples. The Python
3.9+ wrapper checks `ro.kernel.qemu`, reads the active user, runs day and night,
then restores the original night mode and cold-starts the app after ending the
instrumented process (without clearing any data). The instrumentation also rejects physical
hardware. It visits eight top-level tabs (including Schematic and Cells), all Settings sections,
and the production EVCC authorization / CAN odometer dialogs. It checks Later,
Cancel and invalid odometer input without saving it. The odometer dialog is
opened directly for layout checks even when the VM profile does not expose its
settings entry. Authorization is not granted or revoked; the popup's retry and
once-per-opening policy is covered separately by JVM tests.

It also checks that the title's data-status badge is visible on every page, the
two pack tabs select the matching content, and temperature legends align with their facts
even when capacity readings are unavailable.
Each capture requires a focused target window and uses the current display's `screencap` image.
Each theme exports 19 screenshots, text sizes/bounds and effective DPI through
the instrumentation result pipe. `coverage.json` records the device, active
user, system DPI, keyboard availability, theme results and restored night mode.
Inspect every screenshot, including keyboard overlap and day/night contrast.
A keyboard-focus capture on a VM with no installed input method does not verify
soft-keyboard behavior. Screenshots contain VM readings, never live-car evidence,
and stay under ignored `out/`. The sweep does not boot VMs, install packages,
clear app data, reset settings or edit EVCC grants.

## Read-only EVCC battery API audit

`BatteryApiAuditInstrumentation` checks what the installed Catfish application can
actually read through its existing EVCC grant. It does not grant permissions,
change source switches, write vehicle properties, request diagnostic mode or
operate the UI. This is an explicit device audit, separate from the VM-only UI
runner above. Running Android instrumentation may replace the Catfish process;
coordinate it with any other Catfish test and preserve app data. It does not
restart EVCC, Tailcat or OEM services.

Build the production APK and its matching test APK from the **same current
checkout, version and signing configuration**, with the audit runner selected:

```sh
./gradlew :battery:assembleRelease :battery:assembleReleaseAndroidTest \
  -Pbattery.testRunner=com.catfish.battery.BatteryApiAuditInstrumentation
```

The default runner remains `UiSmokeInstrumentation`. A previously built UI test
APK is not the audit APK; an old audit APK must not be paired with a newer
production APK. Verify the test APK's instrumentation component before running.
Use the device's explicit serial and active Android user, preserve history and
EVCC authorization with `install -r`, and use matching signers for both APKs:

```sh
adb -s <serial> install -r --user <active-user> <matching-release-apk>
adb -s <serial> install -r --user <active-user> \
  battery/build/outputs/apk/androidTest/release/battery-release-androidTest.apk
adb -s <serial> shell pm list instrumentation
adb -s <serial> shell am instrument --user <active-user> -w \
  -e readOnlyAudit true \
  com.catfish.battery.test/com.catfish.battery.BatteryApiAuditInstrumentation
```

Without `-e readOnlyAudit true`, the runner refuses to start the audit. EVCC API
major version 1 and existing `PROPERTY_READ` plus `PROPERTY_DIRECTORY` permissions
are required; missing access is reported, never changed automatically.

The bounded scope is CAPI, VEHICLE_AIDL and ADAPT_API directories matching `batt`,
`cell`, `charging_work` and `bms`. The G733 snapshot used for this investigation
resolved **125 unique selectors**; this is an observed directory count, not a
fixed result expected from every car. The implementation caps the collected
selectors at 400, pages each query at most 25 times, and reads batches of 25 for
three rounds with two seconds between rounds. It separately tries the seven
known missing capacity, energy, BMS SOC and cell-extrema IDs at CAPI area0. It does
not register a full-directory subscription or interpret an unavailable zero as a
valid reading.

The instrumentation result includes `path`, pointing to
`battery-api-audit.json` under the target app's external files directory. Use that
returned path rather than assuming an Android user storage location:

```sh
mkdir -p out/battery-api-audit
adb -s <serial> pull <reported-path> out/battery-api-audit/battery-api-audit.json
```

`PASS <count> scoped read-only selectors` means the audit completed and saved its
report. It does **not** mean all fields are supported, live or physically decoded
correctly. Inspect descriptor source/name/area/type, initialization, status,
source generation and repeated samples separately. The report contains private
vehicle values and must remain under ignored `out/`; do not commit the report,
screenshots, test APK or production APK.

## Legacy browser / disposable Android 11 checks

These older tools cover retained HTML fixtures and the disposable `geely_a11`
AVD. Use the firmware workflow above for the current native UI and vehicle ROMs.

From the repository root, with the existing SDK and JDK available:

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
bash gradlew -Dorg.gradle.java.home="$JAVA_HOME" \
  :battery:testDebugUnitTest :battery:assembleRelease :battery:lintRelease

mkdir -p out/ui-qa/classes out/ui-qa/html
javac -d out/ui-qa/classes \
  battery/src/main/java/com/catfish/battery/BatteryWebPages.java \
  battery/src/main/java/com/catfish/battery/BatteryWindowStyle.java \
  battery/tools/BatteryPageExport.java
java -cp out/ui-qa/classes com.catfish.battery.BatteryPageExport out/ui-qa/html
node battery/tools/check-layout.mjs out/ui-qa/html

python3 battery/tools/emulator-ui-check.py \
  battery/build/outputs/apk/release/catfish_battery_1.2_release.apk \
  out/ui-qa/android11-clean
```

Requirements: installed Chrome, Node with global WebSocket (Node 24 works),
Python standard library, and the existing `geely_a11` AVD. No npm/Python package
installation is needed. The browser check uses a private Chrome profile under
`$TMPDIR`, ephemeral loopback HTTP/CDP ports, and exports its JSON ledger.
It checks both themes at the EX5 WebView dimensions (2496x1176) and a smaller
1900x950 window, including aspect preservation and all 118 cell tiles.

The emulator sweep owns port 5580 for its whole lifetime. Do not run it if
that port is already in use. It starts a read-only Android 11 AVD, removes
only that disposable guest's inherited developer overlays, installs the
release APK, taps native tabs and Schematic/Cells through current UI bounds,
changes day/night, saves/reopens the default Settings, and captures screenshots.
It shuts down only its own emulator in `finally`. It does not use the car,
change another emulator, clear app data, or write back to the source AVD.

Inspect every resulting screenshot as well as the automated checks. SVG
aspect and viewport bounds do not prove text contrast, populated-history
readability, real charge logging, or head-unit STR survival.

## Battery-health logger (canspi, read-only)

Records the head unit's bigdata `canspi` snapshot once a minute so SOH
candidates (`HvBattSOCE`, `HvBattEgyCdn`, `HvBattPwrCdn`) can be compared with
SOC across a full charge. It runs as the adb shell user (no root) on the car, needs no APK
install, and only subscribes (CONNECT, SUBSCRIBE, DISCONNECT). It never
publishes to the broker.

```sh
battery/tools/canspi-log.sh start 60 1440   # every 60 s, stop after 1440 captures
battery/tools/canspi-log.sh status
battery/tools/canspi-log.sh stop
battery/tools/canspi-log.sh pull            # out/canspi-log/<time>/canspi.csv
```

The loop lives in `/data/local/tmp`, so it stops at the next head-unit sleep or
reboot. Run `status` after the car wakes. Captures are private vehicle data:
`out/` stays out of git. Offline check: the loop and CSV export were run
against a strict local fake broker that replays real snapshots. They have not
yet run on the car (`toybox nc` behaviour is untested).

## BECM SOH read (DID 0x496D, read-only)

Reads the dealer-tool SOH (`High Voltage Battery Health (SOH) - BECM`) through
Dxapp's installed `VehicleDiagIF` middleware, from the adb shell user. It
acquires diagnostic mode 5, sends only UDS `22 49 6D` to BECM `0x1635`, and
releases the channel. A VHAL guard requires `GEAR_SELECTION` and
`CURRENT_GEAR` = Park (4) before acquisition and every 125 ms during the read.

```sh
battery/tools/becm-soh/build.sh
battery/tools/becm-soh/run.sh --guard-only   # checks the Park guard, no middleware calls
battery/tools/becm-soh/run.sh                # reads 496D
```

This takes the car's diagnostic channel for a few seconds: run it parked, and
not while a workshop tool or OTA is active.
