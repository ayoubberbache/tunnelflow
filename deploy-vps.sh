#!/usr/bin/env bash
set -euo pipefail

# Self-Hosted TunnelFlow Edge Relay Server — VPS Setup Script
# Run on a Linux VPS (Ubuntu/Debian) with Docker installed and ports 80, 443, 7000 open.

DOMAIN="${EDGE_DOMAIN:-yourdomain.com}"
JWT_SECRET="${TUNNEL_JWT_SECRET:-$(openssl rand -hex 32)}"
API_KEY="${TUNNEL_API_KEY:-$(openssl rand -hex 16)}"

echo "=== Building TunnelFlow Edge Relay Server ==="
docker build -f Dockerfile.edge -t tunnelflow-edge:latest .

docker rm -f tunnelflow-edge 2>/dev/null || true

docker run -d \
  --name tunnelflow-edge \
  --restart unless-stopped \
  -p 80:80 \
  -p 443:443 \
  -p 7000:7000 \
  -e EDGE_DOMAIN="$DOMAIN" \
  -e TUNNEL_JWT_SECRET="$JWT_SECRET" \
  -e TUNNEL_API_KEY="$API_KEY" \
  -v tunnelflow-certs:/app/certs \
  tunnelflow-edge:latest

echo ""
echo "=== Edge Relay Server is LIVE ==="
echo "Domain:     *.$DOMAIN"
echo "API Key:    $API_KEY"
echo "JWT Secret: $JWT_SECRET"
echo ""
echo "Connect from your PC:"
echo "  .\\tunnel.ps1 start --port 13000 --subdomain leafora --edge-host <VPS_PUBLIC_IP> --edge-port 7000 --token $API_KEY --insecure-tls"
