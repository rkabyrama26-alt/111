(function () {
  const HLS_CDNS = [
    'https://cdn.jsdelivr.net/npm/hls.js@1.5.13/dist/hls.min.js',
    'https://unpkg.com/hls.js@1.5.13/dist/hls.min.js',
  ];
  const MPEGTS_CDNS = [
    'https://cdn.jsdelivr.net/npm/mpegts.js@1.7.3/dist/mpegts.min.js',
    'https://unpkg.com/mpegts.js@1.7.3/dist/mpegts.min.js',
  ];

  let libsPromise = null;
  let preferredEngine = (function () {
    try { return localStorage.getItem('app_player_engine') || 'auto'; } catch (e) { return 'auto'; }
  })();

  function loadScript(src) {
    return new Promise((resolve) => {
      const existing = document.querySelector('script[src="' + src + '"]');
      if (existing) {
        if (existing.dataset.loaded === '1') {
          resolve(true);
          return;
        }
        existing.addEventListener('load', () => resolve(true), { once: true });
        existing.addEventListener('error', () => resolve(false), { once: true });
        return;
      }
      const s = document.createElement('script');
      s.src = src;
      s.async = true;
      s.onload = () => {
        s.dataset.loaded = '1';
        resolve(true);
      };
      s.onerror = () => resolve(false);
      document.head.appendChild(s);
    });
  }

  async function loadFirstWorking(urls, isReady) {
    if (isReady()) return true;
    for (let i = 0; i < urls.length; i++) {
      const ok = await loadScript(urls[i]);
      if (ok && isReady()) return true;
    }
    return isReady();
  }

  function ensurePreviewLibs() {
    if (!libsPromise) {
      libsPromise = Promise.all([
        loadFirstWorking(HLS_CDNS, () => typeof window.Hls === 'function'),
        loadFirstWorking(MPEGTS_CDNS, () => typeof window.mpegts === 'object'),
      ]);
    }
    return libsPromise;
  }

  function stripPipe(rawUrl) {
    return String(rawUrl || '').trim();
  }

  function detectKind(rawUrl) {
    const base = stripPipe(rawUrl).split('|')[0].split('#')[0].trim();
    const path = base.split('?')[0].toLowerCase();
    const query = (base.split('?')[1] || '').toLowerCase();
    if (path.endsWith('.m3u8') || path.endsWith('.m3u') || path.includes('/hls/') || query.includes('m3u8')) {
      return 'hls';
    }
    if (path.endsWith('.ts') || path.endsWith('.m2ts') || path.endsWith('.flv') || query.includes('output=ts')) {
      return 'ts';
    }
    return 'native';
  }

  function toProxyUrl(rawUrl, bypassProxy) {
    const trimmed = stripPipe(rawUrl);
    if (!trimmed) return '';
    if (trimmed.startsWith('/api/proxy?')) return trimmed;
    const basePart = trimmed.split('|')[0].trim();
    if (!bypassProxy && window.__hasBackendProxy === true) {
      if (/^http:\/\//i.test(basePart) || /^https?:\/\/305bo\.xgek\.codes/i.test(basePart)) {
        return '/api/proxy?url=' + encodeURIComponent(trimmed);
      }
    }
    return basePart;
  }

  function alternateXtreamUrl(rawUrl) {
    const trimmed = stripPipe(rawUrl);
    const pipeIdx = trimmed.indexOf('|');
    const base = pipeIdx >= 0 ? trimmed.slice(0, pipeIdx) : trimmed;
    const suffix = pipeIdx >= 0 ? trimmed.slice(pipeIdx) : '';
    const qIdx = base.indexOf('?');
    const path = qIdx >= 0 ? base.slice(0, qIdx) : base;
    const query = qIdx >= 0 ? base.slice(qIdx) : '';
    const lower = path.toLowerCase();
    if (lower.endsWith('.m3u8')) return path.slice(0, -5) + '.ts' + query + suffix;
    if (lower.endsWith('.ts') && lower.includes('/live/')) return path.slice(0, -3) + '.m3u8' + query + suffix;
    return null;
  }

  function attachStream(hostNode, url, opts) {
    opts = opts || {};
    const live = !!opts.live;
    const hostEl = hostNode && hostNode.parentElement ? hostNode.parentElement : hostNode;

    if (hostEl && hostEl.classList) {
      hostEl.classList.remove('native-active-mode');
      hostEl.classList.remove('native-fallback-mode');
    }

    const video = document.createElement('video');
    video.setAttribute('playsinline', '');
    video.setAttribute('webkit-playsinline', '');
    video.setAttribute('x5-playsinline', '');
    video.preload = 'auto';
    video.controls = false;
    video.muted = !!opts.muted;
    video.style.width = '100%';
    video.style.height = '100%';
    video.style.display = 'block';
    video.style.background = '#000';
    video.style.objectFit = 'contain';

    if (hostNode) {
      hostNode.innerHTML = '';
      hostNode.appendChild(video);
    }

    let destroyed = false;
    let hlsInstance = null;
    let tsInstance = null;
    let currentUrl = stripPipe(url);
    let currentLevel = -1;
    let currentVolume = 1;
    let currentStretched = false;
    let triedDirect = false;
    let triedAlt = false;
    let triedNativeFallback = false;
    let sessionSeq = 0;

    function cleanupEngines() {
      if (hlsInstance) {
        try { hlsInstance.destroy(); } catch (e) {}
        hlsInstance = null;
      }
      if (tsInstance) {
        try { tsInstance.pause(); tsInstance.unload(); tsInstance.detachMediaElement(); tsInstance.destroy(); } catch (e) {}
        tsInstance = null;
      }
      try {
        video.pause();
        video.removeAttribute('src');
        video.load();
      } catch (e) {}
    }

    function notifyReady() {
      if (!destroyed && opts.onReady) opts.onReady();
    }

    function notifyError() {
      if (!destroyed && opts.onError) opts.onError();
    }

    function tryNextFallback(targetUrl) {
      if (!triedDirect && window.__hasBackendProxy === true) {
        triedDirect = true;
        startPlayback(targetUrl, true, undefined, true);
        return true;
      }
      const alt = alternateXtreamUrl(targetUrl);
      if (!triedAlt && alt) {
        triedAlt = true;
        startPlayback(alt, true);
        return true;
      }
      if (!triedNativeFallback && video.canPlayType('application/vnd.apple.mpegurl')) {
        triedNativeFallback = true;
        startPlayback(targetUrl, true, 'native');
        return true;
      }
      return false;
    }

    video.addEventListener('playing', notifyReady);
    video.addEventListener('canplay', notifyReady);
    video.addEventListener('error', () => {
      if (destroyed) return;
      if (!tryNextFallback(currentUrl)) {
        notifyError();
      }
    });

    async function startPlayback(targetUrl, isRetryAlt, forceMode, bypassProxy) {
      const seq = ++sessionSeq;
      currentUrl = stripPipe(targetUrl);
      if (!isRetryAlt) {
        triedDirect = false;
        triedAlt = false;
        triedNativeFallback = false;
      }
      currentLevel = -1;
      cleanupEngines();

      if (typeof window.__ensureBackendProxy === 'function') {
        try { await window.__ensureBackendProxy(); } catch (e) {}
      }
      await ensurePreviewLibs();
      if (destroyed || seq !== sessionSeq) return;

      const kind = forceMode || (preferredEngine === 'exoplayer' ? 'hls-or-native' : detectKind(currentUrl));
      const proxied = toProxyUrl(currentUrl, bypassProxy);

      if (kind !== 'native' && (kind === 'hls' || kind === 'hls-or-native') && detectKind(currentUrl) !== 'ts') {
        if (typeof window.Hls === 'function' && window.Hls.isSupported()) {
          const hls = new window.Hls({
            enableWorker: true,
            lowLatencyMode: live,
            backBufferLength: live ? 12 : 30,
            maxBufferLength: live ? 15 : 30,
            maxMaxBufferLength: live ? 30 : 60,
            manifestLoadingTimeOut: 15000,
            levelLoadingTimeOut: 15000,
            fragLoadingTimeOut: 15000,
            manifestLoadingMaxRetry: 1,
            levelLoadingMaxRetry: 1,
            fragLoadingMaxRetry: 2,
          });
          hlsInstance = hls;
          hls.loadSource(proxied);
          hls.attachMedia(video);
          hls.on(window.Hls.Events.MANIFEST_PARSED, () => {
            if (destroyed || seq !== sessionSeq) return;
            video.play().catch(() => {
              video.muted = true;
              video.play().catch(() => {});
            });
          });
          let recoveredMedia = false;
          hls.on(window.Hls.Events.ERROR, (_ev, data) => {
            if (destroyed || seq !== sessionSeq || !data || !data.fatal) return;
            if (data.type === window.Hls.ErrorTypes.MEDIA_ERROR && !recoveredMedia) {
              recoveredMedia = true;
              hls.recoverMediaError();
              return;
            }
            if (!tryNextFallback(currentUrl)) {
              notifyError();
            }
          });
          return;
        }
        if (video.canPlayType('application/vnd.apple.mpegurl')) {
          video.src = proxied;
          video.play().catch(() => {
            video.muted = true;
            video.play().catch(() => {});
          });
          return;
        }
      }

      if (kind === 'ts' && typeof window.mpegts === 'object' && window.mpegts.isSupported()) {
        const player = window.mpegts.createPlayer(
          { type: 'mpegts', isLive: live, url: proxied },
          { enableWorker: true, liveBufferLatencyChasing: live, lazyLoad: false }
        );
        tsInstance = player;
        player.attachMediaElement(video);
        player.load();
        player.on(window.mpegts.Events.ERROR, () => {
          if (destroyed || seq !== sessionSeq) return;
          if (!tryNextFallback(currentUrl)) {
            notifyError();
          }
        });
        video.play().catch(() => {
          video.muted = true;
          video.play().catch(() => {});
        });
        return;
      }

      video.src = proxied;
      video.play().catch(() => {
        video.muted = true;
        video.play().catch(() => {});
      });
    }

    startPlayback(url, false);

    return {
      destroy: () => {
        destroyed = true;
        cleanupEngines();
        if (hostNode) hostNode.innerHTML = '';
      },
      levels: () => {
        if (!hlsInstance || !Array.isArray(hlsInstance.levels)) return [];
        return hlsInstance.levels.map((lv) => ({ height: lv.height || 0, bitrate: lv.bitrate || 0 }));
      },
      setLevel: (i) => {
        currentLevel = i;
        if (hlsInstance) hlsInstance.currentLevel = i;
      },
      getLevel: () => currentLevel,
      pause: () => { try { video.pause(); } catch (e) {} },
      resume: () => { video.play().catch(() => {}); },
      isPaused: () => video.paused,
      setMuted: (muted) => { video.muted = !!muted; },
      isMuted: () => video.muted || video.volume === 0,
      setVolume: (vol) => {
        const v = Math.max(0, Math.min(1, Number(vol) || 0));
        currentVolume = v;
        video.volume = v;
        video.muted = v === 0;
      },
      getVolume: () => currentVolume,
      seekBy: (deltaMs) => {
        if (live || !isFinite(video.duration)) return;
        video.currentTime = Math.max(0, Math.min(video.duration, video.currentTime + deltaMs / 1000));
      },
      seekToRatio: (ratio) => {
        if (live || !isFinite(video.duration)) return;
        const r = Math.max(0, Math.min(1, Number(ratio) || 0));
        video.currentTime = r * video.duration;
      },
      getCurrentTime: () => (isFinite(video.currentTime) ? video.currentTime : 0),
      getDuration: () => (isFinite(video.duration) ? video.duration : 0),
      getBufferedEnd: () => {
        try {
          if (video.buffered && video.buffered.length > 0) {
            return video.buffered.end(video.buffered.length - 1);
          }
        } catch (e) {}
        return 0;
      },
      toggleStretch: (stretched) => {
        currentStretched = !!stretched;
        video.style.objectFit = currentStretched ? 'fill' : 'contain';
      },
      openFullscreen: () => false,
      retry: () => {
        startPlayback(currentUrl, false);
      },
      switch: (newUrl, newOpts) => {
        if (destroyed) return;
        newOpts = newOpts || {};
        if (newOpts.onReady) opts.onReady = newOpts.onReady;
        if (newOpts.onError) opts.onError = newOpts.onError;
        if (newOpts.muted !== undefined) video.muted = !!newOpts.muted;
        startPlayback(newUrl, false);
      },
    };
  }

  window.__WebPreviewPlayer = {
    attachStream: attachStream,
    setEngine: function (mode) { preferredEngine = mode || 'auto'; },
    getEngine: function () { return preferredEngine; },
  };
})();
