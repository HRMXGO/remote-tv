"""Test-only bridge: TCP (optionally TLS) on 127.0.0.1:<port> <-> the mock executor's Unix socket.

Stands in for the remote-executor profile (plan 5.10) so the Kotlin TcpTransport can be tested
against the Python oracle without changing hub/. Prints "READY <port>" when listening.

  python exec_tcp_bridge.py --unix /path/x.sock --port 29123 [--cert c.pem --key k.pem]
"""
import argparse
import asyncio
import ssl


async def pipe(r, w):
    try:
        while True:
            b = await r.read(65536)
            if not b:
                break
            w.write(b)
            await w.drain()
    except Exception:
        pass
    finally:
        try:
            w.close()
        except Exception:
            pass


async def main():
    p = argparse.ArgumentParser()
    p.add_argument("--unix", required=True)
    p.add_argument("--port", type=int, required=True)
    p.add_argument("--cert")
    p.add_argument("--key")
    ns = p.parse_args()
    ctx = None
    if ns.cert:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(ns.cert, ns.key)

    async def handle(cr, cw):
        try:
            ur, uw = await asyncio.open_unix_connection(ns.unix)
        except Exception:
            cw.close()
            return
        await asyncio.gather(pipe(cr, uw), pipe(ur, cw))

    srv = await asyncio.start_server(handle, "127.0.0.1", ns.port, ssl=ctx)
    print(f"READY {ns.port}", flush=True)
    async with srv:
        await srv.serve_forever()


asyncio.run(main())
