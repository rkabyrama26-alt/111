import tailwindcss from '@tailwindcss/vite';
import react from '@vitejs/plugin-react';
import type {IncomingMessage, ServerResponse} from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import {Readable} from 'node:stream';
import {defineConfig, type ViteDevServer} from 'vite';

const PROXY_DEFAULT_UA =
  'Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36';

function isBlockedProxyHost(hostname: string): boolean {
  const h = hostname.trim().toLowerCase().replace(/^\[|\]$/g, '');
  if (!h || h === 'localhost' || h === '::1' || h.endsWith('.local')) return true;
  if (h.startsWith('127.') || h.startsWith('10.') || h.startsWith('192.168.') || h.startsWith('169.254.')) {
    return true;
  }
  const m172 = /^172\.(\d+)\./.exec(h);
  if (m172) {
    const oct2 = Number(m172[1]);
    if (oct2 >= 16 && oct2 <= 31) return true;
  }
  return h.startsWith('fc') || h.startsWith('fd') || h.startsWith('fe80:');
}

function parseProxyPipeTarget(rawInput: string): {targetUrl: string; headers: Record<string, string>} {
  const trimmed = rawInput.trim();
  const pipeIdx = trimmed.indexOf('|');
  const targetUrl = pipeIdx >= 0 ? trimmed.slice(0, pipeIdx).trim() : trimmed;
  const headerPart = pipeIdx >= 0 ? trimmed.slice(pipeIdx + 1).trim() : '';
  const headers: Record<string, string> = {'User-Agent': PROXY_DEFAULT_UA, Accept: '*/*'};
  if (headerPart) {
    for (const pair of headerPart.split('&')) {
      const eq = pair.indexOf('=');
      if (eq <= 0) continue;
      let key = pair.slice(0, eq).trim();
      let val = pair.slice(eq + 1).trim();
      try { key = decodeURIComponent(key); } catch {}
      try { val = decodeURIComponent(val); } catch {}
      if (!key || !val) continue;
      const lower = key.toLowerCase();
      if (lower === 'user-agent') headers['User-Agent'] = val;
      else if (lower === 'referer' || lower === 'referrer') headers['Referer'] = val;
      else if (lower === 'origin') headers['Origin'] = val;
      else if (lower === 'cookie') headers['Cookie'] = val;
      else headers[key] = val;
    }
  }
  return {targetUrl, headers};
}

function rewriteProxyPlaylist(content: string, baseUrl: string, pipeSuffix: string): string {
  const toProxy = (rawRef: string) => {
    const ref = rawRef.trim();
    if (!ref || ref.startsWith('data:') || ref.startsWith('/api/proxy?')) return ref;
    try {
      const abs = new URL(ref, baseUrl).toString();
      return `/api/proxy?url=${encodeURIComponent(abs + pipeSuffix)}`;
    } catch {
      return ref;
    }
  };
  return content
    .split(/\r?\n/)
    .map((line) => {
      const trimmed = line.trim();
      if (!trimmed) return line;
      if (trimmed.startsWith('#')) {
        return line.replace(/URI="([^"]+)"/g, (_, uri) => `URI="${toProxy(uri)}"`);
      }
      return toProxy(trimmed);
    })
    .join('\n');
}

function attachApiProxyMiddleware(middlewares: ViteDevServer['middlewares']): void {
  middlewares.use(async (req: IncomingMessage, res: ServerResponse, next: () => void) => {
    const reqUrl = req.url || '';
    if (!reqUrl.startsWith('/api/proxy?') && reqUrl !== '/api/proxy' && !reqUrl.startsWith('/api/proxy/?') && reqUrl !== '/api/proxy/') {
      next();
      return;
    }
    if (req.method === 'OPTIONS') {
      res.statusCode = 204;
      res.setHeader('Access-Control-Allow-Origin', '*');
      res.setHeader('Access-Control-Allow-Methods', 'GET, HEAD, OPTIONS');
      res.setHeader('Access-Control-Allow-Headers', 'Range, Content-Type, Accept');
      res.end();
      return;
    }
    const parsedReq = new URL(reqUrl, 'http://localhost');
    const rawUrl = parsedReq.searchParams.get('url') || '';
    if (!rawUrl || rawUrl.length > 4096) {
      res.statusCode = 400;
      res.setHeader('Content-Type', 'application/json');
      res.end(JSON.stringify({error: 'Missing or invalid url parameter'}));
      return;
    }
    const pipeIdx = rawUrl.indexOf('|');
    const pipeSuffix = pipeIdx >= 0 ? rawUrl.slice(pipeIdx) : '';
    const {targetUrl, headers} = parseProxyPipeTarget(rawUrl);
    let targetParsed: URL;
    try {
      targetParsed = new URL(targetUrl);
    } catch {
      res.statusCode = 400;
      res.setHeader('Content-Type', 'application/json');
      res.end(JSON.stringify({error: 'Malformed target url'}));
      return;
    }
    if ((targetParsed.protocol !== 'http:' && targetParsed.protocol !== 'https:') || isBlockedProxyHost(targetParsed.hostname)) {
      res.statusCode = 403;
      res.setHeader('Content-Type', 'application/json');
      res.end(JSON.stringify({error: 'Target host or protocol not allowed'}));
      return;
    }
    if (typeof req.headers.range === 'string' && req.headers.range) {
      headers['Range'] = req.headers.range;
    }
    const ac = new AbortController();
    const timer = setTimeout(() => ac.abort(), 45_000);
    req.on('close', () => ac.abort());
    try {
      let upstream = await fetch(targetParsed.toString(), {method: 'GET', headers, redirect: 'follow', signal: ac.signal});
      if (upstream.status === 403 || upstream.status === 404 || upstream.status === 406) {
        try { await upstream.body?.cancel(); } catch {}
        upstream = await fetch(targetParsed.toString(), {
          method: 'GET',
          headers: {...headers, 'User-Agent': 'VLC/3.0.20 LibVLC/3.0.20'},
          redirect: 'follow',
          signal: ac.signal,
        });
      }
      clearTimeout(timer);
      const finalUrl = upstream.url || targetParsed.toString();
      const ct = (upstream.headers.get('content-type') || '').toLowerCase();
      const looksLikeM3u8 = ct.includes('mpegurl') || ct.includes('x-mpegurl') || /\.m3u8(\?|$)/i.test(finalUrl) || /\.m3u8(\?|$)/i.test(targetParsed.pathname);
      res.setHeader('Access-Control-Allow-Origin', '*');
      res.setHeader('Access-Control-Expose-Headers', 'Content-Length, Content-Range, Content-Type, Accept-Ranges');
      res.setHeader('Cache-Control', 'no-store');
      if (!upstream.ok && upstream.status !== 206) {
        res.statusCode = upstream.status;
        res.end(`Upstream error ${upstream.status}`);
        return;
      }
      if (looksLikeM3u8) {
        const text = await upstream.text();
        res.statusCode = text.trimStart().startsWith('#EXTM3U') ? 200 : upstream.status;
        res.setHeader(
          'Content-Type',
          text.trimStart().startsWith('#EXTM3U')
            ? 'application/vnd.apple.mpegurl; charset=utf-8'
            : (upstream.headers.get('content-type') || 'text/plain; charset=utf-8'),
        );
        res.end(text.trimStart().startsWith('#EXTM3U') ? rewriteProxyPlaylist(text, finalUrl, pipeSuffix) : text);
        return;
      }
      res.statusCode = upstream.status;
      for (const h of ['content-type', 'content-length', 'content-range', 'accept-ranges']) {
        const v = upstream.headers.get(h);
        if (v) res.setHeader(h, v);
      }
      if (!upstream.body) {
        res.end();
        return;
      }
      const nodeStream = Readable.fromWeb(upstream.body as Parameters<typeof Readable.fromWeb>[0]);
      nodeStream.on('error', () => {
        if (!res.headersSent) res.statusCode = 502;
        res.end();
      });
      res.on('close', () => {
        try { nodeStream.destroy(); } catch {}
      });
      nodeStream.pipe(res);
    } catch (err) {
      clearTimeout(timer);
      if (!res.headersSent) {
        res.statusCode = 502;
        res.setHeader('Content-Type', 'application/json');
        res.end(JSON.stringify({error: err instanceof Error ? err.message : 'Proxy request failed'}));
      }
    }
  });
}

export default defineConfig(() => {
  return {
    base: './',
    plugins: [
      react(),
      tailwindcss(),
      {
        name: 'api-proxy-middleware',
        configureServer(server) {
          attachApiProxyMiddleware(server.middlewares);
        },
        configurePreviewServer(server) {
          attachApiProxyMiddleware(server.middlewares);
        },
      },
      // Copies src/assets into dist/ so root-relative URLs like
      // "/src/assets/images/..." (e.g. generate_image output) still resolve
      // in production builds. Do not remove.
      {
        name: 'copy-unbundled-src-assets',
        apply: 'build',
        closeBundle(error?: Error): void {
          if (error) {
            return;
          }
          const distDir = path.resolve(__dirname, 'dist');
          const srcAssets = path.resolve(__dirname, 'src/assets');
          const distAssets = path.resolve(distDir, 'src/assets');
          if (fs.existsSync(distDir) && fs.existsSync(srcAssets)) {
            fs.cpSync(srcAssets, distAssets, {recursive: true, force: true});
          }
        },
      },
    ],
    resolve: {
      alias: {
        '@': path.resolve(__dirname, '.'),
      },
    },
    server: {
      host: '0.0.0.0',
      port: 3000,
      allowedHosts: true as const,
      // HMR is disabled in AI Studio via DISABLE_HMR env var.
      // Do not modify—file watching is disabled to prevent flickering during agent edits.
      hmr: process.env.DISABLE_HMR !== 'true',
      // Disable file watching when DISABLE_HMR is true to save CPU during agent edits.
      watch: process.env.DISABLE_HMR === 'true' ? null : {},
    },
  };
});
