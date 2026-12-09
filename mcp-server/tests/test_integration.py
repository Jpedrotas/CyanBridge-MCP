import asyncio
import base64
import os
import random
import secrets
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import time
import unittest
import zlib
from pathlib import Path

import httpx
from mcp import ClientSession, StdioServerParameters, types
from mcp.client.stdio import stdio_client
from mcp.client.streamable_http import streamable_http_client

def simulated_photo():
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    width, height = 1024, 682
    random_bytes = random.Random(42)
    rows = b"".join(b"\0" + random_bytes.randbytes(width * 3) for _ in range(height))
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows))
            + chunk(b"IEND", b""))


PNG = simulated_photo()
STATUS = {"connected": True, "battery": 71, "automatic": True, "syncing": False, "local_count": 2}


class IntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.db = root / "catalogue.sqlite"
        cert, key = root / "cert.pem", root / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048", "-days", "1",
                        "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
                        "-keyout", str(key), "-out", str(cert)], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        self.origin = f"https://127.0.0.1:{port}"
        self.phone = {"Authorization": f"Bearer {secrets.token_urlsafe(32)}"}
        self.reader = {"Authorization": f"Bearer {secrets.token_urlsafe(32)}"}
        process = subprocess.Popen(
            self.command("serve") + ["--port", str(port), "--cert", str(cert), "--key", str(key), "--remote-mcp"],
            env={**os.environ, "CYANBRIDGE_PHONE_TOKEN": self.phone["Authorization"].split()[1],
                 "CYANBRIDGE_MCP_TOKEN": self.reader["Authorization"].split()[1]},
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        self.addCleanup(self.stop_server, process)
        self.trust = ssl.create_default_context(cafile=str(cert))
        self.client = await self.enterAsyncContext(httpx.AsyncClient(
            base_url=self.origin, verify=self.trust, trust_env=False, timeout=5,
        ))
        for _ in range(60):
            if process.poll() is not None:
                self.fail("HTTPS server exited before becoming ready")
            try:
                response = await self.client.get("/ingest/status")
                if response.status_code == 401:
                    break
            except httpx.ConnectError:
                pass
            await asyncio.sleep(.05)
        else:
            self.fail("HTTPS server did not become ready")

    def command(self, mode):
        return [sys.executable, "-m", "cyanbridge_mcp", "--db", str(self.db), mode]

    @staticmethod
    def stop_server(process):
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)

    async def upload(self, data=PNG, mime="image/png", authorization=None):
        headers = self.phone if authorization is None else authorization
        return await self.client.post("/ingest/media", content=data, headers={
            **headers, "Content-Type": mime, "X-CyanBridge-Imported-Ms": "1760000000000",
        })

    async def test_real_https_and_mcp_roundtrip(self):
        self.assertEqual(204, (await self.client.post("/ingest/status", json=STATUS, headers=self.phone)).status_code)
        publish_started = time.perf_counter()
        published = await self.upload()
        self.assertEqual(201, published.status_code)
        publish_ms = (time.perf_counter() - publish_started) * 1000
        photo = published.json()
        self.assertEqual(photo["id"], (await self.upload()).json()["id"])
        video = await self.upload(b"test-video-bytes", "video/mp4")
        self.assertEqual(201, video.status_code)
        async with httpx.AsyncClient(verify=self.trust, headers=self.reader, trust_env=False) as http:
            async with streamable_http_client(self.origin + "/mcp", http_client=http) as (read, write, _):
                async with ClientSession(read, write) as mcp:
                    await mcp.initialize()
                    tools = {tool.name for tool in (await mcp.list_tools()).tools}
                    self.assertEqual({"get_status", "get_battery", "list_media", "get_latest_photo",
                                      "get_media", "get_sync_status"}, tools)
                    self.assertTrue((await mcp.call_tool("get_status")).structuredContent["connected"])
                    self.assertEqual(71, (await mcp.call_tool("get_battery")).structuredContent["battery_percent"])
                    self.assertEqual(2, (await mcp.call_tool("get_sync_status")).structuredContent["local_count"])
                    page = (await mcp.call_tool("list_media", {"limit": 1})).structuredContent
                    more = (await mcp.call_tool("list_media", {"before": page["next_cursor"]})).structuredContent
                    self.assertEqual(2, len({page["items"][0]["id"], more["items"][0]["id"]}))
                    latest = await mcp.call_tool("get_latest_photo")
                    self.assertIsInstance(latest.content[0], types.ImageContent)
                    self.assertEqual(PNG, base64.b64decode(latest.content[0].data))
                    fetch_started = time.perf_counter()
                    fetched = await mcp.call_tool("get_media", {"media_id": photo["id"]})
                    fetch_ms = (time.perf_counter() - fetch_started) * 1000
                    self.assertEqual("image/png", fetched.content[0].mimeType)
                    self.assertEqual(PNG, base64.b64decode(fetched.content[0].data))
                    resource = await mcp.call_tool("get_media", {"media_id": video.json()["id"]})
                    self.assertEqual(b"test-video-bytes", base64.b64decode(resource.content[0].resource.blob))
                    self.assertTrue((await mcp.call_tool("get_media", {"media_id": "../../secret.pem"})).isError)
        print(f"Loopback HTTPS publish {publish_ms:.2f} ms, initialized MCP fetch {fetch_ms:.2f} ms ({len(PNG)} bytes)")

    async def test_unauthorized_requests_and_stdio(self):
        self.assertEqual(401, (await self.upload(authorization={})).status_code)
        self.assertEqual(401, (await self.upload(authorization=self.reader)).status_code)
        self.assertEqual(401, (await self.client.post("/mcp", headers=self.phone)).status_code)
        self.assertEqual(403, (await self.upload(authorization={**self.phone, "Origin": "https://example.invalid"})).status_code)
        self.assertEqual(400, (await self.upload(authorization={**self.phone, "Host": "example.invalid"})).status_code)
        self.assertEqual(415, (await self.upload(b"not an image")).status_code)
        self.assertEqual(201, (await self.upload()).status_code)
        command = self.command("stdio")
        async with stdio_client(StdioServerParameters(command=command[0], args=command[1:])) as (read, write):
            async with ClientSession(read, write) as mcp:
                await mcp.initialize()
                result = await mcp.call_tool("get_latest_photo")
                self.assertEqual(PNG, base64.b64decode(result.content[0].data))


if __name__ == "__main__":
    unittest.main()
