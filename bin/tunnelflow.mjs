#!/usr/bin/env node
import { spawn, spawnSync } from 'node:child_process';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { ensureBuilt } from './build.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const backendOut = path.join(rootDir, 'backend', 'out');
const keystore = path.join(rootDir, 'certs', 'edge-keystore.p12');

const rawArgs = process.argv.slice(2);
const cmd = rawArgs[0];

if (!cmd || rawArgs.includes('--help') || rawArgs.includes('-h')) {
  console.log(`
TunnelFlow — Self-Hosted Reverse Tunneling Engine & URL Forwarder (CLI)

Usage:
  tunnelflow <port> [options]          Forward a local port (local/LAN/router OR remote VPS)
  tunnelflow forward <port> [options]  Same as above
  tunnelflow edge [options]            Run the Public Edge Relay Server (ports 80/443/7000)
  tunnelflow token [options]           Generate an HS256 JWT auth token
  tunnelflow build                     Recompile the Java 21 engine
  tunnelflow test                      Run the unit & end-to-end test suite

Forward Options:
  --port, -p <port>        Local service port to forward (default: 3000)
  --local-host <host>      Local target host (default: 127.0.0.1)
  --subdomain, -s <name>   Tunnel subdomain (default: app)
  --public-port <port>     Public HTTP port in standalone mode (default: 18080)
  --https-port <port>      Public HTTPS port in standalone mode (default: 18443, -1 disables)
  --edge-host <host>       Remote Edge Relay host (omit to run local Edge + Agent together)
  --edge-port <port>       Edge Control Plane port (default: 7000 remote / 17000 local)
  --token <jwt|api-key>    Auth token (default: dev-api-key-123)
  --log                    Print per-stream transfer & latency logs to stdout
  --insecure-tls           Trust self-signed Edge TLS certificates

Edge Server Options:
  --bind <ip>              Bind address (default: 0.0.0.0)
  --http-port <port>       Public HTTP port (default: 8080)
  --https-port <port>      Public HTTPS TLS 1.3 port (default: 8443, -1 disables)
  --control-port <port>    Control Plane TLS 1.3 port (default: 7000)
  --domain <domain>        Base routing domain (default: yourdomain.dev)
  --default-subdomain <s>  Fallback subdomain for direct IP:Port access
  --rate-burst <n>         Token-bucket burst capacity (default: 100)
  --rate-rps <n>           Token-bucket refill rate/sec (default: 50)
  --jwt-secret <secret>    HS256 signing secret
  --api-key <key>          Static API key
`);
  process.exit(0);
}

ensureBuilt(cmd === 'build');

if (cmd === 'build') {
  console.log('[TunnelFlow] Build complete.');
  process.exit(0);
}

if (cmd === 'test') {
  const res = spawnSync('java', ['-cp', backendOut, 'dev.tunnel.test.ProtocolAndE2ETest'], { stdio: 'inherit' });
  process.exit(res.status ?? 1);
}

if (cmd === 'token') {
  const res = spawnSync('java', ['-cp', backendOut, 'dev.tunnel.agent.TunnelAgent', ...rawArgs], { stdio: 'inherit' });
  process.exit(res.status ?? 1);
}

if (cmd === 'edge') {
  const res = spawnSync('java', ['-cp', backendOut, 'dev.tunnel.edge.EdgeServer', ...rawArgs.slice(1)], { stdio: 'inherit' });
  process.exit(res.status ?? 1);
}

function getArg(names, fallback) {
  for (let i = 0; i < rawArgs.length - 1; i++) {
    if (names.includes(rawArgs[i])) return rawArgs[i + 1];
  }
  return fallback;
}

function hasFlag(names) {
  return rawArgs.some((a) => names.includes(a));
}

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

const positionalPort = rawArgs.find((a) => /^\d+$/.test(a));
const localPort = getArg(['--port', '-p'], positionalPort || '3000');
const localHost = getArg(['--local-host'], '127.0.0.1');
const subdomain = getArg(['--subdomain', '-s'], 'app');
const publicPort = getArg(['--public-port'], '18080');
const httpsPort = getArg(['--https-port'], String(Number(publicPort) + 363));
const remoteEdgeHost = getArg(['--edge-host'], null);
const token = getArg(['--token'], 'dev-api-key-123');
const logFlag = hasFlag(['--log']) ? ['--log'] : [];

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
  const localControlPort = getArg(['--edge-port'], '17000');
  const edge = spawn(
    'java',
    [
      '-cp', backendOut,
      'dev.tunnel.edge.EdgeServer',
      '--http-port', publicPort,
      '--https-port', httpsPort,
      '--control-port', localControlPort,
      '--domain', 'localhost',
      '--default-subdomain', subdomain,
      '--keystore', keystore,
    ],
    { stdio: 'inherit' }
  );
  children.push(edge);
  edge.on('exit', (code) => { if (code !== null && code !== 0) process.exit(code); });

  setTimeout(() => {
    const agent = spawn(
      'java',
      [
        '-cp', backendOut,
        'dev.tunnel.agent.TunnelAgent',
        'start',
        '--local-host', localHost,
        '--port', localPort,
        '--subdomain', subdomain,
        '--edge-host', '127.0.0.1',
        '--edge-port', localControlPort,
        '--token', token,
        '--insecure-tls',
        ...logFlag,
      ],
      { stdio: 'inherit' }
    );
    children.push(agent);

    console.log('\n=== TunnelFlow Forwarding Active ===');
    console.log(`  Target       : http://${localHost}:${localPort}`);
    console.log(`  Local URL    : http://${subdomain}.localhost:${publicPort}`);
    for (const ip of getLanIps()) {
      console.log(`  Forward URL  : http://${ip.address}:${publicPort} (${ip.name})`);
    }
    console.log('');
  }, 800);
} else {
  const remoteControlPort = getArg(['--edge-port'], '7000');
  const insecureFlag = hasFlag(['--insecure-tls']) ? ['--insecure-tls'] : [];
  const agent = spawn(
    'java',
    [
      '-cp', backendOut,
      'dev.tunnel.agent.TunnelAgent',
      'start',
      '--local-host', localHost,
      '--port', localPort,
      '--subdomain', subdomain,
      '--edge-host', remoteEdgeHost,
      '--edge-port', remoteControlPort,
      '--token', token,
      ...insecureFlag,
      ...logFlag,
    ],
    { stdio: 'inherit' }
  );
  children.push(agent);
}
