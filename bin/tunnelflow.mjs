#!/usr/bin/env node
import { spawn } from 'node:child_process';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const backendOut = path.join(rootDir, 'backend', 'out');
const webRoot = path.join(rootDir, 'frontend', 'dist');
const keystore = path.join(rootDir, 'certs', 'edge-keystore.p12');

const rawArgs = process.argv.slice(2);

if (rawArgs.includes('--help') || rawArgs.includes('-h')) {
  console.log(`
TunnelFlow — Self-Hosted Reverse Tunnel & Live Traffic Inspector

Usage:
  tunnelflow <port> [options]          Forward a local port (e.g. after npm run dev)
  tunnelflow --port <port> [options]   Same as above

Options:
  --port, -p <port>        Local app port to expose (default: 3000)
  --subdomain, -s <name>   Tunnel subdomain (default: app)
  --public-port <port>     Public HTTP port for EdgeServer (default: 18080)
  --inspector-port <port>  Inspector dashboard port (default: 4040)
  --edge-host <host>       Connect to a remote EdgeServer VPS instead of local Edge
  --edge-port <port>       Remote EdgeServer control port (default: 7000)
  --token <jwt|api-key>    Auth token (default: dev-api-key-123)
`);
  process.exit(0);
}

function getArg(names, fallback) {
  for (let i = 0; i < rawArgs.length - 1; i++) {
    if (names.includes(rawArgs[i])) return rawArgs[i + 1];
  }
  return fallback;
}

// Allow shorthand: `tunnelflow 8080`
const positionalPort = rawArgs.find((a) => /^\d+$/.test(a));
const localPort = getArg(['--port', '-p'], positionalPort || '3000');
const subdomain = getArg(['--subdomain', '-s'], 'app');
const publicPort = getArg(['--public-port'], '18080');
const httpsPort = String(Number(publicPort) + 363);
const controlPort = getArg(['--edge-port'], '17000');
const inspectorPort = getArg(['--inspector-port'], '4040');
const remoteEdgeHost = getArg(['--edge-host'], null);
const token = getArg(['--token'], 'dev-api-key-123');

function getLanIps() {
  const nets = os.networkInterfaces();
  const ips = [];
  for (const [name, list] of Object.entries(nets)) {
    if (!list) continue;
    for (const net of list) {
      if (net.family === 'IPv4' && !net.internal && !net.address.startsWith('169.254.')) {
        ips.push({ name, address: net.address });
      }
    }
  }
  return ips;
}

const children = [];
function shutdown() {
  for (const c of children) {
    try { c.kill(); } catch {}
  }
  process.exit(0);
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);

if (!remoteEdgeHost) {
  // Local / LAN / Router Port-Forwarding mode: start EdgeServer + TunnelAgent together
  const edge = spawn(
    'java',
    [
      '-cp', backendOut,
      'dev.tunnel.edge.EdgeServer',
      '--http-port', publicPort,
      '--https-port', httpsPort,
      '--control-port', controlPort,
      '--domain', 'localhost',
      '--default-subdomain', subdomain,
      '--keystore', keystore,
    ],
    { stdio: 'inherit' }
  );
  children.push(edge);

  setTimeout(() => {
    const agent = spawn(
      'java',
      [
        '-cp', backendOut,
        'dev.tunnel.agent.TunnelAgent',
        'start',
        '--port', localPort,
        '--subdomain', subdomain,
        '--edge-host', '127.0.0.1',
        '--edge-port', controlPort,
        '--inspector-port', inspectorPort,
        '--web-root', webRoot,
        '--token', token,
        '--insecure-tls',
      ],
      { stdio: 'inherit' }
    );
    children.push(agent);

    console.log('\n=== TunnelFlow Ready ===');
    console.log(`  Local target : http://127.0.0.1:${localPort}`);
    console.log(`  Local URL    : http://${subdomain}.localhost:${publicPort}`);
    for (const ip of getLanIps()) {
      console.log(`  Forward URL  : http://${ip.address}:${publicPort} (${ip.name})`);
    }
    console.log(`  Inspector UI : http://localhost:${inspectorPort}\n`);
  }, 1000);
} else {
  // Remote VPS Edge mode
  const agent = spawn(
    'java',
    [
      '-cp', backendOut,
      'dev.tunnel.agent.TunnelAgent',
      'start',
      '--port', localPort,
      '--subdomain', subdomain,
      '--edge-host', remoteEdgeHost,
      '--edge-port', getArg(['--edge-port'], '7000'),
      '--inspector-port', inspectorPort,
      '--web-root', webRoot,
      '--token', token,
      '--insecure-tls',
    ],
    { stdio: 'inherit' }
  );
  children.push(agent);
}
