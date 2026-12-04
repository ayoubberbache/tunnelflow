# TunnelFlow

**A lightweight, zero-dependency, self-hosted reverse tunneling engine and CLI URL forwarder.**  
Expose local web apps and APIs behind NAT/firewalls over a single **TLS 1.3 multiplexed TCP connection** using **Java 21 Virtual Threads**—built as an open-source, self-hosted alternative to ngrok and Cloudflare Tunnel.

---

## Architecture

```
Public Caller ──HTTP/HTTPS──► Edge Relay Server (:80 / :443)
                                    │
                        Host / TLS SNI / Fallback Routing
                        + Token-Bucket Rate Limiter
                                    │
                   Single Persistent TLS 1.3 Connection (:7000)
                   9-byte Binary Multiplexed Framing (MuxSession)
                                    │
                                    ▼
                            Local CLI Agent
                      (NAT Bypass + Auto-Reconnect)
                                    │
                          Virtual Thread Streams
                                    ▼
                        Local Service (127.0.0.1:PORT)
```

### Core Components

| Component | Source | Responsibility |
|---|---|---|
| **Multiplexed Protocol** | [`dev.tunnel.protocol`](backend/src/dev/tunnel/protocol) | 9-byte binary framing (`OPEN`, `DATA`, `CLOSE`, `PING`, `PONG`, `WINDOW_UPDATE`, `AUTH`), 64 KiB buffered I/O, 512 KiB per-stream flow control |
| **Security & Rate Limiting** | [`dev.tunnel.security`](backend/src/dev/tunnel/security) | TLS 1.3 `SSLContext` (auto-generated dev PKCS12 keystore via `keytool`), HS256 JWT + static API-key auth, Token-Bucket rate limiter |
| **Public Edge Relay Server** | [`EdgeServer.java`](backend/src/dev/tunnel/edge/EdgeServer.java) | Accepts public HTTP/HTTPS traffic, routes by HTTP `Host`, TLS SNI, `X-Tunnel-Subdomain`, or `--default-subdomain` |
| **Local CLI Agent & Wrapper** | [`TunnelAgent.java`](backend/src/dev/tunnel/agent/TunnelAgent.java), [`tunnelflow.mjs`](bin/tunnelflow.mjs) | Outbound TLS 1.3 connection, exponential-backoff reconnect (`500ms` → `30s`), concurrent stream demultiplexing |

---

## Prerequisites

- **Java 21+ JDK** (`java` and `javac` on `PATH`)
- **Node.js 18+** (for the global `tunnelflow` / `tunnel` CLI wrapper)
- **Docker** *(optional, for one-command VPS Edge deployment and `k6` benchmarks)*

---

## Installation from GitHub

### Option 1: Install Globally with `npm` (Recommended)

Install directly from GitHub—`postinstall` automatically compiles the Java 21 engine (`backend/src` → `backend/out`):

```bash
npm install -g git+https://github.com/<YOUR_USERNAME>/<YOUR_REPO>.git
```

Verify the installation:

```bash
tunnelflow --help
```

> **Windows PowerShell note:** If PowerShell script execution is disabled (`Restricted`), invoke `tunnelflow.cmd` instead of `tunnelflow`, or run `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned`.

### Option 2: Clone & Link Locally

```bash
git clone https://github.com/<YOUR_USERNAME>/<YOUR_REPO>.git
cd <YOUR_REPO>
npm install && npm link
```

Verify the engine and run the test suite:

```bash
tunnelflow test
```

---

## How to Use It to Forward URLs

### 1. Forward Any Local App After `npm run dev` (LAN / VPN / Port Forwarding)

Start your web app or API as usual (for example, Vite on `:8080`, Next.js/Express on `:3000`, or FastAPI on `:8000`):

```bash
npm run dev
```

In a second terminal, forward that port with a single command:

```bash
tunnelflow 3000 --subdomain myapp
```

*(Or `tunnelflow.cmd 3000 --subdomain myapp` in restricted PowerShell.)*

TunnelFlow launches both the local Edge Relay and the Agent, printing every URL you can share immediately:

- **Localhost subdomain**: `http://myapp.localhost:18080`
- **Wi-Fi / LAN URL**: `http://<YOUR_LAN_IP>:18080` (reachable by anyone on your local network or VPN such as Radmin/Tailscale)
- **Router Port Forwarding**: Forward external TCP port `18080` (or `80`) on your router to `<YOUR_LAN_IP>:18080`, then share `http://<YOUR_PUBLIC_IP>:18080` with anyone on the internet.

Pass `--log` to print per-stream transfer sizes and latency to your terminal:

```bash
tunnelflow 3000 --subdomain myapp --log
```

---

### 2. Self-Hosted Public Edge Relay on a Cloud VPS (Custom Domain)

To expose local apps on your PC at a clean custom domain (e.g., `https://api-demo.yourdomain.com`) without touching your home router:

#### Step A — Deploy the Edge Relay on your VPS

1. Point a wildcard DNS `A` record `*.yourdomain.com` to your VPS public IP.
2. Open TCP ports `80` (HTTP), `443` (HTTPS TLS 1.3), and `7000` (Control Plane TLS 1.3).
3. Clone the repo on the VPS and run [`deploy-vps.sh`](deploy-vps.sh):

```bash
EDGE_DOMAIN=yourdomain.com ./deploy-vps.sh
```

Or run directly with Java 21:

```bash
tunnelflow edge \
  --http-port 80 \
  --https-port 443 \
  --control-port 7000 \
  --domain yourdomain.com \
  --jwt-secret "replace-with-strong-secret" \
  --api-key "replace-with-strong-api-key"
```

#### Step B — Mint a JWT Token (Optional)

```bash
tunnelflow token --subject dev-laptop --ttl 86400 --secret "replace-with-strong-secret"
```

#### Step C — Forward Your Local App Through the VPS

On your PC, start your app and connect to your VPS Edge Relay:

```bash
tunnelflow 3000 \
  --subdomain api-demo \
  --edge-host <VPS_PUBLIC_IP> \
  --edge-port 7000 \
  --token "<YOUR_JWT_OR_API_KEY>"
```

Anyone on the internet can now visit **`http://api-demo.yourdomain.com`** (or **`https://api-demo.yourdomain.com`**).

> If your VPS uses a self-signed dev keystore instead of a CA-signed certificate, add `--insecure-tls`.

---

### 3. Integrate Into Any Project's `package.json`

Add a `"tunnel"` script to your project so teammates can share dev servers with `npm run tunnel`:

```json
{
  "scripts": {
    "dev": "vite --port 3000",
    "tunnel": "tunnelflow 3000 --subdomain myapp --log"
  }
}
```

---

## CLI Reference

```text
tunnelflow <port> [options]          Forward a local port (standalone or via remote Edge)
tunnelflow forward <port> [options]  Alias for forwarding a local port
tunnelflow edge [options]            Start the Public Edge Relay Server
tunnelflow token [options]           Issue an HS256 JWT token
tunnelflow build                     Compile backend/src -> backend/out
tunnelflow test                      Run unit & end-to-end integration tests
```

### Forward Options

| Flag | Default | Description |
|---|---|---|
| `--port`, `-p` | `3000` | Local port to expose (also accepted as first positional argument) |
| `--local-host` | `127.0.0.1` | Local target hostname/IP |
| `--subdomain`, `-s` | `app` | Subdomain to register (`[a-z0-9-]{2,48}`) |
| `--public-port` | `18080` | Public HTTP port when running standalone local Edge |
| `--https-port` | `18443` | Public HTTPS TLS 1.3 port in standalone mode (`-1` disables) |
| `--edge-host` | *(local)* | Remote Edge Relay host/IP; omit to launch local Edge + Agent together |
| `--edge-port` | `7000` / `17000` | Control Plane port (`7000` remote, `17000` standalone) |
| `--token` | `dev-api-key-123` | HS256 JWT or static API key |
| `--log` | `false` | Log per-stream byte count and duration on close |
| `--insecure-tls` | `false` | Trust self-signed TLS 1.3 Edge certificates |

### Edge Server Options (`tunnelflow edge`)

| Flag | Env Var | Default | Description |
|---|---|---|---|
| `--bind` | `EDGE_BIND` | `0.0.0.0` | Network interface to bind |
| `--http-port` | `EDGE_HTTP_PORT` | `8080` | Public HTTP listener port |
| `--https-port` | `EDGE_HTTPS_PORT` | `8443` | Public HTTPS (TLS 1.3) port (`-1` disables) |
| `--control-port` | `EDGE_CONTROL_PORT` | `7000` | Multiplexed TLS 1.3 control plane port |
| `--domain` | `EDGE_DOMAIN` | `yourdomain.dev` | Wildcard routing domain (`*.domain`) |
| `--default-subdomain` | `EDGE_DEFAULT_SUBDOMAIN` | *(none)* | Fallback subdomain for direct `IP:Port` requests without a matching `Host` |
| `--rate-burst` | `EDGE_RATE_BURST` | `100` | Token-bucket burst capacity per tunnel + client IP |
| `--rate-rps` | `EDGE_RATE_RPS` | `50` | Token-bucket sustained requests/sec refill rate |
| `--jwt-secret` | `TUNNEL_JWT_SECRET` | `dev-super-secret-change-in-prod` | HMAC-SHA256 signing secret |
| `--api-key` | `TUNNEL_API_KEY` | `dev-api-key-123` | Static API key for tunnel agents |
| `--keystore` | `EDGE_KEYSTORE` | `certs/edge-keystore.p12` | PKCS12 keystore (auto-generated via `keytool` if missing) |

---

## Binary Protocol Specification

Every message sent over the persistent TLS 1.3 control socket uses a **9-byte big-endian header** followed by a variable-length payload:

```text
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                        StreamID (4 bytes)                     |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|FrameType (1B) |                Length (4 bytes) ...           |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
| ... Length    |            Payload (Length bytes) ...         |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

| Code | FrameType | StreamID | Purpose |
|---|---|---|---|
| `0x01` | `OPEN` | `>= 1` | Open a new virtual bidirectional stream |
| `0x02` | `DATA` | `>= 1` | Raw HTTP/WebSocket/TCP payload bytes (max 32 KiB per chunk) |
| `0x03` | `CLOSE` | `>= 1` | Close a virtual stream |
| `0x04` | `PING` | `0` | Heartbeat with 8-byte nanosecond timestamp |
| `0x05` | `PONG` | `0` | Heartbeat echo for RTT measurement |
| `0x06` | `WINDOW_UPDATE` | `>= 1` | 4-byte flow-control credit replenishment (512 KiB initial window) |
| `0x07` | `AUTH` | `0` | Client authentication (`<token>\n<subdomain>`) |
| `0x08` | `AUTH_OK` | `0` | Registration confirmed; payload contains public URL |
| `0x09` | `AUTH_ERR` | `0` | Authentication or registration rejected |

---

## Testing & Benchmarks

### Run Automated Unit & Integration Tests

```bash
tunnelflow test
```

Verifies buffered binary framing (`FrameCodec`), HS256 JWT + API-key verification (`JwtAuth`), `TokenBucketLimiter`, TLS 1.3 control handshake, and 50 concurrent multiplexed GET/POST streams end-to-end.

### Run `k6` Load Benchmarks (Docker Compose)

```bash
docker compose up -d edge demo-app
# Connect an agent to the edge container, then run:
docker compose --profile bench run --rm k6
```

Load test script: [`benchmarks/load-test.js`](benchmarks/load-test.js).
