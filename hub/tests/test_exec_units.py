import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import pytest  # noqa: E402

from remotetv.execclient import keymap  # noqa: E402
from remotetv_exec import hid, ir  # noqa: E402
from remotetv_exec.backends.linux import (parse_cec_claim, parse_cec_monitor_line,  # noqa: E402
                                          parse_cec_reply)


def test_samsung32_frame_constants():
    us = ir.samsung32_frame(0xE0E09966)
    assert len(us) == 67
    assert us[:2] == [4480, 4480]
    assert us[-1] == 560
    assert all(us[i] == 560 for i in range(2, 67, 2))
    bits = "".join("1" if us[3 + 2 * i] == 1680 else "0" for i in range(32))
    assert int(bits, 2) == 0xE0E09966
    assert all(us[3 + 2 * i] in (560, 1680) for i in range(32))


def test_samsung32_repeat_period():
    one = ir.samsung32_frame(0xE0E040BF)
    us = ir.samsung32(0xE0E040BF, repeat=2)
    assert len(us) == 67 * 3 + 2
    assert sum(one) + us[67] == ir.FRAME_PERIOD_US
    with pytest.raises(ValueError):
        ir.samsung32_frame(1 << 32)


def test_irctl_file_and_receive_roundtrip():
    us = ir.samsung32_frame(0xE0E019E6)
    text = ir.to_irctl_file(us, 38000)
    lines = text.strip().splitlines()
    assert lines[0] == "carrier 38000"
    assert lines[1] == "pulse 4480" and lines[2] == "space 4480"
    assert ir.parse_irctl_receive("space 9000\n" + text + "space 30000\n") == us
    assert ir.parse_irctl_receive("+100 -200 +300 -40000") == [100, 200, 300]
    assert ir.parse_code("0xE0E09966") == 0xE0E09966


def test_hid_reports():
    assert hid.kbd_press(0x52) == bytes([0, 0, 0x52, 0, 0, 0, 0, 0])
    assert hid.kbd_press(0x04, 0x02) == bytes([2, 0, 4, 0, 0, 0, 0, 0])
    assert hid.kbd_press(0xE3) == bytes([0x08, 0, 0, 0, 0, 0, 0, 0])   # GUI -> modifier bit
    assert hid.consumer_press(0x223) == bytes([0x23, 0x02])
    reps = hid.mouse_reports(300, -10)
    assert len(reps) == 3
    assert sum(int.from_bytes(r[1:2], "little", signed=True) for r in reps) == 300
    assert sum(int.from_bytes(r[2:3], "little", signed=True) for r in reps) == -10
    assert len(hid.KBD_REPORT_DESC) == 63
    assert hid.MOUSE_REPORT_DESC[-2:] == b"\xc0\xc0"
    assert hid.CONSUMER_REPORT_DESC[0:2] == b"\x05\x0c"


def test_gadget_script_descriptors_match_python():
    script = (Path(__file__).resolve().parents[2] / "deploy/pi/rtv-gadget-setup.sh").read_text()
    for desc in (hid.KBD_REPORT_DESC, hid.MOUSE_REPORT_DESC, hid.CONSUMER_REPORT_DESC):
        assert desc.hex() in script.replace(" ", "")


def test_keymap_typing_rules():
    assert keymap.typing_edit("hello", "help") == (2, "p")
    assert keymap.typing_edit("", "abc") == (0, "abc")
    assert keymap.typing_edit("abc", "") == (3, "")
    assert keymap.typing_edit("abc", "xbc") == (3, "xbc")   # mid-string edit retypes after prefix
    assert keymap.text_keys("aA!") == [[0, 0x04], [2, 0x04], [2, 0x1E]]
    with pytest.raises(ValueError):
        keymap.text_keys("café")
    b = keymap.typing_batches("", "x" * 130)
    assert [len(x) for x in b] == [64, 64, 2]
    assert keymap.hid_key("KEY_UP") == {"iface": "kbd", "usage": 0x52, "mods": 0, "action": "tap"}
    assert keymap.hid_key("play_pause")["iface"] == "consumer"
    assert keymap.hid_key("KEY_NOPE") is None
    assert keymap.ir_code("KEY_POWER") is None and keymap.ir_code("power_on") == "0xE0E09966"


def test_cec_ctl_parsers():
    out = ("Driver Info:\n\tDriver Name                : vc4_hdmi\n"
           "\tPhysical Address           : 1.0.0.0\n\tLogical Address Mask       : 0x0010\n"
           "\tLogical Addresses          : 1 (Allow RC Passthrough)\n\n\t  Logical Address          : 4 (Playback Device 1)\n")
    r = parse_cec_claim(out)
    assert r["pa"] == "1.0.0.0" and r["la"] == 4
    rep = parse_cec_reply("Transmit from Playback Device 1 to TV (4 to 0):\nGIVE_DEVICE_POWER_STATUS (0x8f)\n"
                          "\tSequence: 3 Tx Timestamp: 1.1s\n    Received from TV (0 to 4): REPORT_POWER_STATUS (0x90):\n"
                          "\tpwr-state: standby (0x01)\n", 0x8F)
    assert rep == {"from": 0, "opcode": 0x90, "params": [1]}
    assert parse_cec_reply("no reply", 0x8F) is None
    assert parse_cec_claim("Logical Address Mask       : 0x0010\n")["la"] == 4
    ev = parse_cec_monitor_line("Received from TV to all (0 to 15): STANDBY (0x36)")
    assert ev["from"] == 0 and ev["to"] == 15 and ev["opcode"] == 0x36
