#!/bin/sh
# Writes a custom Power IR code into a Fire TV remote, over ADB.
#   ./write_to_remote.sh <fire-tv-ip> [nec-address] [nec-command]
# Press any button on the remote right before running this: the remote only listens while awake.
set -e
cd "$(dirname "$0")"
HOST="$1"; A="${2:-0x01}"; C="${3:-0x40}"
[ -n "$HOST" ] || { echo "usage: $0 <fire-tv-ip> [nec-address] [nec-command]"; exit 1; }
adb connect "$HOST:5555" >/dev/null
# The remote's Bluetooth address. Set REMOTE=AA:BB:... yourself to skip the lookup.
# Lookup: the paired device whose HID (input) profile is enabled is the remote.
# Older Fire OS builds also keep it in "settings get global dcs_remote_address".
if [ -z "$REMOTE" ]; then
  REMOTE=$(adb -s "$HOST:5555" shell settings get global dcs_remote_address | tr -d '\r')
  case "$REMOTE" in ??:??:??:??:??:??) ;; *)
    REMOTE=$(adb -s "$HOST:5555" shell dumpsys bluetooth_manager | grep "HID_HOST=100" | head -1 | awk '{print $1}' | tr -d '\r') ;;
  esac
fi
case "$REMOTE" in ??:??:??:??:??:??) echo "remote address: $REMOTE" ;; *)
  echo "Could not find the remote's address. Run again with REMOTE=AA:BB:CC:DD:EE:FF $0 $HOST"; exit 1 ;;
esac
send() {  # $1 = action, $2 = json
  adb -s "$HOST:5555" shell "am startservice -n com.amazon.device.bluetoothkeymaplib/.service.KeyMapService -a com.amazon.device.bluetoothkeymap.action.KEYMAP_SYNC --es address $REMOTE --es action $1 --es json '$2'"
}
send full_sync    "$(python3 build_payload.py table  --addr "$A" --cmd "$C")"
sleep 6
send state_switch "$(python3 build_payload.py switch)"
sleep 3
adb -s "$HOST:5555" shell logcat -d | grep -E "KeyMapService|KeyMapBroadcaster" | tail -4
echo "Look for Status:update_success above. Then press Power on the remote."
