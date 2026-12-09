"""Read-only MCP tools. Images are sent inline using the protocol's native image content."""

import base64
from typing import Annotated, Literal

from mcp import types
from mcp.server.fastmcp import FastMCP
from mcp.server.transport_security import TransportSecuritySettings
from pydantic import BaseModel, Field

from .catalogue import Catalogue, INLINE_IMAGES



class Reported(BaseModel):
    reported_at_ms: int | None


class ConnectionStatus(Reported):
    connected: bool | None


class BatteryStatus(Reported):
    battery_percent: int | None


class SyncStatus(Reported):
    automatic: bool | None
    syncing: bool | None
    local_count: int | None


class MediaItem(BaseModel):
    id: str
    mime_type: str
    size: int
    added_ms: int
    source_ms: int


class MediaPage(BaseModel):
    items: list[MediaItem]
    next_cursor: str | None


def create_mcp(catalogue: Catalogue):
    # The HTTPS entry point validates Host, Origin and auth before reaching the SDK.
    mcp = FastMCP("CyanBridge-MCP", stateless_http=True, json_response=True,
                  transport_security=TransportSecuritySettings(enable_dns_rebinding_protection=False))
    read_only = types.ToolAnnotations(readOnlyHint=True, destructiveHint=False, openWorldHint=False)

    @mcp.tool(annotations=read_only)
    def get_status() -> ConnectionStatus:
        """Get the last phone snapshot and its receipt time. The snapshot is not a live device query."""
        status, received = catalogue.status()
        return ConnectionStatus(connected=status.get("connected"), reported_at_ms=received)

    @mcp.tool(annotations=read_only)
    def get_battery() -> BatteryStatus:
        """Get the last battery percentage explicitly reported by the phone, if known."""
        status, received = catalogue.status()
        return BatteryStatus(battery_percent=status.get("battery"), reported_at_ms=received)

    @mcp.tool(annotations=read_only)
    def list_media(
        limit: Annotated[int, Field(ge=1, le=50)] = 20,
        kind: Literal["image", "video", "audio"] | None = None,
        before: str | None = None,
    ) -> MediaPage:
        """List media explicitly shared with this server. Pass next_cursor as before for the next page."""
        items, cursor = catalogue.list(limit, kind, before)
        return MediaPage(items=[MediaItem(**item) for item in items], next_cursor=cursor)

    def content(row) -> list[types.ImageContent | types.EmbeddedResource]:
        if row is None:
            raise ValueError("No matching item in the shared catalogue")
        data = base64.b64encode(row["data"]).decode("ascii")
        mime = row["mime_type"]
        if mime in INLINE_IMAGES:
            return [types.ImageContent(type="image", data=data, mimeType=mime)]
        return [types.EmbeddedResource(type="resource", resource=types.BlobResourceContents(
            uri=f"cyanbridge://media/{row['id']}", mimeType=mime, blob=data,
        ))]

    @mcp.tool(annotations=read_only, structured_output=False)
    def get_latest_photo() -> list[types.ImageContent | types.EmbeddedResource]:
        """Get the actual bytes of the most recently imported and explicitly shared photo."""
        return content(catalogue.get())

    @mcp.tool(annotations=read_only, structured_output=False)
    def get_media(media_id: str) -> list[types.ImageContent | types.EmbeddedResource]:
        """Get actual media bytes by the opaque ID returned by list_media."""
        return content(catalogue.get(media_id))

    @mcp.tool(annotations=read_only)
    def get_sync_status() -> SyncStatus:
        """Get the last explicitly reported Android sync status and receipt time."""
        status, received = catalogue.status()
        return SyncStatus(automatic=status.get("automatic"), syncing=status.get("syncing"),
                          local_count=status.get("local_count"), reported_at_ms=received)

    return mcp
