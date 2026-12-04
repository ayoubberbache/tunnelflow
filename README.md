# TunnelFlow — Self-Hosted Reverse Tunneling Engine & Live Traffic Inspector

An open-source reverse tunneling engine and real-time HTTP traffic inspector built with **Java 21 (Virtual Threads + TLS 1.3)** and **React + TypeScript + Tailwind CSS + Framer Motion + OGL**.

## Architecture

1. **Public Edge Relay Server** (`dev.tunnel.edge.EdgeServer`)
   - Listens on HTTP (`:8080` / `:80`), HTTPS (`:8443` / `:443`, TLS 1.3), and Control Plane (`:7000`, TLS 1.3).
   - Routes incoming requests by **TLS SNI** or **HTTP `Host` header** (`*.yourdomain.dev`, with `X-Tunnel-Subdomain` fallback for local testing).
   - Enforces **HS256 JWT / API-key authentication** and per-tunnel **Token-Bucket rate limiting** (`429 Too Many Requests`).

2. **Custom Multiplexed Tunnel Protocol** (`dev.tunnel.protocol.*`)
   - Single persistent TLS 1.3 TCP connection between agent and edge.
   - 9-byte binary header: `StreamID (4B) | FrameType (1B) | Length (4B) | Payload`.
   - Frame types: `OPEN`, `DATA`, `CLOSE`, `PING`, `PONG`, `WINDOW_UPDATE` (256 KiB per-stream flow control), `AUTH`, `AUTH_OK`, `AUTH_ERR`.

3. **Local CLI Agent** (`dev.tunnel.agent.TunnelAgent`)
   - Initiates outbound TLS 1.3 connection (bypassing NAT/firewalls) with exponential-backoff reconnection.
   - Demultiplexes concurrent virtual streams to `127.0.0.1:<port>` on Java 21 Virtual Threads.
   - Tees traffic into a non-blocking **HTTP Traffic Tap** (`HttpTrafficTap`).

4. **Live Traffic Inspector & Request Replayer** (`localhost:4040`)
   - Pure Java 21 HTTP + RFC 6455 WebSocket server pushing live captured requests, headers, JSON bodies, and latency waterfalls.
   - **Modify & Replay** modal sends tweaked requests directly to your local service (`POST /api/replay`).

## Quick Start

### 1. Build Backend & Frontend
```powershell
.\build.ps1
```

### 2. Run the Automated Test Suite
```powershell
java -cp backend\out dev.tunnel.test.ProtocolAndE2ETest
```

### 3. Start the Edge Server & Local Agent
```powershell
# Terminal 1: Start Edge Relay Server
java -cp backend\out dev.tunnel.edge.EdgeServer --http-port 8080 --https-port 8443 --control-port 7000 --domain yourdomain.dev

# Terminal 2: Start Local CLI Agent
.\tunnel.ps1 start --port 3000 --subdomain api-demo --edge-host 127.0.0.1 --edge-port 7000
```

Open `http://localhost:4040` for the Live Traffic Inspector.

### 4. Test a Tunneled Request
```powershell
curl.exe -H "Host: api-demo.yourdomain.dev" http://127.0.0.1:8080/
```

### 5. Self-Hosting Your Own Cloudflare (VPS Setup)

To expose local websites on your PC to anyone on the internet:

1. **DNS**: Add a wildcard `A` record `*.yourdomain.com` pointing to your VPS public IP.
2. **Firewall**: Allow inbound TCP ports `80` (HTTP), `443` (HTTPS TLS 1.3), and `7000` (Tunnel Control Plane).
3. **Run on your VPS**:
   ```bash
   EDGE_DOMAIN=yourdomain.com ./deploy-vps.sh
   ```
4. **Connect from your PC**:
   ```powershell
   .\tunnel.ps1 start --port 13000 --subdomain leafora --edge-host <VPS_PUBLIC_IP> --edge-port 7000 --token <API_KEY_OR_JWT> --insecure-tls
   ```
   Anyone on the internet can now visit `http://leafora.yourdomain.com`, while you inspect and replay live traffic at `http://localhost:4040`.

### 6. Docker Compose & k6 Benchmarks
```powershell
docker compose up -d edge demo-app
docker compose --profile bench run --rm k6
```
