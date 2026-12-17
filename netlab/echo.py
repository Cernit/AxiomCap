# /// script
# requires-python = ">=3.9"
# dependencies = ["aiohttp>=3.11,<4"]
# ///
"""Local echo service for NetLab's emulator and USB presets. Run with uv run netlab/echo.py."""

import asyncio
import gzip
import json

from aiohttp import WSMsgType, web


async def echo(request):
    print(request.headers.get("X-NetLab-Id", "--------"), request.method, request.path_qs, flush=True)
    path = request.path
    if path == "/ws":
        socket = web.WebSocketResponse()
        await socket.prepare(request)
        async for msg in socket:
            if msg.type == WSMsgType.TEXT:
                await socket.send_str(msg.data)
            elif msg.type == WSMsgType.BINARY:
                await socket.send_bytes(msg.data)
        return socket
    if path in ("/redirect/2", "/redirect/1"):
        raise web.HTTPFound("/redirect/1" if path.endswith("2") else "/get")
    if path in ("/status/404", "/status/500"):
        return web.Response(status=int(path[-3:]))
    if path == "/delay/2":
        await asyncio.sleep(2)
    if path == "/bytes/65536":
        return web.Response(body=bytes(range(256)) * 256)
    if path == "/stream/5":
        stream = web.StreamResponse(headers={"Content-Type": "application/x-ndjson"})
        await stream.prepare(request)
        for n in range(5):
            await stream.write((json.dumps({"index": n}) + "\n").encode())
            await asyncio.sleep(0.1)
        await stream.write_eof()
        return stream

    body = await request.read()
    data = {
        "path": request.path_qs,
        "method": request.method,
        "headers": list(request.headers.items()),
        "bytes": len(body),
        "preview": body[:512].hex() if request.content_type == "application/octet-stream"
        else body[:512].decode("utf-8", "replace"),
    }
    if path == "/gzip":
        return web.Response(body=gzip.compress(json.dumps(data).encode()),
                            content_type="application/json", headers={"Content-Encoding": "gzip"})
    return web.json_response(data)


if __name__ == "__main__":
    app = web.Application()
    app.router.add_route("*", "/{path:.*}", echo)
    web.run_app(app, host="127.0.0.1", port=8765)
