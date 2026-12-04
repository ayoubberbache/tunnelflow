import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const indexHtml = fs.readFileSync(path.join(__dirname, 'index.html'), 'utf8');

const server = http.createServer((req, res) => {
  if (req.method === 'GET' && req.url === '/api/projects') {
    const body = JSON.stringify({
      studio: 'Pixel-Forge',
      projects: [
        { id: 'pf-01', name: 'Design System Core', status: 'shipped' },
        { id: 'pf-02', name: 'Realtime Canvas Engine', status: 'beta' },
      ],
    });
    res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) });
    res.end(body);
    return;
  }

  if (req.method === 'POST' && req.url === '/api/contact') {
    let raw = '';
    req.on('data', (c) => (raw += c));
    req.on('end', () => {
      const body = JSON.stringify({ received: true, payload: raw ? JSON.parse(raw) : null });
      res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) });
      res.end(body);
    });
    return;
  }

  if (req.url === '/health') {
    const body = JSON.stringify({ ok: true, site: 'Pixel-Forge' });
    res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) });
    res.end(body);
    return;
  }

  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Content-Length': Buffer.byteLength(indexHtml) });
  res.end(indexHtml);
});

server.listen(13000, '127.0.0.1', () => {
  console.log('[Pixel-Forge] Local website running on http://127.0.0.1:13000');
});
