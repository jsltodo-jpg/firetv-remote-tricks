# Fire TV remote tricks (no root)

Two things Amazon's menus will not let you do, done over ADB on a stock Fire TV:

1. **Put any IR code on the Fire TV remote's Power button.** Useful when your TV or projector
   brand is not in Amazon's "Equipment Control" list (ours: a Putrims K12 projector, which also
   ignores HDMI-CEC). One press of Power now turns the projector on and off.
2. **Remap the four app buttons** (Prime Video, Netflix, Disney+, Peacock / Amazon Music) to
   apps you actually use, plus two extras: reconnect a Bluetooth soundbar on wake, and hold a
   lip-sync delay for Bluetooth audio.

Tested on a Fire TV Stick 4K Max (AFTKM, Fire OS 8.1.8.5) and a Hisense Fire TV Edition
(AFTOLCBC82, Fire OS 8.1.8.0), late 2026. Fire OS updates may break either trick.

## 1. Custom IR code on the Power button

### How it works
Fire OS gives the remote its button tables through a small system app,
`com.amazon.device.bluetoothkeymaplib`. Its `KeyMapService` is exported **with no permission**,
so ADB (and any normal app) can call it:

```
am startservice -n com.amazon.device.bluetoothkeymaplib/.service.KeyMapService \
  -a com.amazon.device.bluetoothkeymap.action.KEYMAP_SYNC \
  --es address <remote MAC> --es action <action> --es json '<json>'
```

| action | what it does | json |
|---|---|---|
| `full_sync` | erases every table on the remote and writes yours | `{"TableUpdate":{"<name>":{"ID":"<uuid>","Power":[...],...}}}` |
| `state_switch` | makes a table the active one | `{"StateChanged":{"NewStateID":"<uuid>","ToggleBitRegister":0}}` |
| `instant_blast` | remote fires a code right now, stores nothing | `{"InstantFire":[<IR action>]}` |

An IR action looks like
`{"CommandType":"IR","Frequency":38028,"DutyCycle":33,"IRCode":["896s447s55s168s..."],"PostDelay":0,"Repeat":0,"RepeatType":"Basic","ToggleBitMask":0}`.
The numbers are on/off times in **10 microsecond units**, joined by `s`. A normal Bluetooth key
press is `{"BTCommand":"BT_KEYPRESS","CommandType":"BT"}`.

Key names on the newer Alexa Voice Remote (PID `0x042F`): Power, VolumeUp, VolumeDown, Mute,
Up, Down, Left, Right, Select, Back, Home, Menu, PlayPause, Rewind, FastForward, Voice,
GuideLive, PrimeVideo, Netflix, Partner1, Partner2.

Found by decompiling `BluetoothKeyMapLib.apk` and `com.amazon.tv.devicecontrol.apk` with jadx,
and by capturing Amazon's own payload: start Equipment Control > Change TV > any brand, then
`logcat | grep "CUSTOM TABLE payload"` prints the full JSON Amazon sends.

### Do it
1. Turn on ADB on the Fire TV (Settings > My Fire TV > Developer options > ADB debugging) and
   install `adb` on your computer.
2. Find your device's NEC IR code (address byte + command byte). The defaults in
   `build_payload.py` (`0x01` / `0x40`) are the Putrims K12 power button.
3. Press any button on the remote (it only listens while awake), then run:
   ```
   cd remote-custom-ir
   ./write_to_remote.sh <fire-tv-ip> 0x01 0x40
   ```
4. The log lines at the end should say `Status:update_success`. Press Power.
   - `Status:update_failed Reason:Remote is not available` means the remote fell asleep. Nothing
     was written; press a button and run it again straight away.
   - The script finds the remote's Bluetooth address itself (the paired device with the HID input
     profile). If that fails, pass it in: `REMOTE=AA:BB:CC:DD:EE:FF ./write_to_remote.sh <ip>`.

`build_payload.py` sends the code **twice, 1.5 s apart**, because the K12 asks "turn off?" on
the first press. Add `--once` if your device toggles on a single code.

### Gotchas
- **Amazon writes its own table back** on its own schedule (stick sleep, wake, and again ~2.5
  minutes after wake). Our code was wiped within a day. The fix is the `RemoteGuard` part of
  the app below: it watches the log for any write it did not make and writes yours back 4
  seconds later (at most 6 times per 10 minutes, so it never fights forever).
- Do not change the saved TV in Equipment Control afterwards: that makes Amazon re-sync.
- `full_sync` erases every table, so any volume IR Amazon set up for your TV is gone. Our table
  keeps Volume and Mute as Bluetooth presses (our soundbar is on the stick's Bluetooth).
- The remote is only reachable while awake. A home automation system cannot turn the device
  on through the remote by itself; use an IR blaster for that.
- If **only Power works and every other button is dead**, the remote lost its Bluetooth
  pairing (IR needs none). Re-pair it.
- `write_to_remote.sh` is a cleaned-up, plain-`adb` version of the scripts we used. Checked on a
  real stick: the JSON it builds is byte-for-byte what runs on our remote, the address lookup
  finds the remote, and Fire OS accepts both commands. The final write needs the remote awake at
  that moment, so press a button first.

## 2. The remap app (`remap-app/`)

A tiny Android app (no Gradle, built with the plain SDK tools) with three parts:

- **`RemapService`**: app buttons open your apps. On Fire OS, Amazon's key policy eats the app
  buttons before an accessibility service sees them, so the app instead **follows Amazon's own
  button log**. Older remotes log `OZ-DCS:KeyPressReceiver: Remote button pressed ... KEYCODE_APP_2`;
  newer ones log an `ActivityTaskManager: START ... amzns://apps/android?asin=...` line. The app
  holds `READ_LOGS` (granted once over ADB), reads Android's log socket (`logdr`) directly
  (piping `logcat` buffers and arrives late), opens your app, and keeps it on top for 6 seconds
  while Amazon's app tries to open too. You may see Netflix flash for a moment.
- **`RemoteGuard`**: keeps your IR table on the remote (see above).
- **`Soundbar`**: reconnects a Bluetooth soundbar when the stick wakes (hidden API
  `BluetoothA2dp.connect`, needs `settings put global hidden_api_policy 1`), and re-applies a
  lip-sync delay (`AudioManager.setParameters("set_audio_delay=<ms>")`, range -200..440 for
  Bluetooth; -200 fixed ours) a few seconds after every wake.

### Make it yours
Search the source for `CHANGE ME`:
- `RemapService.java`: the `BUTTONS` list (which app each button opens) and the `asin` table.
- `Soundbar.java`: your soundbar's Bluetooth address and your Fire TV model.
- `RemoteGuard.java`: your remote's address, and paste in new `TABLE` / `SWITCH` strings from
  `build_payload.py table` / `switch` if your IR code differs.
- `AndroidManifest.xml`: the `<queries>` package list must include the apps you open.

### Build and install
Needs a JDK and the Android SDK (`platforms;android-34`, `build-tools;34.0.0`). Edit the paths
at the top of `build.sh`, then:
```
./build.sh
adb install -r build/remap.apk
adb shell pm grant io.github.firetvremap android.permission.READ_LOGS
adb shell settings put secure enabled_accessibility_services io.github.firetvremap/.RemapService
adb shell settings put secure accessibility_enabled 1
adb shell settings put global hidden_api_policy 1     # only for the soundbar part
```
Survives reboots. Check with `adb shell logcat -d | grep RemoteRemap`. Turn it off:
`settings put secure enabled_accessibility_services ""`.

Hand tests: `am broadcast -a io.github.firetvremap.POWERCODE` (rewrite the IR table),
`... .SOUNDBAR` (reconnect), `... .AVDELAY --ei ms -200` (set lip sync).
Fake a button press for testing:
`log -t ActivityTaskManager "START u0 {dat=amzns://apps/android?asin=B00OGRMULA} from uid 1000"`.

## License
MIT, see [LICENSE](LICENSE). Not affiliated with Amazon. Use at your own risk.
