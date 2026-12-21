// PaaDesk YouTube連携 page script (MAIN world)
// ytcfg / ytmusic-app / InnerTube API にアクセスして、
// 現在曲ID・キュー詳細・各種リスト取得・リロードなし再生を担当する。
// isolated world の content.js とは window.postMessage で橋渡しする。
(() => {
  if (window.__paadeskPage) return; window.__paadeskPage = true;
  'use strict';

  // ---------- 汎用ユーティリティ（Node単体テストでも使う） ----------
  function runsText(runs) {
    if (!Array.isArray(runs)) return '';
    return runs.map(r => (r && r.text) || '').join('').trim();
  }
  function textOf(obj) {
    if (!obj) return '';
    if (typeof obj === 'string') return obj.trim();
    if (obj.simpleText) return String(obj.simpleText).trim();
    if (Array.isArray(obj.runs)) return runsText(obj.runs);
    return '';
  }
  // サムネイル配列から最大のものを選び、サイズ指定を適度な大きさに書き換える
  function pickThumb(thumbnails, size) {
    if (!Array.isArray(thumbnails) || !thumbnails.length) return '';
    let best = null;
    for (const t of thumbnails) {
      if (!t || !t.url) continue;
      const area = (t.width || 0) * (t.height || 0);
      if (!best || area > best.area) best = { url: t.url, area };
    }
    if (!best) return '';
    let url = best.url;
    const s = size || 226;
    // googleusercontent系: =w120-h120-l90-rj → =w226-h226-l90-rj
    url = url.replace(/=w\d+-h\d+/, `=w${s}-h${s}`);
    // ytimg系: /hqdefault.jpg 等はそのまま（videoIdサムネは十分な大きさ）
    if (url.startsWith('//')) url = 'https:' + url;
    return url;
  }
  function thumbOf(renderer) {
    if (!renderer || typeof renderer !== 'object') return '';
    const cands = [
      renderer.thumbnail && renderer.thumbnail.musicThumbnailRenderer &&
        renderer.thumbnail.musicThumbnailRenderer.thumbnail &&
        renderer.thumbnail.musicThumbnailRenderer.thumbnail.thumbnails,
      renderer.thumbnailRenderer && renderer.thumbnailRenderer.musicThumbnailRenderer &&
        renderer.thumbnailRenderer.musicThumbnailRenderer.thumbnail &&
        renderer.thumbnailRenderer.musicThumbnailRenderer.thumbnail.thumbnails,
      renderer.thumbnail && renderer.thumbnail.thumbnails,
      renderer.thumbnailRenderer && renderer.thumbnailRenderer.thumbnail &&
        renderer.thumbnailRenderer.thumbnail.thumbnails,
      renderer.thumbnails,
    ];
    for (const c of cands) {
      const u = pickThumb(c);
      if (u) return u;
    }
    return '';
  }
  function browseIdOf(endpoint) {
    return (endpoint && endpoint.browseEndpoint && endpoint.browseEndpoint.browseId) || '';
  }
  function pageTypeOf(endpoint) {
    try {
      return endpoint.browseEndpoint.browseEndpointContextSupportedConfigs
        .browseEndpointContextMusicConfig.pageType || '';
    } catch (_) { return ''; }
  }
  function kindOf(browseId, pageType, videoId, subtitleHead) {
    if (pageType === 'MUSIC_PAGE_TYPE_ALBUM') return 'album';
    if (pageType === 'MUSIC_PAGE_TYPE_ARTIST' || pageType === 'MUSIC_PAGE_TYPE_USER_CHANNEL') return 'artist';
    if (pageType === 'MUSIC_PAGE_TYPE_PLAYLIST' || pageType === 'MUSIC_PAGE_TYPE_AUDIOBOOK') return 'playlist';
    if (/^MPREb/.test(browseId)) return 'album';
    if (/^UC/.test(browseId)) return 'artist';
    if (/^VL/.test(browseId)) return 'playlist';
    if (videoId) return 'song';
    const head = (subtitleHead || '').toLowerCase();
    if (/アルバム|album|シングル|single|ep/.test(head)) return 'album';
    if (/アーティスト|artist/.test(head)) return 'artist';
    if (/再生リスト|プレイリスト|playlist/.test(head)) return 'playlist';
    if (/曲|song|動画|video/.test(head)) return 'song';
    return browseId ? 'playlist' : 'song';
  }
  // subtitle runs を「•」区切りで分解し、種別語を除いた残りを返す
  function subtitleParts(runs) {
    if (!Array.isArray(runs)) return [];
    const parts = [[]];
    for (const r of runs) {
      const t = (r && r.text) || '';
      if (/^\s*[•・·]\s*$/.test(t)) { parts.push([]); continue; }
      parts[parts.length - 1].push(r);
    }
    return parts.map(p => ({
      text: runsText(p),
      browseId: browseIdOf(p.find(r => r.navigationEndpoint)?.navigationEndpoint),
      pageType: pageTypeOf(p.find(r => r.navigationEndpoint)?.navigationEndpoint),
    })).filter(p => p.text);
  }
  const TYPE_WORDS = /^(曲|song|動画|video|アルバム|album|シングル|single|ep|アーティスト|artist|再生リスト|プレイリスト|playlist|ポッドキャスト|podcast)$/i;
  const DURATION_RE = /^\d{1,2}(:\d{2}){1,2}$/;

  function endpointInfo(renderer) {
    // 再生用エンドポイント（overlayの再生ボタン優先）
    let watch = null, watchPlaylist = null;
    const overlayBtn = renderer.overlay && renderer.overlay.musicItemThumbnailOverlayRenderer &&
      renderer.overlay.musicItemThumbnailOverlayRenderer.content &&
      renderer.overlay.musicItemThumbnailOverlayRenderer.content.musicPlayButtonRenderer;
    const eps = [
      overlayBtn && overlayBtn.playNavigationEndpoint,
      renderer.navigationEndpoint,
      renderer.playNavigationEndpoint,
    ];
    for (const ep of eps) {
      if (!ep) continue;
      if (!watch && ep.watchEndpoint) watch = ep.watchEndpoint;
      if (!watchPlaylist && ep.watchPlaylistEndpoint) watchPlaylist = ep.watchPlaylistEndpoint;
    }
    return { watch, watchPlaylist };
  }

  function itemFromResponsive(r) {
    const cols = (r.flexColumns || []).map(c =>
      c.musicResponsiveListItemFlexColumnRenderer &&
      c.musicResponsiveListItemFlexColumnRenderer.text);
    const titleRuns = cols[0] && cols[0].runs;
    const title = textOf(cols[0]);
    if (!title) return null;
    const titleEp = titleRuns && titleRuns.find(x => x.navigationEndpoint)?.navigationEndpoint;
    const navEp = r.navigationEndpoint || titleEp;
    const browseId = browseIdOf(navEp);
    const { watch, watchPlaylist } = endpointInfo(r);
    const videoId = (watch && watch.videoId) || '';
    const parts = subtitleParts(cols[1] && cols[1].runs);
    const head = parts.length && TYPE_WORDS.test(parts[0].text) ? parts[0].text : '';
    const rest = head ? parts.slice(1) : parts;
    let artist = '', album = '', duration = '';
    for (const p of rest) {
      if (DURATION_RE.test(p.text)) { duration = p.text; continue; }
      if (/^MPREb/.test(p.browseId) || p.pageType === 'MUSIC_PAGE_TYPE_ALBUM') { album = p.text; continue; }
      if (!artist) { artist = p.text; continue; }
      if (!album && !/^\d{4}$/.test(p.text)) album = p.text;
    }
    if (!duration) {
      const fixed = (r.fixedColumns || []).map(c =>
        textOf(c.musicResponsiveListItemFixedColumnRenderer &&
               c.musicResponsiveListItemFixedColumnRenderer.text));
      duration = fixed.find(t => DURATION_RE.test(t)) || '';
    }
    const playlistId = (watch && watch.playlistId) ||
      (watchPlaylist && watchPlaylist.playlistId) || '';
    return {
      videoId, title, artist, album, duration,
      artworkUrl: thumbOf(r),
      browseId,
      itemKind: kindOf(browseId, pageTypeOf(navEp), videoId, head),
      playlistId,
      index: watch && watch.index != null ? Number(watch.index) : null,
      params: (watch && watch.params) || (watchPlaylist && watchPlaylist.params) || '',
      current: false,
    };
  }

  function itemFromTwoRow(r) {
    const title = textOf(r.title);
    if (!title) return null;
    const navEp = r.navigationEndpoint ||
      (r.title && r.title.runs && r.title.runs.find(x => x.navigationEndpoint)?.navigationEndpoint);
    const browseId = browseIdOf(navEp);
    const { watch, watchPlaylist } = endpointInfo(r);
    const videoId = (watch && watch.videoId) || '';
    const parts = subtitleParts(r.subtitle && r.subtitle.runs);
    const head = parts.length && TYPE_WORDS.test(parts[0].text) ? parts[0].text : '';
    const rest = head ? parts.slice(1) : parts;
    let artist = '', duration = '';
    for (const p of rest) {
      if (DURATION_RE.test(p.text)) { duration = p.text; continue; }
      if (!artist && !/^\d{4}$/.test(p.text) && !/^\d+\s*(曲|songs?)/i.test(p.text)) artist = p.text;
    }
    const playlistId = (watch && watch.playlistId) ||
      (watchPlaylist && watchPlaylist.playlistId) || '';
    return {
      videoId, title, artist, album: '', duration,
      artworkUrl: thumbOf(r),
      browseId,
      itemKind: kindOf(browseId, pageTypeOf(navEp), videoId, head),
      playlistId,
      index: watch && watch.index != null ? Number(watch.index) : null,
      params: (watch && watch.params) || (watchPlaylist && watchPlaylist.params) || '',
      current: false,
    };
  }

  function itemFromPlaylistPanel(r) {
    const title = textOf(r.title);
    if (!title) return null;
    const watch = r.navigationEndpoint && r.navigationEndpoint.watchEndpoint;
    const byline = r.longBylineText || r.shortBylineText;
    const parts = subtitleParts(byline && byline.runs);
    let artist = '', album = '';
    for (const p of parts) {
      if (/^MPREb/.test(p.browseId) || p.pageType === 'MUSIC_PAGE_TYPE_ALBUM') { album = p.text; continue; }
      if (!artist) artist = p.text;
    }
    return {
      videoId: (watch && watch.videoId) || r.videoId || '',
      title, artist, album,
      duration: textOf(r.lengthText),
      artworkUrl: thumbOf(r),
      browseId: '',
      itemKind: 'song',
      playlistId: (watch && watch.playlistId) || '',
      index: watch && watch.index != null ? Number(watch.index) : null,
      params: (watch && watch.params) || '',
      current: !!r.selected,
    };
  }

  // www.youtube.com 検索結果用（最低限）
  function itemFromVideoRenderer(r) {
    const title = textOf(r.title);
    if (!title) return null;
    return {
      videoId: r.videoId || '', title,
      artist: textOf(r.ownerText) || textOf(r.longBylineText),
      album: '', duration: textOf(r.lengthText),
      artworkUrl: thumbOf(r), browseId: '', itemKind: 'song',
      playlistId: '', index: null, params: '', current: false,
    };
  }
  function itemFromGenericBrowse(r, kind) {
    const title = textOf(r.title);
    if (!title) return null;
    const navEp = r.navigationEndpoint;
    const browseId = browseIdOf(navEp);
    const playlistId = r.playlistId || (/^VL/.test(browseId) ? browseId.slice(2) : '');
    return {
      videoId: '', title,
      artist: textOf(r.subtitle) || textOf(r.longBylineText) || '',
      album: '', duration: '',
      artworkUrl: thumbOf(r), browseId,
      itemKind: kindOf(browseId, pageTypeOf(navEp), '', '') || kind,
      playlistId, index: null, params: '', current: false,
    };
  }

  const RENDERER_PARSERS = {
    musicResponsiveListItemRenderer: itemFromResponsive,
    musicTwoRowItemRenderer: itemFromTwoRow,
    playlistPanelVideoRenderer: itemFromPlaylistPanel,
    videoRenderer: itemFromVideoRenderer,
    compactVideoRenderer: itemFromVideoRenderer,
    playlistRenderer: r => itemFromGenericBrowse(r, 'playlist'),
    channelRenderer: r => itemFromGenericBrowse(r, 'artist'),
  };

  // レスポンス全体を再帰走査してアイテムを集める（重複排除付き）
  function parseInnertubeItems(root, cap) {
    const items = [];
    const seen = new Set();
    const limit = cap || 100;
    const stack = [root];
    let guard = 0;
    while (stack.length && items.length < limit && guard++ < 200000) {
      const node = stack.pop();
      if (!node || typeof node !== 'object') continue;
      if (Array.isArray(node)) {
        // 順序を保つため逆順に積む
        for (let i = node.length - 1; i >= 0; i--) stack.push(node[i]);
        continue;
      }
      let parsedHere = false;
      for (const key of Object.keys(RENDERER_PARSERS)) {
        if (node[key] && typeof node[key] === 'object') {
          try {
            const item = RENDERER_PARSERS[key](node[key]);
            if (item && item.title) {
              const sig = [item.itemKind, item.videoId, item.browseId,
                item.playlistId, item.title].join('|');
              if (!seen.has(sig)) { seen.add(sig); items.push(item); }
              parsedHere = true;
            }
          } catch (_) {}
          break;
        }
      }
      if (parsedHere) continue; // アイテム内部は再走査しない
      const keys = Object.keys(node);
      for (let i = keys.length - 1; i >= 0; i--) stack.push(node[keys[i]]);
    }
    return items;
  }

  // ヘッダー（アルバム/アーティスト/再生リスト名・再生用playlistId）を探す
  function parseHeader(root) {
    let title = '', playlistId = '', artworkUrl = '', subtitle = '';
    const stack = [root];
    let guard = 0;
    while (stack.length && guard++ < 100000) {
      const node = stack.pop();
      if (!node || typeof node !== 'object') continue;
      if (Array.isArray(node)) {
        for (let i = node.length - 1; i >= 0; i--) stack.push(node[i]);
        continue;
      }
      const h = node.musicDetailHeaderRenderer || node.musicResponsiveHeaderRenderer ||
        node.musicImmersiveHeaderRenderer || node.musicVisualHeaderRenderer;
      if (h) {
        title = title || textOf(h.title);
        subtitle = subtitle || textOf(h.subtitle) || textOf(h.straplineTextOne);
        artworkUrl = artworkUrl || thumbOf(h);
        // ヘッダーの再生ボタンから playlistId
        const btns = JSON.stringify(h.buttons || h.playButton || {});
        const m = btns.match(/"playlistId":"((?:OLAK|PL|RDCLAK)[^"]+)"/);
        if (m) playlistId = m[1];
        if (title && playlistId) break;
      }
      const keys = Object.keys(node);
      for (let i = keys.length - 1; i >= 0; i--) stack.push(node[keys[i]]);
    }
    return { title, subtitle, artworkUrl, playlistId };
  }

  // Node単体テスト用エクスポート（ブラウザでは無効）
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = { parseInnertubeItems, parseHeader, pickThumb, kindOf };
  }
  if (typeof window === 'undefined' || typeof document === 'undefined') return;

  // ---------- ここからブラウザ(MAIN world)専用 ----------
  const isMusic = location.hostname === 'music.youtube.com';
  const post = (type, data) => {
    try { window.postMessage({ source: 'paadesk-page', type, data }, location.origin); } catch (_) {}
  };

  function ytcfgGet(key) {
    try {
      if (window.ytcfg && typeof window.ytcfg.get === 'function') return window.ytcfg.get(key);
      if (window.ytcfg && window.ytcfg.data_) return window.ytcfg.data_[key];
    } catch (_) {}
    return undefined;
  }
  function appEl() {
    return document.querySelector(isMusic ? 'ytmusic-app' : 'ytd-app');
  }

  // 現在曲のID類を特定する
  function currentIds() {
    const out = { videoId: '', artistBrowseId: '', albumBrowseId: '', playlistId: '' };
    try {
      const q = new URLSearchParams(location.search);
      out.videoId = q.get('v') || '';
      out.playlistId = q.get('list') || '';
    } catch (_) {}
    // playerApi
    try {
      const app = appEl();
      const api = app && (app.playerApi || (app.__data && app.__data.playerApi));
      if (api && api.getVideoData) {
        const vd = api.getVideoData() || {};
        if (vd.video_id) out.videoId = vd.video_id;
      }
      if (api && api.getPlayerResponse) {
        const pr = api.getPlayerResponse() || {};
        const vd = pr.videoDetails || {};
        if (vd.videoId) out.videoId = vd.videoId;
        if (vd.channelId && !out.artistBrowseId) out.artistBrowseId = vd.channelId;
      }
    } catch (_) {}
    // プレイヤーバーのリンク（アーティスト/アルバム）
    try {
      const bar = document.querySelector(isMusic ? 'ytmusic-player-bar' : 'ytd-watch-metadata, #owner');
      if (bar) {
        for (const a of bar.querySelectorAll('a[href]')) {
          const href = a.getAttribute('href') || '';
          let m = href.match(/(?:browse|channel)\/(UC[\w-]+)/);
          if (m && !out.artistBrowseId) out.artistBrowseId = m[1];
          m = href.match(/browse\/(MPREb[\w-]+)/);
          if (m && !out.albumBrowseId) out.albumBrowseId = m[1];
        }
      }
    } catch (_) {}
    // キュー現在曲の data から byline の browseId を拾う
    try {
      const cur = queueFromStore().find(x => x.current) || queueFromStore()[0];
      if (cur) {
        if (cur.videoId && !out.videoId) out.videoId = cur.videoId;
        if (cur._artistBrowseId && !out.artistBrowseId) out.artistBrowseId = cur._artistBrowseId;
        if (cur._albumBrowseId && !out.albumBrowseId) out.albumBrowseId = cur._albumBrowseId;
      }
    } catch (_) {}
    return out;
  }

  // キュー: store / 要素.data / DOM の順に試す
  function normalizeQueueItem(raw, i) {
    if (!raw) return null;
    const wrap = raw.playlistPanelVideoWrapperRenderer;
    const r = raw.playlistPanelVideoRenderer ||
      (wrap && (wrap.primaryRenderer && wrap.primaryRenderer.playlistPanelVideoRenderer)) || raw;
    if (r && (r.title || r.videoId)) {
      const item = itemFromPlaylistPanel(r);
      if (item) {
        // byline から artist/album browseId を保持（状態送信用の内部情報）
        const byline = r.longBylineText || r.shortBylineText;
        for (const p of subtitleParts(byline && byline.runs)) {
          if (/^UC/.test(p.browseId)) item._artistBrowseId = p.browseId;
          if (/^MPREb/.test(p.browseId)) item._albumBrowseId = p.browseId;
        }
        item.index = i;
        if (!item.artworkUrl && item.videoId) {
          item.artworkUrl = `https://i.ytimg.com/vi/${item.videoId}/mqdefault.jpg`;
        }
        return item;
      }
    }
    // 素のオブジェクト形式 {videoId,title,...}
    if (raw.videoId || raw.title) {
      return {
        videoId: raw.videoId || '', title: raw.title || '',
        artist: raw.artist || raw.author || '', album: raw.album || '',
        duration: raw.duration || raw.lengthText || '',
        artworkUrl: raw.artworkUrl || (raw.videoId
          ? `https://i.ytimg.com/vi/${raw.videoId}/mqdefault.jpg` : ''),
        browseId: '', itemKind: 'song',
        playlistId: raw.playlistId || '', index: i, params: '',
        current: !!(raw.selected || raw.current),
      };
    }
    return null;
  }
  function isQueueItem(x) {
    return !!(x && (x.playlistPanelVideoRenderer ||
      x.playlistPanelVideoWrapperRenderer || x.videoId));
  }
  function findQueueArray(obj, depth) {
    if (!obj || typeof obj !== 'object' || depth > 7) return null;
    if (Array.isArray(obj)) {
      return (obj.length && obj.some(isQueueItem)) ? obj : null;
    }
    // 最初に見つけた小さい配列で確定しない。全候補から最長のものを選ぶ。
    // （autoplay/automix の短い配列を掴むと数曲で底になる）
    let best = null;
    for (const k of ['items', 'queueItems', 'contents', 'queue',
                     'playlistPanelVideoRenderers', 'automixItems', 'autoplayItems']) {
      if (obj[k]) {
        const found = findQueueArray(obj[k], depth + 1);
        if (found && (!best || found.length > best.length)) best = found;
      }
    }
    return best;
  }
  // store内の全キュー系配列（本体+automix）を集める
  function collectQueueArrays(obj, depth, out, seen) {
    if (!obj || typeof obj !== 'object' || depth > 7 || seen.has(obj)) return;
    seen.add(obj);
    if (Array.isArray(obj)) {
      if (obj.length && obj.some(isQueueItem)) out.push(obj);
      return;
    }
    for (const k of Object.keys(obj)) {
      if (/queue|automix|autoplay|items|contents/i.test(k)) {
        collectQueueArrays(obj[k], depth + 1, out, seen);
      }
    }
  }
  function queueFromStore() {
    const app = appEl();
    const candidates = [];
    try {
      if (app) {
        candidates.push(app.queue, app.__data && app.__data.queue);
        const store = (app.queue && app.queue.store) ||
          (app.__data && app.__data.queue && app.__data.queue.store);
        if (store && typeof store.getState === 'function') candidates.push(store.getState());
        if (store && store.state) candidates.push(store.state);
      }
    } catch (_) {}
    // 本体キューは「現在曲を含む配列」。長さだけで選ぶと
    // automix/オートプレイの50曲が本体5曲より前に来て順が逆になる。
    const curVideoId = (() => {
      try { return new URLSearchParams(location.search).get('v') || ''; }
      catch (_) { return ''; }
    })();
    let bestItems = [];
    for (const c of candidates) {
      if (!c) continue;
      const arrays = [];
      collectQueueArrays(c, 0, arrays, new Set());
      const parsed = arrays.map(arr =>
        arr.slice(0, 200).map(normalizeQueueItem).filter(x => x && x.title))
        .filter(items => items.length);
      if (!parsed.length) continue;
      const score = items =>
        (items.some(x => x.current) ? 100000 : 0) +
        (curVideoId && items.some(x => x.videoId === curVideoId) ? 50000 : 0) +
        items.length;
      parsed.sort((a, b) => score(b) - score(a));
      bestItems = parsed[0].slice();
      // 他の配列（automix/オートプレイ）は本体の後ろに足す
      const have = new Set(bestItems.map(x => x.videoId).filter(Boolean));
      for (const items of parsed.slice(1)) {
        for (const item of items) {
          if (item.videoId && !have.has(item.videoId)) {
            item.autoplay = true;
            bestItems.push(item);
            have.add(item.videoId);
          }
        }
      }
      if (bestItems.length) break;
    }
    if (bestItems.length) {
      bestItems.forEach((x, i) => { x.index = i; });
      return bestItems.slice(0, 200);
    }
    // 要素の .data
    try {
      const els = [...document.querySelectorAll('ytmusic-player-queue-item')];
      const items = els.slice(0, 100).map((el, i) => {
        const item = normalizeQueueItem(el.data, i);
        if (item && (el.hasAttribute('selected') || el.classList.contains('selected'))) {
          item.current = true;
        }
        return item;
      }).filter(x => x && x.title);
      if (items.length) return items;
    } catch (_) {}
    return [];
  }

  // キューの先が数曲しか無い時は InnerTube /next で続き（ラジオ/オートプレイ）を補う
  let nextQueueCache = { key: '', items: [] };
  let nextQueueFetching = '';
  async function supplementQueue(ids, queue) {
    const curIdx = queue.findIndex(q => q.current);
    const remaining = curIdx >= 0 ? queue.length - 1 - curIdx : queue.length;
    if (!ids.videoId || remaining >= 8) return queue;
    const playlistId = ids.playlistId || ('RDAMVM' + ids.videoId);
    const key = ids.videoId + '|' + playlistId;
    if (nextQueueCache.key === key && nextQueueCache.items.length) {
      const have = new Set(queue.map(q => q.videoId).filter(Boolean));
      const extra = nextQueueCache.items.filter(q => q.videoId && !have.has(q.videoId));
      const merged = queue.concat(extra.map(q => ({ ...q, autoplay: true })));
      merged.forEach((x, i) => { x.index = i; });
      return merged.slice(0, 200);
    }
    if (nextQueueFetching !== key) {
      nextQueueFetching = key;
      try {
        const res = await innertube('next', {
          videoId: ids.videoId, playlistId, isAudioOnly: true,
        });
        const items = parseInnertubeItems(res, 100)
          .filter(i => i.itemKind === 'song' && i.videoId);
        if (items.length) {
          nextQueueCache = { key, items };
          sendExtras(true);
        }
      } catch (_) {
      } finally {
        if (nextQueueFetching === key) nextQueueFetching = '';
      }
    }
    return queue;
  }

  let lastExtrasSig = '';
  async function sendExtras(force) {
    const ids = currentIds();
    let queue = isMusic ? queueFromStore() : [];
    if (isMusic) queue = await supplementQueue(ids, queue);
    const sig = JSON.stringify([ids, queue.map(q => q.videoId + (q.current ? '*' : ''))]);
    if (!force && sig === lastExtrasSig) return;
    lastExtrasSig = sig;
    post('extras', { ...ids, queue });
  }
  setInterval(() => sendExtras(false), 1500);
  document.addEventListener('yt-navigate-finish', () => setTimeout(() => sendExtras(true), 600));
  setTimeout(() => sendExtras(true), 800);

  // ---------- InnerTube API ----------
  async function sapisidHash() {
    try {
      const m = document.cookie.match(/(?:^|;\s*)(?:SAPISID|__Secure-3PAPISID)=([^;]+)/);
      if (!m || !crypto.subtle) return '';
      const ts = Math.floor(Date.now() / 1000);
      const data = new TextEncoder().encode(`${ts} ${m[1]} ${location.origin}`);
      const digest = await crypto.subtle.digest('SHA-1', data);
      const hex = [...new Uint8Array(digest)].map(b => b.toString(16).padStart(2, '0')).join('');
      return `SAPISIDHASH ${ts}_${hex}`;
    } catch (_) { return ''; }
  }
  function innertubeContext() {
    let ctx = ytcfgGet('INNERTUBE_CONTEXT');
    if (ctx && ctx.client) {
      ctx = JSON.parse(JSON.stringify(ctx));
    } else {
      ctx = { client: {
        clientName: ytcfgGet('INNERTUBE_CONTEXT_CLIENT_NAME') || (isMusic ? 'WEB_REMIX' : 'WEB'),
        clientVersion: ytcfgGet('INNERTUBE_CONTEXT_CLIENT_VERSION') || '1.0',
        hl: ytcfgGet('HL') || 'ja', gl: ytcfgGet('GL') || 'JP',
        visitorData: ytcfgGet('VISITOR_DATA') || '',
      } };
    }
    return ctx;
  }
  async function innertube(path, body) {
    const key = ytcfgGet('INNERTUBE_API_KEY') || '';
    const url = `/youtubei/v1/${path}?key=${encodeURIComponent(key)}&prettyPrint=false`;
    const headers = { 'Content-Type': 'application/json' };
    const auth = await sapisidHash();
    if (auth) { headers.Authorization = auth; headers['X-Origin'] = location.origin; }
    const visitor = ytcfgGet('VISITOR_DATA');
    if (visitor) headers['X-Goog-Visitor-Id'] = visitor;
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), 10000);
    let r;
    try {
      r = await fetch(url, {
        method: 'POST', credentials: 'include', headers, signal: ctrl.signal,
        body: JSON.stringify({ context: innertubeContext(), ...body }),
      });
    } catch (e) {
      throw new Error(e && e.name === 'AbortError'
        ? `InnerTube ${path} タイムアウト` : `InnerTube ${path} 通信失敗: ${e && e.message || e}`);
    } finally { clearTimeout(timer); }
    if (!r.ok) throw new Error(`InnerTube ${path} HTTP ${r.status}`);
    return r.json();
  }
  const searchApi = query => innertube('search', { query });
  const browseApi = browseId => innertube('browse', { browseId });

  function markCurrent(items) {
    const vid = currentIds().videoId;
    if (vid) for (const it of items) if (it.videoId === vid) it.current = true;
    return items;
  }
  // アルバム/プレイリスト: index が無ければ曲順に振り、playlistId を全曲へ伝播
  function finalizeTrackList(items, header) {
    const songs = items.filter(i => i.itemKind === 'song' && i.videoId);
    const list = songs.length ? songs : items;
    list.forEach((it, i) => {
      if (it.index == null) it.index = i;
      if (!it.playlistId && header && header.playlistId) it.playlistId = header.playlistId;
      if (!it.artworkUrl && header && header.artworkUrl) it.artworkUrl = header.artworkUrl;
    });
    return markCurrent(list);
  }

  async function findBrowseIdBySearch(query, kind) {
    const res = await searchApi(query);
    const items = parseInnertubeItems(res, 50);
    const hit = items.find(i => i.itemKind === kind && i.browseId);
    return hit ? hit.browseId : '';
  }

  async function listRequest(req) {
    const kind = req.kind || '';
    const ids = currentIds();
    if (kind === 'search') {
      const query = String(req.query || '').trim();
      if (!query) return { kind, title: '検索', items: [] };
      const res = await searchApi(query);
      return { kind, title: `「${query}」の検索結果`,
        items: markCurrent(parseInnertubeItems(res, 50)) };
    }
    if (kind === 'artist') {
      let browseId = req.browseId || ids.artistBrowseId;
      if (!browseId && req.artist) browseId = await findBrowseIdBySearch(req.artist, 'artist');
      if (!browseId) throw new Error('アーティストを特定できませんでした');
      const res = await browseApi(browseId);
      const header = parseHeader(res);
      const all = parseInnertubeItems(res, 100);
      const songs = all.filter(i => i.itemKind === 'song' && i.videoId);
      const items = finalizeTrackList(songs.length ? songs : all, header);
      return { kind, title: header.title || req.artist || 'アーティスト',
        browseId, playlistId: header.playlistId || '', items };
    }
    if (kind === 'album') {
      let browseId = req.browseId || ids.albumBrowseId;
      if (!browseId && (req.album || req.artist)) {
        browseId = await findBrowseIdBySearch(
          [req.album, req.artist].filter(Boolean).join(' '), 'album');
      }
      if (!browseId) throw new Error('アルバムを特定できませんでした');
      const res = await browseApi(browseId);
      const header = parseHeader(res);
      const items = finalizeTrackList(parseInnertubeItems(res, 100), header);
      return { kind, title: header.title || req.album || 'アルバム',
        browseId, playlistId: header.playlistId || '', items };
    }
    if (kind === 'playlists') {
      const candidates = ['FEmusic_liked_playlists', 'FEmusic_library_landing'];
      let lastErr = null;
      for (const browseId of candidates) {
        try {
          const res = await browseApi(browseId);
          const items = parseInnertubeItems(res, 100)
            .filter(i => i.itemKind === 'playlist' || i.itemKind === 'album');
          if (items.length) {
            return { kind, title: 'ライブラリの再生リスト', items };
          }
        } catch (e) { lastErr = e; }
      }
      if (lastErr) throw lastErr;
      return { kind, title: 'ライブラリの再生リスト', items: [] };
    }
    if (kind === 'playlist' || kind === 'browse') {
      let browseId = req.browseId || '';
      const playlistId = req.playlistId || '';
      if (!browseId && playlistId) browseId = 'VL' + playlistId.replace(/^VL/, '');
      if (!browseId) throw new Error('リストを特定できませんでした');
      const res = await browseApi(browseId);
      const header = parseHeader(res);
      const all = parseInnertubeItems(res, 100);
      const songs = all.filter(i => i.itemKind === 'song' && i.videoId);
      // アーティストページ等は曲以外（アルバム等）も残す。曲だけのページは曲順リスト化
      const items = (kind === 'playlist' || songs.length >= all.length * 0.7)
        ? finalizeTrackList(all, header)
        : markCurrent(all);
      return { kind, title: header.title || req.title || 'リスト',
        browseId, playlistId: header.playlistId || playlistId, items };
    }
    throw new Error(`不明なリスト種別: ${kind}`);
  }

  // ---------- 再生 ----------
  function navigateWatch(videoId, playlistId, index, params) {
    const watchEndpoint = { videoId };
    if (playlistId) watchEndpoint.playlistId = playlistId;
    if (index != null && index !== '') watchEndpoint.index = Number(index);
    if (params) watchEndpoint.params = params;
    const url = `/watch?v=${encodeURIComponent(videoId)}` +
      (playlistId ? `&list=${encodeURIComponent(playlistId)}` : '') +
      (index != null && index !== '' ? `&index=${Number(index) + 1}` : '');
    const endpoint = {
      commandMetadata: { webCommandMetadata: {
        url, webPageType: 'WEB_PAGE_TYPE_WATCH', rootVe: 3832 } },
      watchEndpoint,
    };
    const app = appEl();
    if (app) {
      app.dispatchEvent(new CustomEvent('yt-navigate', {
        bubbles: true, composed: true,
        detail: { endpoint, reload: false },
      }));
    }
    // 遷移しなければURL遷移にフォールバック
    setTimeout(() => {
      const now = currentIds().videoId;
      const urlV = new URLSearchParams(location.search).get('v');
      if (now !== videoId && urlV !== videoId) location.href = url;
      sendExtras(true);
    }, 1200);
  }
  async function playItem(item) {
    if (!item) return;
    let { videoId, playlistId, index, params, browseId, itemKind } = item;
    if (!videoId && browseId && /^VL/.test(browseId) && !playlistId) {
      playlistId = browseId.slice(2);
    }
    if (!videoId && playlistId) {
      // プレイリスト先頭から再生
      const list = await listRequest({ kind: 'playlist', playlistId });
      const first = list.items.find(i => i.videoId);
      if (first) {
        navigateWatch(first.videoId, playlistId, first.index != null ? first.index : 0,
          first.params || params);
        return;
      }
      throw new Error('再生リストに曲がありません');
    }
    if (!videoId && browseId) {
      const kind = itemKind === 'artist' ? 'artist'
        : itemKind === 'album' ? 'album' : 'browse';
      const list = await listRequest({ kind, browseId });
      const first = list.items.find(i => i.videoId);
      if (first) {
        navigateWatch(first.videoId, first.playlistId || list.playlistId || '',
          first.index, first.params);
        return;
      }
      throw new Error('再生できる曲がありません');
    }
    if (!videoId) throw new Error('videoIdがありません');
    navigateWatch(videoId, playlistId || '', index, params || '');
  }

  // ---------- content.js からのコマンド ----------
  window.addEventListener('message', async ev => {
    if (ev.source !== window || !ev.data || ev.data.source !== 'paadesk-content') return;
    const { type, requestId, payload } = ev.data;
    if (type === 'getExtras') { sendExtras(true); return; }
    if (type === 'listRequest') {
      try {
        const data = await listRequest(payload || {});
        post('listResult', { requestId, ok: true, ...data });
      } catch (e) {
        post('listResult', { requestId, ok: false,
          kind: (payload && payload.kind) || '',
          title: '', items: [], error: String(e && e.message || e) });
      }
      return;
    }
    if (type === 'playItem') {
      try { await playItem(payload || {}); }
      catch (e) {
        post('listResult', { requestId, ok: false, kind: 'playItem',
          title: '', items: [], error: String(e && e.message || e) });
      }
      setTimeout(() => sendExtras(true), 1200);
    }
  });
})();
