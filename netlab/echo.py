# /// script
# requires-python = ">=3.9"
# dependencies = ["aiohttp>=3.11,<4", "grpcio-tools>=1.64,<2", "brotli>=1.1", "zstandard>=0.23"]
# ///
"""Deterministic fixtures for NetLab. Run with uv run netlab/echo.py."""

import argparse
import asyncio
import base64
import gzip
import hashlib
import ipaddress
import json
import socket
import struct
import zlib

import brotli
import grpc
import zstandard
from aiohttp import WSMsgType, web
from google.protobuf.message import DecodeError

# Compile the checked-in schema in memory. No generated code in the working tree.
inventory, services = grpc.protos_and_services("inventory.proto")
WATCH = "/netlab.v1.Inventory/Watch"
DNS_QUERY = bytes.fromhex("123401000001000000000000046c696d6504746573740000010001")
ETAG = '"mint-1"'
LOOPBACK = "127.0.0.1"


def log(headers, method, path):
    print(headers.get("x-netlab-id", "--------"), method, path, flush=True)


@web.middleware
async def record(request, handler):
    log(request.headers, request.method, request.path_qs)
    response = await handler(request)
    # A response breakpoint can replace the body without changing the status.
    # Only compare bytes the client will receive without content decoding.
    if (request.method != "HEAD" and isinstance(response, web.Response)
            and isinstance(response.body, bytes) and not response.headers.get("Content-Encoding")):
        response.headers["X-NetLab-Body-SHA256"] = hashlib.sha256(response.body).hexdigest()
    return response


async def health(request):
    return web.json_response({"service": "NetLab", "ok": True}, headers={"Cache-Control": "no-store"})


async def websocket(request):
    socket = web.WebSocketResponse()
    await socket.prepare(request)
    async for msg in socket:
        if msg.type == WSMsgType.TEXT:
            await socket.send_str(msg.data)
        elif msg.type == WSMsgType.BINARY:
            await socket.send_bytes(msg.data)
    return socket


async def stream(request):
    events = request.path == "/events"
    media = "text/event-stream" if events else "application/x-ndjson"
    response = web.StreamResponse(headers={"Content-Type": media, "Cache-Control": "no-cache"})
    await response.prepare(request)
    for n in range(3 if events else 5):
        if n:
            await asyncio.sleep(0.6 if events else 0.1)
        if events:
            data = f'id: {n+1}\nevent: stock\ndata: {{"stock":{12-n}}}\n\n'
        else:
            data = json.dumps({"index": n}) + "\n"
        await response.write(data.encode())
    await response.write_eof()
    return response


async def items(request):
    # No shared counter. A retry, replay or concurrent run is deterministic.
    page = request.query.get("page", "1")
    if page == "2" and request.headers.get("X-NetLab-Attempt") == "1":
        await asyncio.sleep(0.9)
        return web.json_response({"message": "try again"}, status=503, headers={"Retry-After": "1"})
    if page == "2":
        await asyncio.sleep(0.15)
    name = "Pear" if page == "2" else "Lime"
    stock = 9 if request.query.get("run") == "after" else 12
    return web.json_response({"page": page, "items": [{"name": name, "stock": stock}]})


async def shop(request):
    try:
        data = await request.json()
        if not isinstance(data, dict):
            raise ValueError()
        if request.path == "/graphql":
            if data["variables"]["id"] == 150:
                return web.json_response({"data": {"item": {"name": "Lime", "stock": 12}}})
            return web.json_response({"data": {"item": None}, "errors": [
                {"message": "Item not found", "path": ["item"], "extensions": {"code": "NOT_FOUND"}}]})
        count = int(data["count"])
    except (KeyError, TypeError, ValueError):
        raise web.HTTPBadRequest(text="Invalid fixture request")
    ok = 0 < count <= 12
    return web.json_response({"code": 0 if ok else 1001, "message": "ok" if ok else "Out of stock",
                              "count": count, "tags": request.headers.getall("X-Tag", [])})


async def checks(request):
    if request.path == "/checks/profile":
        return web.json_response({"token": "fixture-only"}, headers={
            "Set-Cookie": "sessionid=fixture; Path=/", "Cache-Control": "public, max-age=60"})
    return web.json_response({"name": "Lime"}, headers={
        "Set-Cookie": "theme=mint; Secure; HttpOnly; SameSite=Lax; Path=/", "Cache-Control": "no-store"})


def updated(item):
    result = inventory.Item()
    result.CopyFrom(item)
    result.stock = 9
    return result


def parse_item(data):
    try:
        return inventory.Item.FromString(data)
    except DecodeError:
        raise web.HTTPBadRequest(text="Invalid netlab.v1.Item")


async def protobuf(request):
    if request.path == "/proto/incomplete":
        # A six-byte string with only three bytes present. HTTP itself is complete.
        return web.Response(body=b"\x12\x06abc", content_type="application/protobuf")
    body = updated(parse_item(await request.read())).SerializeToString()
    if request.path == "/proto/gzip":
        return web.Response(body=gzip.compress(body, mtime=0), content_type="application/x-protobuf",
                            headers={"Content-Encoding": "gzip"})
    return web.Response(body=body, content_type="application/protobuf")


def frame(data, flags=0):
    return struct.pack("!BI", flags, len(data)) + data


async def watch(request):
    media = request.content_type
    body = await request.read()
    if media == "application/grpc-web-text+proto":
        try:
            body = base64.b64decode(body, validate=True)
        except ValueError:
            raise web.HTTPBadRequest(text="Invalid base64")
    if len(body) < 5 or struct.unpack("!BI", body[:5]) != (0, len(body) - 5):
        raise web.HTTPBadRequest(text="Expected one uncompressed message")
    item = parse_item(body[5:])
    first = frame(item.SerializeToString())
    second = updated(item).SerializeToString()
    headers = {}
    if media == "application/grpc-web+proto":
        headers["grpc-encoding"] = "gzip"
        data = first + frame(gzip.compress(second, mtime=0), 1) + frame(b"grpc-status: 0\r\n", 0x80)
    elif media == "application/grpc-web-text+proto":
        trailers = frame(b"grpc-status: 7\r\ngrpc-message: permission%20denied\r\n", 0x80)
        data = base64.b64encode(first + trailers)
    elif media == "application/connect+proto":
        data = first + frame(second) + frame(b"{}", 2)
    else:
        raise web.HTTPUnsupportedMediaType()
    return web.Response(body=data, content_type=media, headers=headers)


class Inventory(services.InventoryServicer):
    async def Watch(self, request, context):
        log(dict(context.invocation_metadata()), "gRPC", WATCH)
        yield request
        await asyncio.sleep(0.3)
        yield updated(request)


async def mqtt_session(reader, writer):
    """One bounded QoS 0 loopback exchange. No retained or cross-client state."""
    async def read_packet(kind):
        head, size = await reader.readexactly(2)
        if head != kind or size >= 128:
            raise ValueError("Unexpected MQTT fixture packet")
        return await reader.readexactly(size)

    async def reply(kind, data=b""):
        writer.write(bytes((kind, len(data))) + data)
        await writer.drain()

    connect = await read_packet(0x10)
    if not connect.startswith(b"\x00\x04MQTT") or connect[6:7] not in (b"\x04", b"\x05"):
        return
    props = b"\x00" if connect[6] == 5 else b""
    await reply(0x20, b"\x00\x00" + props)
    subscribe = await read_packet(0x82)
    topic = subscribe[2 + len(props):-1]
    if topic not in (b"\x00\x0cnetlab/stock", b"\x00\x0bnetlab/item") or subscribe[-1:] != b"\x00":
        return
    await reply(0x90, subscribe[:2] + props + b"\x00")
    publish = await read_packet(0x30)
    if not publish.startswith(topic + props):
        return
    print(connect[-8:].decode("ascii", "replace"), "MQTT", topic[2:].decode(), flush=True)
    await reply(0x30, publish)
    if not await read_packet(0xc0):
        await reply(0xd0)
    await read_packet(0xe0)


async def mqtt(reader, writer):
    try:
        await asyncio.wait_for(mqtt_session(reader, writer), timeout=12)
    except (asyncio.IncompleteReadError, asyncio.TimeoutError, ConnectionError, ValueError):
        pass
    finally:
        writer.close()


async def local_services(app):
    server = grpc.aio.server(options=(("grpc.so_reuseport", 0),))
    services.add_InventoryServicer_to_server(Inventory(), server)
    server.add_insecure_port("127.0.0.1:8766")
    await server.start()
    try:
        async with await asyncio.start_server(mqtt, "127.0.0.1", 8767):
            print("gRPC h2c on 127.0.0.1:8766, MQTT on 127.0.0.1:8767", flush=True)
            yield
    finally:
        await server.stop(0)


async def dns(request):
    # Answer just the synthetic lime.test A question. Never forward a query.
    try:
        if request.method == "GET":
            encoded = request.query["dns"]
            query = base64.b64decode(encoded + "=" * (-len(encoded) % 4), altchars=b"-_", validate=True)
        else:
            query = await request.read()
    except (ValueError, KeyError):
        raise web.HTTPBadRequest(text="Invalid DNS query")
    if query != DNS_QUERY:
        raise web.HTTPBadRequest(text="Expected lime.test A")
    response = query[:2] + bytes.fromhex("81800001000100000000") + query[12:]
    response += bytes.fromhex("c00c000100010000003c0004c000022a")
    return web.Response(body=response, content_type="application/dns-message")


async def compressed(request):
    encoding = request.match_info["encoding"]
    encode = {"br": brotli.compress, "deflate": zlib.compress, "zstd": zstandard.ZstdCompressor().compress}
    data = json.dumps({"item": "Lime", "stock": 12, "encoding": encoding}).encode()
    return web.Response(body=encode[encoding](data), content_type="application/json",
                        headers={"Content-Encoding": encoding})


async def echo(request):
    path = request.path
    if path in ("/redirect/2", "/redirect/1"):
        raise web.HTTPFound("/redirect/1" if path.endswith("2") else "/get")
    if path in ("/status/204", "/status/404", "/status/500"):
        return web.Response(status=int(path[-3:]))
    if path == "/delay/2":
        await asyncio.sleep(2)
    if path == "/theme/app.css":
        if request.headers.get("If-None-Match") == ETAG:
            return web.Response(status=304, headers={"ETag": ETAG})
        return web.Response(text="body { color: mintcream; }", content_type="text/css", headers={"ETag": ETAG})
    if path == "/bytes/65536":
        if request.headers.get("Range") == "bytes=256-511":
            return web.Response(status=206, body=bytes(range(256)), headers={"Content-Range": "bytes 256-511/65536"})
        return web.Response(body=bytes(range(256)) * 256)
    if path == "/large":
        return web.Response(body=bytes(range(256)) * 2048)
    body = await request.read()
    if path == "/upload":
        return web.json_response({"bytes": len(body), "sha256": hashlib.sha256(body).hexdigest()})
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


def application(local=True):
    app = web.Application(middlewares=[record])
    if local:
        app.cleanup_ctx.append(local_services)
    app.router.add_get("/health", health)
    app.router.add_get("/ws", websocket)
    for path in ("/stream/5", "/events"):
        app.router.add_get(path, stream)
    app.router.add_get("/v2/items", items)
    for path in ("/graphql", "/v2/orders"):
        app.router.add_post(path, shop)
    app.router.add_get("/checks/public", checks)
    app.router.add_post("/checks/profile", checks)
    app.router.add_get("/proto/incomplete", protobuf)
    for path in ("/proto/item", "/proto/gzip"):
        app.router.add_post(path, protobuf)
    app.router.add_post(WATCH, watch)
    app.router.add_get("/dns-query", dns)
    app.router.add_post("/dns-query", dns)
    app.router.add_get("/encoding/{encoding:br|deflate|zstd}", compressed)
    app.router.add_route("*", "/{path:.*}", echo)
    return app


def lan_address(value):
    try:
        ip = ipaddress.IPv4Address(value)
    except ipaddress.AddressValueError:
        raise argparse.ArgumentTypeError("请填写电脑的局域网 IPv4 地址，如 192.168.1.8") from None
    if any(ip in ipaddress.IPv4Network(network) for network in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
        return str(ip)
    raise argparse.ArgumentTypeError("请使用私有 IPv4 地址，不支持通配或公网地址")


def default_lan_address():
    # Ask the OS which source address it would use. UDP connect performs a
    # route lookup without sending a packet or resolving a public hostname.
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as route:
            route.connect(("192.0.2.1", 9))
            return lan_address(route.getsockname()[0])
    except (OSError, argparse.ArgumentTypeError):
        return None


def listen_addresses(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--lan", type=lan_address, metavar="PRIVATE_IP",
                      help="只在指定的内网地址提供 HTTP 和 WS，适用于多网卡或 VPN 环境")
    mode.add_argument("--local-only", action="store_true", help="只允许本机、模拟器和 adb reverse 访问")
    args = parser.parse_args(argv)
    if args.lan:
        return [args.lan]
    if args.local_only:
        return [LOOPBACK]
    lan = default_lan_address()
    return [LOOPBACK, lan] if lan else [LOOPBACK]


if __name__ == "__main__":
    hosts = listen_addresses()
    if hosts == [LOOPBACK]:
        print("仅限本机。真机通过 Wi-Fi 测试时，请加 --lan 电脑的内网IPv4地址。", flush=True)
    else:
        lan = hosts[-1]
        print(f"真机在 NetLab 选择「目标 → 局域网」，填 {lan} 并保存。", flush=True)
        print(f"手机浏览器测试 http://{lan}:8765/health", flush=True)
        print("局域网仅提供明文 HTTP 和 WS，服务无认证。仅在可信网络使用，限本机请加 --local-only。", flush=True)
    web.run_app(application(local=LOOPBACK in hosts), host=hosts, port=8765)
