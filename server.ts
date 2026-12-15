import express from 'express';
import path from 'node:path';
import { Readable } from 'node:stream';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const DEFAULT_UA =
  'Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36';

function isBlockedHost(hostname: string): boolean {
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
  if (h.startsWith('fc') || h.startsWith('fd') || h.startsWith('fe80:')) return true;
  return false;
}

function parsePipeTarget(rawInput: string): { targetUrl: string; headers: Record<string, string> } {
  const trimmed = rawInput.trim();
  const pipeIdx = trimmed.indexOf('|');
  const targetUrl = pipeIdx >= 0 ? trimmed.slice(0, pipeIdx).trim() : trimmed;
  const headerPart = pipeIdx >= 0 ? trimmed.slice(pipeIdx + 1).trim() : '';

  const headers: Record<string, string> = {
    'User-Agent': DEFAULT_UA,
    Accept: '*/*',
  };

  if (headerPart) {
    for (const pair of headerPart.split('&')) {
      const eq = pair.indexOf('=');
      if (eq <= 0) continue;
      let key = pair.slice(0, eq).trim();
      let val = pair.slice(eq + 1).trim();
      try { key = decodeURIComponent(key); } catch {}
      try { val = decodeURIComponent(val); } catch {}
      if (!key || !val) continue;
      if (key.toLowerCase() === 'user-agent') headers['User-Agent'] = val;
      else if (key.toLowerCase() === 'referer' || key.toLowerCase() === 'referrer') headers['Referer'] = val;
      else if (key.toLowerCase() === 'origin') headers['Origin'] = val;
      else if (key.toLowerCase() === 'cookie') headers['Cookie'] = val;
      else headers[key] = val;
    }
  }

  return { targetUrl, headers };
}

function rewritePlaylist(content: string, baseUrl: string, pipeSuffix: string): string {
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

async function createApp() {
  const app = express();
  app.disable('x-powered-by');

  app.get('/api/health', (_req, res) => {
    res.json({ ok: true });
  });

  app.options(['/api/proxy', '/api/proxy/'], (_req, res) => {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Allow-Methods', 'GET, HEAD, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Range, Content-Type, Accept');
    res.status(204).end();
  });

  app.get(['/api/proxy', '/api/proxy/'], async (req, res) => {
    const rawUrl = typeof req.query.url === 'string' ? req.query.url : '';
    if (!rawUrl || rawUrl.length > 4096) {
      res.status(400).json({ error: 'Missing or invalid url parameter' });
      return;
    }

    const pipeIdx = rawUrl.indexOf('|');
    const pipeSuffix = pipeIdx >= 0 ? rawUrl.slice(pipeIdx) : '';
    const { targetUrl, headers } = parsePipeTarget(rawUrl);

    let parsed: URL;
    try {
      parsed = new URL(targetUrl);
    } catch {
      res.status(400).json({ error: 'Malformed target url' });
      return;
    }

    if ((parsed.protocol !== 'http:' && parsed.protocol !== 'https:') || isBlockedHost(parsed.hostname)) {
      res.status(403).json({ error: 'Target host or protocol not allowed' });
      return;
    }

    if (typeof req.headers.range === 'string' && req.headers.range) {
      headers['Range'] = req.headers.range;
    }

    const ac = new AbortController();
    const timeout = setTimeout(() => ac.abort(), 45_000);
    req.on('close', () => ac.abort());

    try {
      let upstream = await fetch(parsed.toString(), {
        method: 'GET',
        headers,
        redirect: 'follow',
        signal: ac.signal,
      });

      if (upstream.status === 403 || upstream.status === 404 || upstream.status === 406) {
        try { await upstream.body?.cancel(); } catch {}
        const altHeaders = { ...headers, 'User-Agent': 'VLC/3.0.20 LibVLC/3.0.20' };
        upstream = await fetch(parsed.toString(), {
          method: 'GET',
          headers: altHeaders,
          redirect: 'follow',
          signal: ac.signal,
        });
      }
      clearTimeout(timeout);

      const finalUrl = upstream.url || parsed.toString();
      const ct = (upstream.headers.get('content-type') || '').toLowerCase();
      const looksLikeM3u8 =
        ct.includes('mpegurl') ||
        ct.includes('x-mpegurl') ||
        /\.m3u8(\?|$)/i.test(finalUrl) ||
        /\.m3u8(\?|$)/i.test(parsed.pathname);

      res.setHeader('Access-Control-Allow-Origin', '*');
      res.setHeader('Access-Control-Expose-Headers', 'Content-Length, Content-Range, Content-Type, Accept-Ranges');
      res.setHeader('Cache-Control', 'no-store');

      if (!upstream.ok && upstream.status !== 206) {
        res.status(upstream.status).send(`Upstream error ${upstream.status}`);
        return;
      }

      if (looksLikeM3u8) {
        const text = await upstream.text();
        if (text.trimStart().startsWith('#EXTM3U')) {
          const rewritten = rewritePlaylist(text, finalUrl, pipeSuffix);
          res.status(200);
          res.setHeader('Content-Type', 'application/vnd.apple.mpegurl; charset=utf-8');
          res.send(rewritten);
          return;
        }
        res.status(upstream.status);
        res.setHeader('Content-Type', upstream.headers.get('content-type') || 'text/plain; charset=utf-8');
        res.send(text);
        return;
      }

      res.status(upstream.status);
      const forwardHeaders = ['content-type', 'content-length', 'content-range', 'accept-ranges'];
      for (const h of forwardHeaders) {
        const v = upstream.headers.get(h);
        if (v) res.setHeader(h, v);
      }
      if (!upstream.headers.get('content-type')) {
        if (/\.ts(\?|$)/i.test(finalUrl)) res.setHeader('Content-Type', 'video/mp2t');
        else if (/\.mp4(\?|$)/i.test(finalUrl)) res.setHeader('Content-Type', 'video/mp4');
      }

      if (!upstream.body) {
        res.end();
        return;
      }

      const nodeStream = Readable.fromWeb(upstream.body as Parameters<typeof Readable.fromWeb>[0]);
      nodeStream.on('error', () => {
        if (!res.headersSent) res.status(502);
        res.end();
      });
      res.on('close', () => {
        try { nodeStream.destroy(); } catch {}
      });
      nodeStream.pipe(res);
    } catch (err) {
      clearTimeout(timeout);
      if (!res.headersSent) {
        res.status(502).json({ error: err instanceof Error ? err.message : 'Proxy request failed' });
      }
    }
  });

  if (process.env.NODE_ENV === 'production') {
    const distDir = path.join(__dirname, 'dist');
    app.use(express.static(distDir));
    app.get('/{*splat}', (_req, res) => {
      res.sendFile(path.join(distDir, 'index.html'));
    });
  } else {
    const { createServer: createViteServer } = await import('vite');
    const vite = await createViteServer({
      server: { middlewareMode: true },
      appType: 'spa',
    });
    app.use(vite.middlewares);
  }

  return app;
}

const port = Number(process.env.PORT || 3000);
createApp().then((app) => {
  app.listen(port, '0.0.0.0', () => {
    console.log(`Server listening on http://0.0.0.0:${port}`);
  });
});
