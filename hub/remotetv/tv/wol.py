"""Wake-on-LAN magic packets (UDP broadcast)."""
from __future__ import annotations

import asyncio
import ipaddress
import logging
import re
import socket

log = logging.getLogger(__name__)


def magic_packet(mac: str) -> bytes:
    raw = bytes.fromhex(mac.replace(":", "").replace("-", "").replace(".", ""))
    if len(raw) != 6:
        raise ValueError(f"bad MAC: {mac!r}")
    return b"\xff" * 6 + raw * 16


async def send_wol(macs: list[str], host: str = "255.255.255.255", port: int = 9,
                   packets: int = 3, interval_ms: int = 100) -> int:
    """Send `packets` rounds to every MAC. Returns the number of datagrams sent."""
    payloads = [magic_packet(m) for m in macs]
    sent = 0
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.setblocking(False)
        for i in range(packets):
            for p in payloads:
                sock.sendto(p, (host, port))
                sent += 1
            if i < packets - 1:
                await asyncio.sleep(interval_ms / 1000)
    finally:
        sock.close()
    return sent


def wol_targets(host: str, port: int, tv_ip: str | None) -> list[tuple[str, int]]:
    """Where a wake goes (same as the shared PowerSequencer): `host` (default 255.255.255.255),
    the TV address's /24 directed broadcast (a.b.c.255) and the TV address itself, on `port`
    and, when that's the standard 9, on 7 too. Some routers and phones drop the limited
    broadcast; a set that only keeps its NIC awake may still take one of the others."""
    hosts = [host]
    try:
        ip = ipaddress.IPv4Address(tv_ip or "")
    except ValueError:
        ip = None
    if ip is not None and not ip.is_loopback:
        hosts.append(str(ipaddress.IPv4Network(f"{ip}/24", strict=False).broadcast_address))
    if ip is not None:
        hosts.append(str(ip))
    ports = [port, 7] if port == 9 else [port]
    out: list[tuple[str, int]] = []
    for h in hosts:
        for p in ports:
            if (h, p) not in out:
                out.append((h, p))
    return out


async def send_wol_to(macs: list[str], targets: list[tuple[str, int]], packets: int = 3,
                      interval_ms: int = 100) -> int:
    """Send `packets` rounds of every MAC to every target. A target that fails (e.g. no route)
    is skipped. Returns the number of datagrams that left; raises OSError only if none did."""
    payloads = list(dict.fromkeys(magic_packet(m) for m in macs))
    sent, last_err = 0, None
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.setblocking(False)
        for i in range(packets):
            for target in targets:
                for p in payloads:
                    try:
                        sock.sendto(p, target)
                        sent += 1
                    except OSError as e:
                        last_err = e
                        if i == 0:
                            log.debug("WoL to %s:%s failed: %s", target[0], target[1], e)
            if i < packets - 1:
                await asyncio.sleep(interval_ms / 1000)
    finally:
        sock.close()
    if not sent:
        raise last_err or OSError("no WoL target")
    return sent


_MAC = re.compile(r"\b((?:[0-9a-f]{1,2}[:-]){5}[0-9a-f]{1,2})\b", re.I)


def parse_arp(text: str, ip: str) -> str | None:
    """MAC for `ip` in `arp -n <ip>` output (macOS: "? (ip) at 5c:c1:d7:2c:7d:45 on en0 …") or in
    /proc/net/arp (Linux: "ip  0x1  0x2  5c:c1:d7:2c:7d:45  *  eth0"). None if absent or incomplete."""
    for line in text.splitlines():
        if ip not in re.split(r"[\s()]+", line):
            continue
        if "incomplete" in line or " 0x0 " in line:
            return None
        m = _MAC.search(line)
        if m:
            mac = ":".join(b.zfill(2) for b in re.split("[:-]", m.group(1).lower()))
            return None if mac in ("00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff") else mac
    return None


async def arp_mac(ip: str) -> str | None:
    """The MAC this machine's ARP cache has for `ip`: right after the TV answered, that's the
    network port it actually uses (wired or Wi-Fi), which WoL must reach. A fallback: REST's
    wifiMac already names the active port on the 2020 TU7000 (wired), but not every set's may."""
    try:
        ipaddress.IPv4Address(ip)
    except ValueError:
        return None
    try:
        with open("/proc/net/arp") as f:
            return parse_arp(f.read(), ip)
    except OSError:
        pass
    try:
        proc = await asyncio.create_subprocess_exec("arp", "-n", ip, stdout=asyncio.subprocess.PIPE,
                                                    stderr=asyncio.subprocess.DEVNULL)
        out, _ = await asyncio.wait_for(proc.communicate(), 2.0)
    except (OSError, asyncio.TimeoutError):
        return None
    return parse_arp(out.decode(errors="replace"), ip)
