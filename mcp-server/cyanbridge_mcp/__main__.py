import argparse
import ipaddress
import os
import re
from pathlib import Path

import uvicorn

from .catalogue import Catalogue
from .http import create_https_app
from .tools import create_mcp


def main():
    parser = argparse.ArgumentParser(description="CyanBridge-MCP")
    parser.add_argument("--db", type=Path, required=True, help="Local SQLite catalogue")
    modes = parser.add_subparsers(dest="mode", required=True)
    modes.add_parser("stdio", help="Local MCP transport, including tunnel-client stdio mode")
    serve = modes.add_parser("serve", help="TLS phone ingress and optional HTTPS MCP")
    serve.add_argument("--host", default="127.0.0.1", help="Explicit loopback or RFC1918 IPv4 address")
    serve.add_argument("--port", type=int, default=8765)
    serve.add_argument("--cert", required=True)
    serve.add_argument("--key", required=True)
    serve.add_argument("--remote-mcp", action="store_true", help="Enable separately authenticated /mcp")
    args = parser.parse_args()
    if args.mode == "stdio":
        os.umask(0o077)
        create_mcp(Catalogue(args.db)).run(transport="stdio")
        return

    try:
        address = ipaddress.IPv4Address(args.host)
    except ValueError:
        parser.error("--host must be a loopback or RFC1918 IPv4 address")
    lan = tuple(map(ipaddress.IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))
    if not address.is_loopback and not any(address in subnet for subnet in lan):
        parser.error("--host must be a loopback or RFC1918 IPv4 address")
    phone = os.environ.get("CYANBRIDGE_PHONE_TOKEN", "")
    reader = os.environ.get("CYANBRIDGE_MCP_TOKEN", "") if args.remote_mcp else None
    if not re.fullmatch(r"[A-Za-z0-9_-]{43,128}", phone):
        parser.error("Set CYANBRIDGE_PHONE_TOKEN to a high-entropy base64url token")
    if args.remote_mcp and (not re.fullmatch(r"[A-Za-z0-9_-]{43,128}", reader) or reader == phone):
        parser.error("Set CYANBRIDGE_MCP_TOKEN to a separate high-entropy base64url token")

    os.umask(0o077)
    hosts = [str(address), "localhost"] if address.is_loopback else [str(address)]
    app = create_https_app(Catalogue(args.db), phone, reader, hosts)
    uvicorn.run(app, host=str(address), port=args.port, ssl_certfile=args.cert, ssl_keyfile=args.key,
                proxy_headers=False, access_log=False, limit_concurrency=8, timeout_keep_alive=5)


if __name__ == "__main__":
    main()
