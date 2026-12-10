#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mobile=v0.0.0-20261202152028-1141fba19917
go install "golang.org/x/mobile/cmd/gomobile@$mobile" "golang.org/x/mobile/cmd/gobind@$mobile"
export PATH="$(go env GOPATH)/bin:$PATH"
export CGO_LDFLAGS="${CGO_LDFLAGS:-} -Wl,-z,max-page-size=16384"
mkdir -p ../libs
GOFLAGS="-buildvcs=false ${GOFLAGS:-}" gomobile bind -target android/arm64 -androidapi 31 -javapkg com.fersaiyan.cyanbridge.nativebridge -o ../libs/secure-mcp-tunnel.aar .
rm -f ../libs/secure-mcp-tunnel-sources.jar
# Keep third-party license texts with the redistributed native code.
module_list=$(mktemp)
trap 'rm -f "$module_list"' EXIT
GOOS=android GOARCH=arm64 CGO_ENABLED=1 go list -deps -f '{{with .Module}}{{.Path}}{{"\t"}}{{.Dir}}{{end}}' . |
  sort -u > "$module_list"
python3 - "$module_list" "$(go env GOROOT)" <<'PY'
from pathlib import Path
import sys
import zipfile

archive = Path("../libs/secure-mcp-tunnel.aar")
with zipfile.ZipFile(archive, "a", compression=zipfile.ZIP_DEFLATED) as aar:
    aar.write(Path(sys.argv[2]) / "LICENSE", "assets/tunnel-licenses/go/LICENSE")
    for line in Path(sys.argv[1]).read_text().splitlines():
        if "\t" not in line:
            continue
        module, directory = line.split("\t", 1)
        if not directory or module == "github.com/Jpedrotas/CyanBridge-MCP/tunnelbridge":
            continue
        for path in Path(directory).iterdir():
            if path.is_file() and path.name.upper().startswith(("LICENSE", "LICENCE", "COPYING", "NOTICE")):
                aar.write(path, f"assets/tunnel-licenses/{module}/{path.name}")
PY
