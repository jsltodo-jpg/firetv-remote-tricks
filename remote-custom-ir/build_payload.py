#!/usr/bin/env python3
"""Build the JSON that Fire OS's BluetoothKeyMapLib writes into a Fire TV remote.

Usage:
  python3 build_payload.py table  --addr 0x01 --cmd 0x40   # button table (Power = your IR code x2)
  python3 build_payload.py switch                          # make that table the active one
  python3 build_payload.py blast  --addr 0x01 --cmd 0x40   # remote fires the code once, stores nothing

--addr / --cmd are an NEC IR code (address byte, command byte). The default (0x01 / 0x40) is
the power button of a Putrims K12 projector. Find yours in an IR code database (search
"<brand> NEC power code") or capture it with any IR learner.

Timing units: 10 microseconds per number, joined with "s". Captured from Amazon's own sync
(NEC lead 896/447, bit 55/168 or 55/55, trailing gap 4060).
"""
import argparse, json

TABLE_ID = "7a11c0de-01fe-4040-b118-0000000001fe"   # any fixed UUID of your own


def nec(addr, cmd):
    data = [addr, addr ^ 0xFF, cmd, cmd ^ 0xFF]
    out = [896, 447]
    for byte in data:
        for bit in range(8):                 # least significant bit first
            out += [55, 168 if (byte >> bit) & 1 else 55]
    out += [55, 4060]
    return "s".join(str(x) for x in out) + "s"


def ir(code, kind="IR", post_delay=0):
    return {"CommandType": kind, "DutyCycle": 33, "Frequency": 38028, "IRCode": [code],
            "PostDelay": post_delay, "Repeat": 0, "RepeatType": "Basic", "ToggleBitMask": 0}


BT = {"BTCommand": "BT_KEYPRESS", "CommandType": "BT"}

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("what", choices=["table", "switch", "blast"], nargs="?", default="table")
    ap.add_argument("--addr", type=lambda s: int(s, 0), default=0x01)
    ap.add_argument("--cmd", type=lambda s: int(s, 0), default=0x40)
    ap.add_argument("--once", action="store_true", help="send the IR code once, not twice")
    a = ap.parse_args()
    power = nec(a.addr, a.cmd)
    compact = dict(separators=(",", ":"))
    if a.what == "blast":
        print(json.dumps({"InstantFire": [ir(power)]}, **compact))
    elif a.what == "switch":
        print(json.dumps({"StateChanged": {"NewStateID": TABLE_ID, "ToggleBitRegister": 0}}, **compact))
    else:
        # Twice by default: many projectors show a "turn off?" pop-up on the first code and
        # shut down on the second. From fully off, the first wakes it and the second is ignored.
        presses = [ir(power, "IROptional", 1000)] if a.once else \
                  [ir(power, "IROptional", 1500), ir(power, "IROptional", 1000)]
        print(json.dumps({"TableUpdate": {"UNKNOWN": {
            "ID": TABLE_ID,
            "Power": presses + [BT],             # + the normal Bluetooth press, so the stick still sleeps/wakes
            "VolumeUp": [BT], "VolumeDown": [BT], "Mute": [BT]}}}, **compact))
