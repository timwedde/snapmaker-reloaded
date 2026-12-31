// Local comparison only. Pre-compress before measurement and serve both builds identically.
import { createServer } from 'node:http';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { extname, join } from 'node:path';
import { gzipSync } from 'node:zlib';

const root = import.meta.dirname;
const limit = 64 * 1024 * 1024;
const types = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.mjs': 'text/javascript',
  '.css': 'text/css', '.wasm': 'application/wasm', '.json': 'application/json',
  '.png': 'image/png', '.svg': 'image/svg+xml', '.ttf': 'font/ttf', '.woff2': 'font/woff2'
};

export function assets() {
  const files = new Map();
  function add(url, file) {
    const raw = readFileSync(file);
    const gzip = gzipSync(raw, { level: 9 });
    files.set(url, { raw, gzip, type: types[extname(file)] ?? 'application/octet-stream' });
  }
  if (existsSync(join(root, 'index.html'))) add('/', join(root, 'index.html'));
  for (const app of ['svelte', 'rune']) {
    const dist = join(root, app, 'dist');
    if (!existsSync(dist)) continue;
    for (const entry of readdirSync(dist, { recursive: true, withFileTypes: true })) {
      if (!entry.isFile() || /\.(br|gz|map)$/.test(entry.name)) continue;
      const file = join(entry.parentPath, entry.name);
      add('/' + app + file.slice(dist.length), file);
    }
  }
  return files;
}

async function upload(req, res) {
  let bytes = 0;
  for await (const chunk of req) {
    bytes += chunk.length;
    if (bytes > limit) return res.writeHead(413).end();
  }
  res.writeHead(bytes ? 200 : 400, { 'Content-Type': 'application/json', 'X-Uploaded-Bytes': bytes }).end(JSON.stringify({ bytes }));
}

export function start(port = 0) {
  const files = assets();
  const server = createServer((req, res) => {
    const host = req.headers.host;
    if (host !== '127.0.0.1:' + req.socket.localPort && host !== 'localhost:' + req.socket.localPort)
      return res.writeHead(403).end();
    const path = new URL(req.url, 'http://' + host).pathname;
    if (path === '/upload' && req.method === 'POST') {
      if (req.headers.origin && req.headers.origin !== 'http://' + host) return res.writeHead(403).end();
      if (Number(req.headers['content-length']) > limit) return res.writeHead(413).end();
      return upload(req, res).catch(() => res.destroy());
    }
    const asset = files.get(path === '/' ? '/' : path.endsWith('/') ? path + 'index.html' : path);
    if (!asset || !['HEAD', 'GET'].includes(req.method)) return res.writeHead(404).end();
    const zip = req.headers['accept-encoding']?.includes('gzip') && asset.gzip.length < asset.raw.length;
    const body = zip ? asset.gzip : asset.raw;
    if (zip) res.setHeader('Content-Encoding', 'gzip');
    res.writeHead(200, {
      'Vary': 'Accept-Encoding', 'Content-Type': asset.type,
      'Content-Length': body.length, 'Cache-Control': 'no-cache'
    }).end(body);
  });
  return server.listen(port, '127.0.0.1');
}

if (import.meta.main) {
  const server = start(Number(process.env.PORT ?? 4173));
  server.on('listening', () => console.log('Compare at http://127.0.0.1:' + server.address().port + '/'));
}
