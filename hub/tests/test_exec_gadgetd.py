import importlib.util
import os
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def load(tmp_path, monkeypatch):
    g = tmp_path / "gadget"
    (g / "configs/c.1").mkdir(parents=True)
    for f in ("kbd", "mouse", "consumer"):
        (g / f"functions/hid.{f}").mkdir(parents=True)
    (g / "UDC").write_text("\n")
    udc = tmp_path / "udc"
    (udc / "fe980000.usb").mkdir(parents=True)
    (udc / "fe980000.usb/state").write_text("configured\n")
    drm = tmp_path / "card1-HDMI-A-1"
    drm.mkdir()
    (drm / "status").write_text("connected\n")
    monkeypatch.setenv("RTV_GADGET_ROOT", str(g))
    monkeypatch.setenv("RTV_UDC_CLASS", str(udc))
    monkeypatch.setenv("RTV_DRM_GLOB", str(tmp_path / "card*-HDMI-A-1/status"))
    spec = importlib.util.spec_from_file_location("rtv_gadgetd", ROOT / "deploy/pi/rtv-gadgetd.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod, g, drm


def test_gadgetd_verbs(tmp_path, monkeypatch):
    mod, g, drm = load(tmp_path, monkeypatch)
    assert mod.handle("status\n") == "ok unbound"
    assert mod.handle("bind mouse+consumer") == "ok consumer+mouse configured"
    assert sorted(os.listdir(g / "configs/c.1")) == ["hid.consumer", "hid.mouse"]
    assert (g / "UDC").read_text().strip() == "fe980000.usb"
    assert mod.handle("bind kbd+mouse+consumer").startswith("ok consumer+kbd+mouse")
    assert mod.handle("unbind") == "ok unbound"
    assert mod.handle("bind none") == "ok unbound"
    assert mod.handle("hdmi off") == "ok hdmi off"
    assert (drm / "status").read_text().strip() == "off"
    assert mod.handle("hdmi on") == "ok hdmi on"
    for bad in ("bind /etc/passwd", "rm -rf /", "hdmi maybe", "", "bind"):
        assert mod.handle(bad) == "err bad verb"
