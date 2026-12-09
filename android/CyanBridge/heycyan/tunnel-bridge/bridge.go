// Package tunnelbridge provides a small gomobile binding for the official OpenAI tunnel SDK.
package tunnelbridge

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"regexp"
	"strings"
	"sync/atomic"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
	tunnel "github.com/openai/tunnel-client"
)

var tunnelID = regexp.MustCompile(`^tunnel_([a-z0-9]{4}_)?[a-z0-9]{32}$`)

type authenticatedLocal struct {
	token string
	port  string
	gate  context.Context
	next  http.RoundTripper
}

func (a authenticatedLocal) RoundTrip(req *http.Request) (*http.Response, error) {
	if a.gate.Err() != nil || req.URL.Scheme != "http" || req.URL.Host != a.port || req.URL.Path != "/mcp" || req.URL.RawQuery != "" {
		return nil, errors.New("MCP local endpoint unavailable")
	}
	copy := req.Clone(req.Context())
	copy.Header.Set("Authorization", "Bearer "+a.token)
	return a.next.RoundTrip(copy)
}

// Client owns one SDK runtime. Close cancels it and permanently revokes its local transport.
type Client struct {
	sdk        *tunnel.Client
	ctx        context.Context
	cancel     context.CancelFunc
	started    atomic.Bool
	health     atomic.Int32
	reconnects atomic.Int64
}

// NewClient constructs the official SDK against the authenticated Kotlin loopback endpoint.
// It performs no network operation until Run is called.
func NewClient(id, key string, port int, token string) (*Client, error) {
	return newClient(id, key, port, token, "https://api.openai.com")
}

// The base URL is injectable only inside this Go package for loopback tests.
func newClient(id, key string, port int, token, baseURL string) (*Client, error) {
	if !tunnelID.MatchString(id) || !strings.HasPrefix(key, "sk-") ||
		strings.HasPrefix(key, "sk-admin") || strings.ContainsAny(key, " \t\r\n") ||
		len(key) > 512 || port < 1 || port > 65535 || token == "" {
		return nil, errors.New("invalid tunnel configuration")
	}
	ctx, cancel := context.WithCancel(context.Background())
	c := &Client{ctx: ctx, cancel: cancel}
	transport := localTransport(ctx, port, token)
	sdk, err := tunnel.New(tunnel.Config{
		TunnelID: id, APIKey: key, ControlPlaneBaseURL: baseURL,
		MaxInFlightRequests: 1, LogWriter: c, LogLevel: slog.LevelInfo,
	}, transport)
	if err != nil {
		cancel()
		return nil, errors.New("tunnel SDK rejected configuration")
	}
	c.sdk = sdk
	return c, nil
}

// Write consumes SDK diagnostics in memory. Only fixed events become counters or status.
func (c *Client) Write(p []byte) (int, error) {
	line := string(p)
	switch {
	case strings.Contains(line, `msg="poll failed; backing off"`) ||
		strings.Contains(line, `msg="poll timed out; backing off"`):
		if strings.Contains(line, " status_code=401 ") || strings.Contains(line, " status_code=403 ") {
			c.health.Store(4)
		} else {
			c.health.Store(2)
		}
	case strings.Contains(line, `msg="poller recovered; polling operational"`):
		c.reconnects.Add(1)
		c.health.Store(1)
	}
	return len(p), nil
}

// Run blocks until canceled or the SDK terminates. Errors are intentionally redacted.
func (c *Client) Run() error {
	if !c.started.CompareAndSwap(false, true) || c.ctx.Err() != nil {
		return nil
	}
	if err := c.sdk.Run(c.ctx); err != nil && c.ctx.Err() == nil {
		return errors.New("tunnel runtime stopped with an error")
	}
	return nil
}

// Status reports connecting (0), ready (1), retrying (2), closed (3), or auth denied (4).
func (c *Client) Status() int {
	if c.ctx.Err() != nil {
		return 3
	}
	if health := c.health.Load(); health == 2 || health == 4 {
		return int(health)
	}
	select {
	case <-c.sdk.Ready():
		return 1
	default:
		return 0
	}
}

func (c *Client) Reconnects() int64 { return c.reconnects.Load() }

func (c *Client) Close() { c.cancel() }

// Probe requests an image through the official MCP Go SDK on loopback only.
// It never constructs or starts an OpenAI tunnel.
func Probe(port int, token string) (int, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	client := mcp.NewClient(&mcp.Implementation{Name: "CyanBridge diagnostic", Version: "0.1.0"}, nil)
	session, err := client.Connect(ctx, localTransport(ctx, port, token), nil)
	if err != nil {
		return 0, errors.New("MCP local handshake failed")
	}
	defer session.Close()
	result, err := session.CallTool(ctx, &mcp.CallToolParams{Name: "get_latest_photo"})
	if err != nil || result.IsError || len(result.Content) != 1 {
		return 0, errors.New("MCP diagnostic image unavailable")
	}
	image, ok := result.Content[0].(*mcp.ImageContent)
	if !ok || image.MIMEType != "image/png" || len(image.Data) == 0 {
		return 0, errors.New("unexpected diagnostic image")
	}
	return len(image.Data), nil
}

func localTransport(ctx context.Context, port int, token string) *mcp.StreamableClientTransport {
	host := fmt.Sprintf("127.0.0.1:%d", port)
	return &mcp.StreamableClientTransport{
		Endpoint: "http://" + host + "/mcp",
		HTTPClient: &http.Client{
			Transport:     authenticatedLocal{token: token, port: host, gate: ctx, next: &http.Transport{DisableKeepAlives: true}},
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
			Timeout:       20 * time.Second,
		},
		DisableStandaloneSSE: true,
		MaxRetries:           -1,
	}
}
