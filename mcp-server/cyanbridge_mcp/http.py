"""TLS-only phone ingress and optional bearer-protected Streamable HTTP MCP."""

import hmac
import re
from contextlib import asynccontextmanager

from pydantic import ValidationError
from starlette.applications import Starlette
from starlette.concurrency import run_in_threadpool
from starlette.middleware.trustedhost import TrustedHostMiddleware
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from .catalogue import Catalogue, MAX_BYTES, PhoneStatus
from .tools import create_mcp


async def read_bounded(request: Request, limit: int):
    length = request.headers.get("content-length", "")
    if not length.isascii() or not length.isdigit() or len(length) > 10:
        return None
    size = int(length)
    if not 0 < size <= limit:
        return None
    data = bytearray()
    async for chunk in request.stream():
        if len(data) + len(chunk) > size:
            return None
        data.extend(chunk)
    return bytes(data) if len(data) == size else None


def create_https_app(catalogue: Catalogue, phone_token: str, mcp_token: str | None, allowed_hosts: list[str]):
    mcp = create_mcp(catalogue) if mcp_token else None
    mcp_app = mcp.streamable_http_app() if mcp else None

    @asynccontextmanager
    async def lifespan(_app):
        if mcp:
            async with mcp.session_manager.run():
                yield
        else:
            yield

    async def media(request: Request):
        data = await read_bounded(request, MAX_BYTES)
        if data is None:
            return JSONResponse({"error": "invalid_size"}, status_code=413)
        mime = request.headers.get("content-type", "")
        source = request.headers.get("x-cyanbridge-imported-ms", "")
        if not re.fullmatch(r"[0-9]{1,14}", source):
            return JSONResponse({"error": "invalid_timestamp"}, status_code=400)
        try:
            item = await run_in_threadpool(catalogue.ingest, data, mime, int(source))
        except ValueError:
            return JSONResponse({"error": "unsupported_media"}, status_code=415)
        return JSONResponse(item, status_code=201)

    async def status(request: Request):
        data = await read_bounded(request, 1024)
        if data is None:
            return JSONResponse({"error": "invalid_size"}, status_code=413)
        try:
            snapshot = PhoneStatus.model_validate_json(data)
        except ValidationError:
            return JSONResponse({"error": "invalid_snapshot"}, status_code=400)
        await run_in_threadpool(catalogue.write_status, snapshot)
        return Response(status_code=204)

    routes = [Route("/ingest/media", media, methods=["POST"]), Route("/ingest/status", status, methods=["POST"])]
    if mcp_app:
        routes.extend(mcp_app.routes)
    app = Starlette(routes=routes, lifespan=lifespan)
    trusted = TrustedHostMiddleware(app, allowed_hosts=allowed_hosts, www_redirect=False)

    async def protected(scope, receive, send):
        if scope["type"] != "http":
            await trusted(scope, receive, send)
            return
        request = Request(scope)
        path = request.url.path
        expected = phone_token if path in {"/ingest/media", "/ingest/status"} else mcp_token if path == "/mcp" else None
        auth = request.headers.get("authorization", "")
        if request.url.scheme != "https" or "origin" in request.headers:
            await Response(status_code=403)(scope, receive, send)
        elif expected is None:
            await Response(status_code=404)(scope, receive, send)
        elif not hmac.compare_digest(auth.encode("latin-1"), f"Bearer {expected}".encode("ascii")):
            await Response(status_code=401, headers={"WWW-Authenticate": "Bearer"})(scope, receive, send)
        else:
            await trusted(scope, receive, send)

    return protected
