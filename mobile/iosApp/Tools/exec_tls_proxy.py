"""TLS front for the mock executor, standing in for the gadget's remote-executor endpoint (5.10).

  hub/.venv/bin/python mobile/iosApp/Tools/exec_tls_proxy.py --port 18744 --unix /tmp/rtv-exec-ios.sock \
      --cert cert.pem --key key.pem

Accepts TLS on 127.0.0.1:<port> and pipes bytes to the executor's Unix socket (8.4 frames pass
through unchanged). Test-only; never listens beyond loopback.
"""
import argparse
import asyncio
import ssl


async def pipe(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
    except (ConnectionError, ssl.SSLError):
        pass
    finally:
        writer.close()


async def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, required=True)
    p.add_argument("--unix", required=True)
    p.add_argument("--cert", required=True)
    p.add_argument("--key", required=True)
    ns = p.parse_args()
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(ns.cert, ns.key)

    async def handle(r: asyncio.StreamReader, w: asyncio.StreamWriter) -> None:
        try:
            ur, uw = await asyncio.open_unix_connection(ns.unix)
        except OSError:
            w.close()
            return
        await asyncio.gather(pipe(r, uw), pipe(ur, w))

    srv = await asyncio.start_server(handle, "127.0.0.1", ns.port, ssl=ctx)
    print(f"exec_tls_proxy: tls://127.0.0.1:{ns.port} -> {ns.unix}", flush=True)
    async with srv:
        await srv.serve_forever()


if __name__ == "__main__":
    asyncio.run(main())
