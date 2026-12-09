package tunnelbridge

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
	"github.com/openai/tunnel-client/pkg/controlplane/wiretypes"
	"github.com/openai/tunnel-client/testsupport/mocktunnelservice"
)

func TestOfficialRuntimeForwardsImageFromAuthenticatedLoopback(t *testing.T) {
	const (
		id        = "tunnel_0123456789abcdef0123456789abcdef"
		key       = "sk-runtime-test-only"
		token     = "local-mcp-test-token"
		requestID = "synthetic-photo"
	)
	png, err := os.ReadFile("../src/main/assets/cyanbridge-pixel-test.png")
	if err != nil {
		t.Fatal(err)
	}
	local := mcp.NewServer(&mcp.Implementation{Name: "fixture", Version: "0.1.0"}, nil)
	mcp.AddTool(local, &mcp.Tool{Name: "get_latest_photo"}, func(context.Context, *mcp.CallToolRequest, map[string]any) (*mcp.CallToolResult, any, error) {
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.ImageContent{Data: png, MIMEType: "image/png"}}}, nil, nil
	})
	handler := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return local }, &mcp.StreamableHTTPOptions{Stateless: true, JSONResponse: true})
	loopback := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+token || r.URL.Path != "/mcp" {
			http.Error(w, "denied", http.StatusUnauthorized)
			return
		}
		handler.ServeHTTP(w, r)
	}))
	defer loopback.Close()
	port, err := strconv.Atoi(strings.TrimPrefix(loopback.URL, "http://127.0.0.1:"))
	if err != nil {
		t.Fatal(err)
	}

	if n, err := Probe(port, token); err != nil || n != len(png) {
		t.Fatalf("local probe: bytes=%d error=%v", n, err)
	}
	if _, err := Probe(port, "wrong"); err == nil {
		t.Fatal("probe accepted an invalid token")
	}
	if _, err := NewClient(id, "sk-admin-test-only", port, token); err == nil {
		t.Fatal("accepted an admin key")
	}

	result := make(chan struct{}, 1)
	command := mocktunnelservice.CommandResponse{
		Command: mocktunnelservice.NewCommand(requestID, json.RawMessage(`{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"get_latest_photo"}}`), nil),
		ExpectedResponses: []mocktunnelservice.ExpectedResponse{{
			RequestID: requestID,
			Assert: func(tb testing.TB, response mocktunnelservice.ReceivedResponse) {
				tb.Helper()
				var parsed struct {
					Result struct {
						Content []struct {
							Type     string
							MIMEType string
							Data     []byte
						}
					}
				}
				if response.ResponseCode != 200 || response.ResponseType != string(wiretypes.ResponsePayloadJSONRPC) ||
					json.Unmarshal(response.JSONResponse, &parsed) != nil || len(parsed.Result.Content) != 1 {
					tb.Error("missing MCP result in control-plane response")
					return
				}
				content := parsed.Result.Content[0]
				if content.Type != "image" || content.MIMEType != "image/png" || !bytes.Equal(content.Data, png) {
					tb.Error("control-plane image bytes did not match")
					return
				}
				result <- struct{}{}
			},
		}},
	}
	mock := mocktunnelservice.NewMockTunnelService(
		mocktunnelservice.WithAPIKey(key), mocktunnelservice.WithTunnelID(id),
		mocktunnelservice.WithInitializationPhaseCommandsWithoutSessionHeaders(),
		mocktunnelservice.WithCommandResponses(command),
	)
	mock.Start(t)
	client, err := newClient(id, key, port, token, mock.BaseURL().String())
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- client.Run() }()
	t.Cleanup(client.Close)
	select {
	case <-result:
	case err := <-done:
		t.Fatalf("runtime stopped before forwarding: %v", err)
	case <-time.After(15 * time.Second):
		t.Fatal("timed out waiting for image response")
	}
	client.Close()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("runtime did not stop")
	}
	req, _ := http.NewRequestWithContext(context.Background(), "POST", loopback.URL+"/mcp", nil)
	transport := localTransport(client.ctx, port, token)
	if _, err = transport.HTTPClient.Do(req); err == nil {
		t.Fatal("local transport remained usable after close")
	}
}

func TestPollDiagnosticsOnlyRetainStaticStateAndCounts(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client := &Client{ctx: ctx}
	_, _ = client.Write([]byte(`msg="poll failed; backing off" status_code=403 retry_in_ms=500 error="redacted test value"`))
	if client.Status() != 4 {
		t.Fatal("missing permission-denied state")
	}
	_, _ = client.Write([]byte(`msg="poll timed out; backing off"`))
	if client.Status() != 2 {
		t.Fatal("missing retry state")
	}
	_, _ = client.Write([]byte(`msg="poller recovered; polling operational"`))
	if client.Reconnects() != 1 {
		t.Fatal("missing recovery count")
	}
}
