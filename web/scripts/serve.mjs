// 零依赖静态服务器：node scripts/serve.mjs [port] [--host 0.0.0.0]
// 默认只监听 127.0.0.1（本机预览）；在远端机器上想用 Tailscale/局域网地址打开时加 --host 0.0.0.0。
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, join, normalize, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const port = Number(process.argv[2] || process.env.PORT || 5173);
// `--host` 让远端机器也能访问（Tailscale / 局域网 / 公网 IP 都取决于它绑在哪）。
// 默认仍然只绑回环，避免一个 `npm run serve` 就把开发服务器暴露到外网。
const hostIndex = process.argv.indexOf('--host');
const host = hostIndex > -1 ? process.argv[hostIndex + 1] : '127.0.0.1';
const types = {
  '.html': 'text/html; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'http://localhost');
    let path = normalize(decodeURIComponent(url.pathname));
    if (path === '/' || path === '\\') path = '/index.html';
    const file = join(root, path);
    if (!file.startsWith(root)) {
      res.writeHead(403).end('forbidden');
      return;
    }
    const body = await readFile(file);
    res.writeHead(200, {
      'content-type': types[extname(file)] ?? 'application/octet-stream',
      'cache-control': 'no-store',
    }).end(body);
  } catch {
    res.writeHead(404, { 'content-type': 'text/plain; charset=utf-8' }).end('not found');
  }
}).listen(port, host, () => {
  console.log(`AvatarPin demo: http://${host}:${port}  （绑定 ${host}:${port}）`);
});
