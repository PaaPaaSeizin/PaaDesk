// PaaDesk YouTube連携 content script
(() => {
  if (window.__paadeskContent) return; window.__paadeskContent = true;
  const isMusic = location.hostname === 'music.youtube.com';
  const $ = (s, r=document) => r.querySelector(s);
  const $$ = (s, r=document) => [...r.querySelectorAll(s)];
  const text = el => (el && el.textContent || '').trim().replace(/\s+/g, ' ');

  function video() { return $('video'); }
  function meta() {
    const md = navigator.mediaSession && navigator.mediaSession.metadata;
    return md ? { title: md.title || '', artist: md.artist || '', album: md.album || '',
      artwork: (md.artwork && md.artwork.length) ? md.artwork[md.artwork.length - 1].src : '' } : {};
  }
  function pressed(el) {
    if (!el) return false;
    return el.getAttribute('aria-pressed') === 'true' ||
      el.classList.contains('active') || el.hasAttribute('active') ||
      el.getAttribute('aria-label')?.includes('オフにする') ||
      el.getAttribute('title')?.includes('オフにする');
  }
  function shuffleBtn() {
    return isMusic ? $('.shuffle, #shuffle, ytmusic-player-bar .shuffle')
      : $('ytd-playlist-panel-renderer #shuffle, .ytp-shuffle-button');
  }
  function repeatBtn() {
    return isMusic ? $('.repeat, #repeat, ytmusic-player-bar .repeat')
      : $('ytd-playlist-panel-renderer #loop, .ytp-loop-button');
  }
  function repeatState() {
    const v = video();
    if (v && v.loop) return 'One';
    const b = repeatBtn();
    if (!b) return 'None';
    const label = (b.getAttribute('aria-label') || '') + (b.getAttribute('title') || '');
    if (/1曲|one|single/i.test(label) && pressed(b)) return 'One';
    // YTM: repeatMode属性 / アイコン状態
    const mode = b.getAttribute('repeat-mode') || b.dataset.repeatMode || '';
    if (mode === 'ONE') return 'One';
    if (mode === 'ALL') return 'All';
    return pressed(b) ? 'All' : 'None';
  }
  // page.js (MAIN world) から受け取る追加情報
  let extras = { videoId: '', artistBrowseId: '', albumBrowseId: '', playlistId: '', queue: [] };
  const pendingLists = new Map(); // requestId -> timeout
  function toPage(type, requestId, payload) {
    try {
      window.postMessage({ source: 'paadesk-content', type, requestId, payload },
        location.origin);
    } catch (_) {}
  }
  window.addEventListener('message', ev => {
    if (ev.source !== window || !ev.data || ev.data.source !== 'paadesk-page') return;
    if (ev.data.type === 'extras' && ev.data.data) {
      const before = extras.videoId;
      extras = Object.assign({}, extras, ev.data.data);
      if (extras.videoId !== before) setTimeout(() => send(true), 100);
    } else if (ev.data.type === 'listResult' && ev.data.data) {
      const data = ev.data.data;
      if (pendingLists.has(data.requestId)) {
        clearTimeout(pendingLists.get(data.requestId));
        pendingLists.delete(data.requestId);
      }
      try { chrome.runtime.sendMessage({ type: 'paadesk-yt-list', data }); } catch (_) {}
      setTimeout(() => send(true), 600);
    }
  });

  function queue() {
    if (!isMusic) return { items: [], index: -1 };
    // page.js 経由（store/data）のキューを優先。videoId・サムネイル付き
    if (Array.isArray(extras.queue) && extras.queue.length) {
      const items = extras.queue.slice(0, 200).map((q, i) => ({
        index: i,
        videoId: q.videoId || '',
        title: q.title || '',
        artist: q.artist || '',
        album: q.album || '',
        duration: q.duration || '',
        artworkUrl: q.artworkUrl || '',
        playlistId: q.playlistId || '',
        current: !!q.current,
      })).filter(x => x.title);
      if (items.length) return { items, index: items.findIndex(x => x.current) };
    }
    const els = $$('ytmusic-player-queue-item');
    const items = els.slice(0, 200).map((el, i) => ({
      index: i,
      videoId: '',
      title: text($('.song-title, .title', el)),
      artist: text($('.byline, .artist', el)),
      album: '',
      duration: text($('.duration', el)),
      artworkUrl: ($('img', el) && $('img', el).src) || '',
      playlistId: '',
      current: el.hasAttribute('selected') || el.classList.contains('selected') ||
        el.getAttribute('aria-selected') === 'true',
    })).filter(x => x.title);
    return { items, index: items.findIndex(x => x.current) };
  }
  function state() {
    const v = video(); const m = meta();
    if (!v || (!m.title && !document.title)) return null;
    const q = queue();
    const title = m.title || text(isMusic ? $('ytmusic-player-bar .title') : $('h1.ytd-watch-metadata, h1.title')) || document.title.replace(/ - YouTube.*$/, '');
    const artist = m.artist || text(isMusic ? $('ytmusic-player-bar .byline') : $('#channel-name a, ytd-channel-name a'));
    let artwork = m.artwork || '';
    if (!artwork) {
      const id = new URLSearchParams(location.search).get('v');
      if (id) artwork = `https://i.ytimg.com/vi/${id}/hqdefault.jpg`;
    }
    return {
      available: true, source: 'youtube', isYouTubeMusic: isMusic,
      app: isMusic ? 'YouTube Music' : 'YouTube',
      title, artist, album: m.album || '',
      artworkUrl: artwork,
      playing: !v.paused && !v.ended,
      status: v.paused ? 'Paused' : 'Playing',
      positionSec: isFinite(v.currentTime) ? Math.round(v.currentTime * 10) / 10 : -1,
      durationSec: isFinite(v.duration) ? Math.round(v.duration * 10) / 10 : -1,
      shuffle: pressed(shuffleBtn()), repeat: repeatState(),
      queue: q.items, queueIndex: q.index,
      videoId: extras.videoId || new URLSearchParams(location.search).get('v') || '',
      artistBrowseId: extras.artistBrowseId || '',
      albumBrowseId: extras.albumBrowseId || '',
      playlistId: extras.playlistId || '',
      url: location.href,
    };
  }
  let lastSent = '';
  function send(force) {
    const s = state(); if (!s) return;
    const sig = JSON.stringify([s.title, s.artist, s.playing, s.shuffle, s.repeat,
      s.videoId, s.artistBrowseId, s.albumBrowseId,
      s.queueIndex, s.queue.length,
      s.queue.map(q => q.videoId).join(','),
      Math.floor(s.positionSec / 5)]);
    if (!force && sig === lastSent) return;
    lastSent = sig;
    try { chrome.runtime.sendMessage({ type: 'paadesk-yt-state', state: s }); } catch (_) {}
  }
  setInterval(() => send(false), 1000);
  document.addEventListener('play', () => send(true), true);
  document.addEventListener('pause', () => send(true), true);
  document.addEventListener('seeked', () => send(true), true);
  send(true);

  function click(el) { if (el) { el.click(); return true; } return false; }
  chrome.runtime.onMessage.addListener((msg) => {
    if (!msg) return;
    if (msg.type === 'paadesk-yt-state-request') {
      // 裏タブでも background から起こされて状態を送る
      toPage('getExtras');
      send(true);
      return;
    }
    if (msg.type !== 'paadesk-yt-command') return;
    const v = video(); const a = msg.action; const val = msg.value;
    if (a === 'listRequest' || a === 'playItem') {
      const payload = (val && typeof val === 'object') ? val : {};
      const requestId = payload.requestId ||
        `${a}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
      toPage(a, requestId, payload);
      if (a === 'listRequest') {
        // page.js が応答しない場合でもスマホ側を待たせ続けない
        pendingLists.set(requestId, setTimeout(() => {
          pendingLists.delete(requestId);
          try {
            chrome.runtime.sendMessage({ type: 'paadesk-yt-list', data: {
              requestId, ok: false, kind: payload.kind || '', title: '',
              items: [], error: 'リスト取得がタイムアウトしました',
            } });
          } catch (_) {}
        }, 12000));
      }
      setTimeout(() => send(true), 800);
      return;
    }
    if (a === 'playpause' && v) v.paused ? v.play() : v.pause();
    else if (a === 'next') click(isMusic ? $('.next-button') : $('.ytp-next-button'));
    else if (a === 'prev') click(isMusic ? $('.previous-button') : $('.ytp-prev-button'));
    else if (a === 'seekTo' && v) v.currentTime = Number(val) || 0;
    else if (a === 'seekBy' && v) v.currentTime = Math.max(0, v.currentTime + (Number(val) || 0));
    else if (a === 'shuffle') click(shuffleBtn());
    else if (a === 'repeat') click(repeatBtn());
    else if (a === 'volumeSet' && v) v.volume = Math.max(0, Math.min(1, (Number(val) || 0) / 100));
    else if (a === 'queueSelect' && isMusic) {
      const idx = Number(val && typeof val === 'object' ? val.index : val);
      const els = $$('ytmusic-player-queue-item');
      const el = els[idx];
      if (el) {
        click($('ytmusic-play-button-renderer, .play-button, button', el) || el);
      } else if (extras.queue && extras.queue[idx] && extras.queue[idx].videoId) {
        // キューパネルが描画されていない（裏タブ等）場合は直接再生
        const q = extras.queue[idx];
        toPage('playItem', `queue-${Date.now()}`, {
          videoId: q.videoId, playlistId: q.playlistId || extras.playlistId || '',
          index: idx,
        });
      }
    }
    setTimeout(() => send(true), 400);
    setTimeout(() => send(true), 1200);
  });
})();
