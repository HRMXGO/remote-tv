"""Wake-on-LAN magic packets (UDP broadcast)."""
from __future__ import annotations

import asyncio
import socket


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
