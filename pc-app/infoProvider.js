// infoProvider.js (optimized v0.5)
// ============================================================
// 変更点（元の挙動・データ形式・exports は互換のまま）
// 1. 使われている情報タイルのソースだけをポーリングする
//    server.setConfig() が config から必要ソースを算出して渡す。
//    例: CPUタイル1個だけなら mem/net/disk/clock/temp/obs/web は一切回らない。
// 2. cpu/mem/net は個別タイマーで競合させず、1本の tick で直列に取る。
// 3. CPU温度: si で取れない環境で PowerShell(WMI) を3秒ごとに起動するのが
//    PC側CPU使用率の主因の1つだった。WMI は最大60秒に1回、
//    3回連続で取れなければ5分に1回まで落とす。
// 4. disk は 10秒→30秒、web は 10秒→30秒。
// 5. OBS: 未接続が続く場合は再接続試行を 3秒→15秒にバックオフ。
// ============================================================
let si = null;
try { si = require('systeminformation'); } catch (e) { si = null; } // 無ければ該当情報だけ無効化し起動は落とさない
const http = require('http');
const https = require('https');
const { URL } = require('url');
const { exec } = require('child_process');
const os = require('os');

let OBSWebSocket = null;
try { OBSWebSocket = require('obs-websocket-js').default; } catch (e) {}

// ★ v0.6: Windows連携（前面ウィンドウ/音量/再生中メディア）は winHelper の常駐ワーカーから受け取る
let winHelper = null;
try { winHelper = require('./winHelper'); } catch (e) {}

let latest = {
    cpu: null,
    cpu_temp: null,
    mem: null,
    disk: null,
    net: null,
    obs: null,
    web: null,
    clock: null,
    volume: null,
    media: null,
    foreground: null,
    gpu: null,
    battery: null,
    weather: null,
    api: null,
    uptime: null,
    process: null,
};

let refreshMs = 2000;
function setRefreshMs(ms) {
    const v = Math.max(1000, Math.min(10000, Math.round(Number(ms) || 2000)));
    if (v !== refreshMs) {
        refreshMs = v;
        if (running) restartTimers();
    }
}

let timers = [];
let running = false;
let obsClient = null;
let obsConnected = false;
let obsConfig = { url: 'ws://localhost:4455', password: '' };
let webTargets = [];
const webLastCheck = new Map(); // id|url -> {at, result}（間隔尊重用、上限は対象数）

// null = 未指定（後方互換で全ソース対象）。setNeededSources で配列が来たらそれだけ。
let neededSources = null;

let lastNetCounters = null;
let lastNetTime = 0;

let onUpdateCallback = null;
let onDebugCallback = null;

function setOnUpdate(cb) { onUpdateCallback = cb; }
function setOnDebug(cb) { onDebugCallback = cb; }
function debug(msg) {
    if (onDebugCallback) {
        try { onDebugCallback(msg); } catch (_) {}
    }
}
function emit(key) {
    if (onUpdateCallback) {
        try { onUpdateCallback(key, latest[key]); } catch (_) {}
    }
}
function needed(key) {
    return neededSources === null || neededSources.has(key);
}

// winHelper からの更新を latest に取り込む
if (winHelper) {
    winHelper.setListener((key, data) => {
        if (key === 'media') {
            // YouTube拡張が新鮮な間はそちらを正とする（SMTCは無視）
            if (Date.now() - externalMediaAt < 10000) return;
            onMediaUpdate(data); return;
        }
        latest[key] = data;
        emit(key);
    });
}

// ============================================================
// ★ v0.8 メディア拡張: アルバムアート(iTunes) + 歌詞(LRCLIB)
// 曲が変わった時だけ取得・送信。位置だけの変化では再送しない
// (Android が positionAt から補間。10秒ごとの同期だけ送る)。
// キャッシュ: アート8件 / 歌詞20件 LRU。同時取得は1曲分だけ。
// ============================================================
let mediaSettings = { artworkEnabled: true, lyricsEnabled: true,
    musixmatchApiKey: '', lyricfindSearchKey: '', lyricfindDisplayKey: '' };
const artworkCache = new Map(); // trackKey -> {artwork, artworkUrl}
const lyricsCache = new Map();  // trackKey -> lyrics object
let mediaFetchInFlight = null;  // trackKey
let lastMediaSig = '';
let lastMediaEmitAt = 0;
let currentTrackKey = '';
let mediaRetryTimer = null;
let mediaRetryAttempts = 0;
let externalMediaAt = 0; // YouTube拡張の最終受信時刻

function lruSet(map, key, value, cap) {
    if (map.has(key)) map.delete(key);
    map.set(key, value);
    while (map.size > cap) map.delete(map.keys().next().value);
}
function lruGet(map, key) {
    if (!map.has(key)) return undefined;
    const v = map.get(key);
    map.delete(key); map.set(key, v);
    return v;
}

function trackKeyOf(m) {
    return [m.title || '', m.artist || '', m.album || ''].join('|');
}

function onMediaUpdate(data) {
    const m = Object.assign({}, data);
    if (!m.positionAt) m.positionAt = Date.now();
    m.trackKey = m.available ? trackKeyOf(m) : '';
    const trackChanged = m.trackKey !== currentTrackKey;
    // 既存のアート/歌詞を引き継ぐ（同じ曲の間）
    const prev = latest.media;
    if (!trackChanged && prev) {
        if (prev.artwork) { m.artwork = prev.artwork; m.artworkUrl = prev.artworkUrl; }
        if (prev.lyrics) m.lyrics = prev.lyrics;
        if (prev.artworkStatus) m.artworkStatus = prev.artworkStatus;
        if (prev.lyricsStatus) m.lyricsStatus = prev.lyricsStatus;
    }
    latest.media = m;

    const sig = JSON.stringify([m.available, m.title, m.artist, m.album, m.app,
        m.status, m.playing, m.durationSec, m.shuffle, m.repeat,
        m.source, m.isYouTubeMusic, m.queueIndex, m.videoId,
        m.artistBrowseId, m.albumBrowseId,
        Array.isArray(m.queue) ? m.queue.map(q => (q.videoId || q.title) + (q.artworkUrl ? 'a' : '')).join('|') : '']);
    const now = Date.now();
    if (!trackChanged && sig === lastMediaSig && now - lastMediaEmitAt < 10000) {
        return; // 位置だけの変化: 送らない
    }
    lastMediaSig = sig;
    lastMediaEmitAt = now;

    if (trackChanged) {
        currentTrackKey = m.trackKey;
        mediaRetryAttempts = 0;
        if (mediaRetryTimer) { clearTimeout(mediaRetryTimer); mediaRetryTimer = null; }
        // 曲変更時はアート/歌詞なしでまず送り、取得できたら追送する
        const first = Object.assign({}, m);
        delete first.artwork; delete first.artworkUrl; delete first.lyrics;
        first.artworkStatus = mediaSettings.artworkEnabled ? 'loading' : 'off';
        first.lyricsStatus = mediaSettings.lyricsEnabled ? 'loading' : 'off';
        latest.media = first;
        emit('media');
        if (m.available && m.title && (mediaSettings.artworkEnabled || mediaSettings.lyricsEnabled)) {
            fetchArtworkAndLyrics(m);
        } else if (m.available && m.title) {
            // 両方無効でも歌詞空を1回送って古い歌詞を消させる
            latest.media = Object.assign({}, first, { lyrics: { synced: [], plain: '' }, artworkStatus: 'off', lyricsStatus: 'off' });
            emit('media');
        }
        return;
    }
    // 同期送信ではアート/歌詞を省略（Android は保持する）
    const sync = Object.assign({}, m);
    delete sync.artwork; delete sync.artworkUrl; delete sync.lyrics;
    emitMediaRaw(sync);
}

// emit('media') は latest.media を送るので、省略版を送る時は一時的に差し替える
function emitMediaRaw(obj) {
    if (onUpdateCallback) {
        try { onUpdateCallback('media', obj); } catch (_) {}
    }
}

// ★ 送信直前に再生位置を現在時刻まで前進させる。
// latest.media は位置だけの変化では更新されず最大約10秒古いままなので、
// そのまま送ると Android が受信時刻基準で補間する都合上、歌詞/アート到着の
// 瞬間に最大約10秒巻き戻る。latest 自体を更新するので二重加算しない。
function advanceMediaPosition(m, now) {
    if (!m || typeof m.positionSec !== 'number' || m.positionSec < 0) return m;
    const t = (typeof now === 'number') ? now : Date.now();
    if (m.playing && m.positionAt) {
        let pos = m.positionSec + Math.max(0, t - m.positionAt) / 1000;
        if (typeof m.durationSec === 'number' && m.durationSec > 0) {
            pos = Math.min(pos, m.durationSec);
        }
        m.positionSec = Math.round(pos * 10) / 10;
    }
    m.positionAt = t;
    return m;
}

function sendMediaExtras(patch) {
    if (!latest.media) return;
    latest.media = advanceMediaPosition(Object.assign({}, latest.media, patch));
    lastMediaEmitAt = Date.now();
    emit('media');
}

function scheduleMediaRetry(key) {
    if (mediaRetryTimer || mediaRetryAttempts >= 3) return;
    mediaRetryAttempts++;
    mediaRetryTimer = setTimeout(() => {
        mediaRetryTimer = null;
        if (currentTrackKey === key && latest.media && latest.media.available) {
            fetchArtworkAndLyrics(latest.media);
        }
    }, 15000 * mediaRetryAttempts);
    if (mediaRetryTimer.unref) mediaRetryTimer.unref();
}

// 設定ON化・タイル追加・スマホ接続時に、欠けているアート/歌詞を取りに行く
function ensureMediaExtras() {
    const m = latest.media;
    if (!m || !m.available || !m.title) return;
    const needArt = mediaSettings.artworkEnabled && !m.artwork;
    const needLyr = mediaSettings.lyricsEnabled &&
        !(m.lyrics && ((m.lyrics.synced && m.lyrics.synced.length) || m.lyrics.plain));
    if (needArt || needLyr) fetchArtworkAndLyrics(m);
}

async function fetchArtworkAndLyrics(m) {
    const key = m.trackKey || trackKeyOf(m);
    if (mediaFetchInFlight === key) return;
    mediaFetchInFlight = key;
    const jobs = [];
    // ★ アートと歌詞は独立に送る（遅い歌詞取得にアート表示を待たせない）
    if (mediaSettings.artworkEnabled && !(latest.media && latest.media.artwork)) {
        const cached = lruGet(artworkCache, key);
        if (cached && cached.artwork) {
            if (currentTrackKey === key) sendMediaExtras({ artwork: cached.artwork, artworkUrl: cached.artworkUrl || '', artworkStatus: 'ok' });
        } else {
            jobs.push(fetchArtwork(m).then(a => {
                if (a && a.artwork) lruSet(artworkCache, key, a, 6); // 失敗はキャッシュしない
                if (currentTrackKey !== key) return;
                if (a && a.artwork) sendMediaExtras({ artwork: a.artwork, artworkUrl: a.artworkUrl || '', artworkStatus: 'ok' });
                else { sendMediaExtras({ artworkStatus: 'notfound' }); scheduleMediaRetry(key); }
            }).catch(() => {
                if (currentTrackKey === key) { sendMediaExtras({ artworkStatus: 'error' }); scheduleMediaRetry(key); }
            }));
        }
    }
    if (mediaSettings.lyricsEnabled &&
        !(latest.media && latest.media.lyrics &&
          ((latest.media.lyrics.synced && latest.media.lyrics.synced.length) || latest.media.lyrics.plain))) {
        const cached = lruGet(lyricsCache, key);
        if (cached && ((cached.synced && cached.synced.length) || cached.plain)) {
            if (currentTrackKey === key) sendMediaExtras({ lyrics: cached, lyricsStatus: 'ok' });
        } else {
            jobs.push(fetchLyrics(m).then(l => {
                const found = l && ((l.synced && l.synced.length) || l.plain);
                if (found) lruSet(lyricsCache, key, l, 12); // 空結果はキャッシュしない
                if (currentTrackKey !== key) return;
                sendMediaExtras({ lyrics: l || { synced: [], plain: '' }, lyricsStatus: found ? 'ok' : 'notfound' });
                if (!found) scheduleMediaRetry(key);
            }).catch(() => {
                if (currentTrackKey === key) { sendMediaExtras({ lyricsStatus: 'error' }); scheduleMediaRetry(key); }
            }));
        }
    }
    try { await Promise.all(jobs); } finally {
        if (mediaFetchInFlight === key) mediaFetchInFlight = null;
    }
}

// 検索用に曲名/アーティストを整える（ブラウザ再生の「〜 - YouTube」等を除去）
function cleanTitleArtist(m) {
    let title = String(m.title || '').trim();
    let artist = String(m.artist || '').trim();
    title = title.replace(/\s*[-–—|]\s*(YouTube|YouTube Music|Spotify|Apple Music|Amazon Music|ニコニコ動画)\s*$/i, '');
    title = title.replace(/\s*[\(\[【][^)\]】]*(official|mv|music video|lyric|audio|remaster)[^)\]】]*[\)\]】]\s*$/i, '').trim();
    if (!artist && /\s[-–—]\s/.test(title)) {
        const parts = title.split(/\s[-–—]\s/);
        if (parts.length >= 2) { artist = parts[0].trim(); title = parts.slice(1).join(' - ').trim(); }
    }
    if (artist && title.toLowerCase().startsWith((artist + ' - ').toLowerCase())) {
        title = title.slice(artist.length + 3).trim();
    }
    return { title, artist };
}

// --- 共通 HTTP GET（リダイレクト最大3・サイズ上限・タイムアウト6秒） ---
function httpGet(urlStr, maxBytes, asJson, timeoutMs) {
    return new Promise((resolve, reject) => {
        const go = (u, redirects) => {
            let parsed;
            try { parsed = new URL(u); } catch (e) { return reject(e); }
            const lib = parsed.protocol === 'https:' ? https : http;
            const req = lib.request(parsed, {
                method: 'GET', timeout: timeoutMs || 6000,
                headers: { 'User-Agent': 'PaaDesk/0.8 (personal stream deck)', 'Accept': asJson ? 'application/json' : '*/*' },
            }, (res) => {
                if ([301, 302, 303, 307, 308].includes(res.statusCode) && res.headers.location && redirects < 3) {
                    res.resume();
                    return go(new URL(res.headers.location, parsed).toString(), redirects + 1);
                }
                if (res.statusCode < 200 || res.statusCode >= 300) {
                    res.resume();
                    const err = new Error('HTTP ' + res.statusCode);
                    err.status = res.statusCode;
                    return reject(err);
                }
                const chunks = [];
                let total = 0;
                res.on('data', (c) => {
                    total += c.length;
                    if (total > maxBytes) { req.destroy(); reject(new Error('response too large')); return; }
                    chunks.push(c);
                });
                res.on('end', () => {
                    const buf = Buffer.concat(chunks);
                    if (asJson) {
                        try { resolve({ json: JSON.parse(buf.toString('utf8')), contentType: res.headers['content-type'] || '' }); }
                        catch (e) { reject(e); }
                    } else {
                        resolve({ buffer: buf, contentType: res.headers['content-type'] || '' });
                    }
                });
            });
            req.on('timeout', () => { req.destroy(); reject(new Error('timeout')); });
            req.on('error', reject);
            req.end();
        };
        go(urlStr, 0);
    });
}

function normText(t) {
    return String(t || '').toLowerCase().replace(/[\s\u3000]+/g, ' ')
        .replace(/\(.*?\)|\[.*?\]|feat\..*$/gi, '').trim();
}

async function fetchArtwork(m) {
    // YouTube拡張連携時は動画/曲のサムネイルそのものを使う
    if (m.artworkUrl && /^https:\/\//.test(m.artworkUrl)) {
        try {
            const { buffer, contentType } = await httpGet(m.artworkUrl, 256 * 1024, false, 10000);
            if (buffer.length) {
                const mime = /image\/[a-z+.-]+/i.test(contentType) ? contentType.split(';')[0] : 'image/jpeg';
                return { artwork: `data:${mime};base64,` + buffer.toString('base64'), artworkUrl: m.artworkUrl };
            }
        } catch (e) { /* iTunesへフォールバック */ }
    }
    const c = cleanTitleArtist(m);
    const term = encodeURIComponent((c.artist + ' ' + c.title).trim());
    const { json } = await httpGet(
        `https://itunes.apple.com/search?term=${term}&media=music&entity=song&limit=5&country=JP&lang=ja_jp`,
        512 * 1024, true, 10000);
    const results = (json && json.results) || [];
    if (!results.length) return null;
    const nt = normText(c.title), na = normText(c.artist);
    let best = results[0], bestScore = -1;
    for (const r of results) {
        let score = 0;
        if (normText(r.trackName) === nt) score += 2;
        else if (normText(r.trackName).includes(nt) || nt.includes(normText(r.trackName))) score += 1;
        if (na && normText(r.artistName) === na) score += 2;
        else if (na && normText(r.artistName).includes(na)) score += 1;
        if (score > bestScore) { bestScore = score; best = r; }
    }
    const base = best.artworkUrl100 || best.artworkUrl60 || '';
    if (!base) return null;
    // 300x300 を試し、160KB を超えたら段階的に小さくする
    for (const size of ['300x300bb', '200x200bb', '100x100bb']) {
        const url = base.replace(/\d+x\d+bb/, size);
        try {
            const { buffer, contentType } = await httpGet(url, 160 * 1024, false);
            const mime = /image\/[a-z+.-]+/i.test(contentType) ? contentType.split(';')[0] : 'image/jpeg';
            return { artwork: `data:${mime};base64,` + buffer.toString('base64'), artworkUrl: url };
        } catch (e) { /* 次のサイズへ */ }
    }
    return null;
}

function parseSyncedLyrics(text) {
    const out = [];
    for (const line of String(text || '').split(/\r?\n/)) {
        const mm = line.match(/^\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]\s*(.*)$/);
        if (!mm) continue;
        const sec = Number(mm[1]) * 60 + Number(mm[2]) +
            (mm[3] ? Number(mm[3].padEnd(3, '0')) / 1000 : 0);
        out.push([Math.round(sec * 100) / 100, mm[4] || '']);
        if (out.length >= 200) break;
    }
    out.sort((a, b) => a[0] - b[0]);
    return out;
}

function lyricsFromRecord(rec) {
    if (!rec) return { synced: [], plain: '' };
    return {
        synced: parseSyncedLyrics(rec.syncedLyrics || ''),
        plain: String(rec.plainLyrics || '').slice(0, 4000),
        source: 'LRCLIB',
    };
}

async function fetchLyricsLrclib(m) {
    const c = cleanTitleArtist(m);
    const q = new URLSearchParams({
        track_name: c.title, artist_name: c.artist,
    });
    if (m.album) q.set('album_name', m.album);
    if (m.durationSec > 0) q.set('duration', String(Math.round(m.durationSec)));
    try {
        const { json } = await httpGet('https://lrclib.net/api/get?' + q.toString(), 512 * 1024, true, 12000);
        const lyr = lyricsFromRecord(json);
        if (lyr.synced.length || lyr.plain) return lyr;
    } catch (e) { /* search へフォールバック */ }
    const sq = new URLSearchParams({ track_name: c.title, artist_name: c.artist });
    const { json } = await httpGet('https://lrclib.net/api/search?' + sq.toString(), 1024 * 1024, true, 12000);
    const list = Array.isArray(json) ? json : [];
    if (!list.length) return { synced: [], plain: '' };
    const dur = m.durationSec > 0 ? m.durationSec : null;
    let best = list[0], bestScore = -Infinity;
    for (const rec of list.slice(0, 20)) {
        let score = 0;
        if (rec.syncedLyrics) score += 10;
        if (normText(rec.trackName) === normText(c.title)) score += 5;
        if (normText(rec.artistName) === normText(c.artist)) score += 5;
        if (dur && rec.duration) score -= Math.abs(rec.duration - dur) / 10;
        if (score > bestScore) { bestScore = score; best = rec; }
    }
    return lyricsFromRecord(best);
}



function plainLyrics(text, source) {
    const plain = String(text || '')
        .replace(/\*+ This Lyrics is NOT for Commercial use \*+/gi, '')
        .replace(/\r\n/g, '\n').trim().slice(0, 4000);
    return plain ? { synced: [], plain, source } : { synced: [], plain: '' };
}
async function fetchLyricsMusixmatch(m, c) {
    const key = mediaSettings.musixmatchApiKey || process.env.MUSIXMATCH_API_KEY || '';
    if (!key || !c.artist) return { synced: [], plain: '' };
    const q = new URLSearchParams({ format: 'json', q_track: c.title, q_artist: c.artist, apikey: key });
    const { json } = await httpGet('https://api.musixmatch.com/ws/1.1/matcher.lyrics.get?' + q.toString(), 512 * 1024, true, 12000);
    const lyr = json && json.message && json.message.body && json.message.body.lyrics;
    if (!lyr || lyr.instrumental) return { synced: [], plain: '' };
    return plainLyrics(lyr.lyrics_body, 'Musixmatch');
}
async function fetchLyricsLyricFind(m, c) {
    const searchKey = mediaSettings.lyricfindSearchKey || process.env.LYRICFIND_SEARCH_KEY || '';
    const displayKey = mediaSettings.lyricfindDisplayKey || process.env.LYRICFIND_DISPLAY_KEY || '';
    if (!searchKey || !displayKey || !c.artist) return { synced: [], plain: '' };
    const sq = new URLSearchParams({ apikey: searchKey, reqtype: 'default', output: 'json', trackname: c.title, artistname: c.artist });
    if (m.album) sq.set('albumname', m.album);
    const { json: found } = await httpGet('https://api.lyricfind.com/search.do?' + sq.toString(), 512 * 1024, true, 12000);
    const tracks = (found && (found.tracks || found.track || found.results)) || [];
    const list = Array.isArray(tracks) ? tracks : [tracks];
    const best = list.find(t => normText(t.title || t.trackname || t.name) === normText(c.title)) || list[0];
    const trackId = best && (best.id || best.trackid || best.trackId || best.lfid);
    if (!trackId) return { synced: [], plain: '' };
    const dq = new URLSearchParams({ apikey: displayKey, reqtype: 'default', output: 'json', trackid: String(trackId) });
    const { json: got } = await httpGet('https://api.lyricfind.com/lyric.do?' + dq.toString(), 512 * 1024, true, 12000);
    const track = (got && (got.track || got)) || {};
    return plainLyrics(track.lyrics || track.lyric || '', 'LyricFind');
}
// LRCLIBで無かった時だけ Musixmatch → LyricFind
async function fetchLyrics(m) {
    const lrclib = await fetchLyricsLrclib(m).catch(() => ({ synced: [], plain: '' }));
    if (lrclib.synced.length || lrclib.plain) return lrclib;
    const c = cleanTitleArtist(m);
    const mm = await fetchLyricsMusixmatch(m, c).catch(() => ({ synced: [], plain: '' }));
    if (mm.plain) return mm;
    return fetchLyricsLyricFind(m, c).catch(() => ({ synced: [], plain: '' }));
}

async function pollGpu() {
    if (!si) return;
    try {
        const g = await si.graphics();
        const c = (g.controllers || []).find(x => x.utilizationGpu != null) || (g.controllers || [])[0];
        if (!c) {
            latest.gpu = { available: false, timestamp: Date.now() };
        } else {
            latest.gpu = {
                available: c.utilizationGpu != null,
                model: c.model || '',
                usage: c.utilizationGpu != null ? c.utilizationGpu : -1,
                temp: c.temperatureGpu != null ? c.temperatureGpu : -1,
                vramUsed: c.memoryUsed != null ? c.memoryUsed : -1,
                vramTotal: c.memoryTotal != null ? c.memoryTotal : -1,
                timestamp: Date.now(),
            };
        }
        emit('gpu');
    } catch (e) { debug('[Info] GPU取得失敗: ' + e.message); }
}

async function pollBattery() {
    if (!si) return;
    try {
        const b = await si.battery();
        latest.battery = {
            hasBattery: !!b.hasBattery,
            percent: b.percent != null ? b.percent : -1,
            isCharging: !!b.isCharging,
            timeRemaining: b.timeRemaining != null ? b.timeRemaining : -1,
            timestamp: Date.now(),
        };
        emit('battery');
    } catch (e) { debug('[Info] バッテリー取得失敗: ' + e.message); }
}

async function pollCpu() {
    if (!si) return;
    try {
        const load = await si.currentLoad();
        latest.cpu = {
            usage: Math.round(load.currentLoad * 10) / 10,
            user: Math.round(load.currentLoadUser * 10) / 10,
            system: Math.round(load.currentLoadSystem * 10) / 10,
            idle: Math.round(load.currentLoadIdle * 10) / 10,
            cores: load.cpus ? load.cpus.length : 0,
            perCore: load.cpus ? load.cpus.map(c => Math.round(c.load * 10) / 10) : [],
            timestamp: Date.now(),
        };
        emit('cpu');
    } catch (e) { debug('[Info] CPU取得失敗: ' + e.message); }
}

async function pollMem() {
    if (!si) return;
    try {
        const m = await si.mem();
        latest.mem = {
            total: m.total,
            used: m.active,
            free: m.available,
            usagePercent: Math.round((m.active / m.total) * 1000) / 10,
            swapTotal: m.swaptotal,
            swapUsed: m.swapused,
            timestamp: Date.now(),
        };
        emit('mem');
    } catch (e) { debug('[Info] メモリ取得失敗: ' + e.message); }
}

async function pollNet() {
    if (!si) return;
    try {
        const stats = await si.networkStats();
        const now = Date.now();
        let totalRx = 0, totalTx = 0;
        const ifaces = stats.map(s => {
            totalRx += s.rx_bytes || 0;
            totalTx += s.tx_bytes || 0;
            return {
                iface: s.iface,
                operstate: s.operstate,
                rxBytes: s.rx_bytes,
                txBytes: s.tx_bytes,
                rxSec: s.rx_sec || 0,
                txSec: s.tx_sec || 0,
                rxSecFormatted: formatBytes(s.rx_sec || 0) + '/s',
                txSecFormatted: formatBytes(s.tx_sec || 0) + '/s',
            };
        });
        let rxSecTotal = 0, txSecTotal = 0;
        if (lastNetCounters && now > lastNetTime) {
            const dt = (now - lastNetTime) / 1000;
            rxSecTotal = (totalRx - lastNetCounters.rx) / dt;
            txSecTotal = (totalTx - lastNetCounters.tx) / dt;
            if (rxSecTotal < 0) rxSecTotal = 0;
            if (txSecTotal < 0) txSecTotal = 0;
        }
        lastNetCounters = { rx: totalRx, tx: totalTx };
        lastNetTime = now;
        latest.net = {
            interfaces: ifaces,
            totalRxSec: Math.round(rxSecTotal),
            totalTxSec: Math.round(txSecTotal),
            totalRxSecFormatted: formatBytes(rxSecTotal) + '/s',
            totalTxSecFormatted: formatBytes(txSecTotal) + '/s',
            timestamp: now,
        };
        emit('net');
    } catch (e) { debug('[Info] ネットワーク取得失敗: ' + e.message); }
}

let dynamicTickBusy = false;
async function pollDynamic() {
    if (dynamicTickBusy) return;
    dynamicTickBusy = true;
    try {
        if (needed('cpu')) await pollCpu();
        if (needed('mem')) await pollMem();
        if (needed('net')) await pollNet();
    } finally {
        dynamicTickBusy = false;
    }
}

function formatBytes(bytes) {
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    if (bytes < 1024 * 1024 * 1024) return (bytes / 1024 / 1024).toFixed(1) + ' MB';
    return (bytes / 1024 / 1024 / 1024).toFixed(2) + ' GB';
}

let lastWmiTryAt = 0;
let wmiFailCount = 0;

function getCpuTempWmi() {
    return new Promise((resolve) => {
        const psCmd = 'powershell -NoProfile -Command "Get-CimInstance -Namespace root/WMI -ClassName MSAcpi_ThermalZoneTemperature -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty CurrentTemperature"';
        exec(psCmd, { timeout: 4000, encoding: 'utf8' }, (err, stdout) => {
            if (err || !stdout) return resolve(null);
            const val = parseFloat(String(stdout).trim());
            if (isNaN(val) || val <= 0) return resolve(null);
            const celsius = val / 10 - 273.15;
            if (celsius < -50 || celsius > 200) return resolve(null);
            resolve(Math.round(celsius * 10) / 10);
        });
    });
}

async function pollCpuTemp() {
    try {
        // si が無くても WMI フォールバックだけは試す
        const t = si ? await si.cpuTemperature() : { main: null, cores: [], max: null };
        let main = t.main != null ? Math.round(t.main * 10) / 10 : null;

        if ((main == null || main < 0) && process.platform === 'win32') {
            const now = Date.now();
            const wmiInterval = wmiFailCount >= 3 ? 300000 : 60000;
            if (now - lastWmiTryAt >= wmiInterval) {
                lastWmiTryAt = now;
                const wmiTemp = await getCpuTempWmi();
                if (wmiTemp != null) {
                    main = wmiTemp;
                    wmiFailCount = 0;
                } else {
                    wmiFailCount++;
                }
            } else if (latest.cpu_temp && latest.cpu_temp.main != null) {
                main = latest.cpu_temp.main;
            }
        }

        latest.cpu_temp = {
            main: main,
            cores: Array.isArray(t.cores) ? t.cores : [],
            max: t.max != null ? t.max : null,
            timestamp: Date.now(),
        };
        emit('cpu_temp');
    } catch (e) { debug('[Info] 温度取得失敗: ' + e.message); }
}

async function pollDisk() {
    if (!si) return;
    try {
        const fsList = await si.fsSize();
        const disks = fsList.map(d => ({
            fs: d.fs,
            mount: d.mount,
            type: d.type,
            total: d.size,
            used: d.used,
            available: d.available,
            usagePercent: d.size > 0 ? Math.round((d.used / d.size) * 1000) / 10 : 0,
        }));
        latest.disk = { disks, timestamp: Date.now() };
        emit('disk');
    } catch (e) { debug('[Info] ディスク取得失敗: ' + e.message); }
}

let obsFailCount = 0;
let obsTimer = null;
let obsPolling = false;

async function pollObs() {
    if (obsPolling) return;
    obsPolling = true;
    try { await pollObsInner(); } finally { obsPolling = false; }
}

async function pollObsInner() {
    try {
        if (!obsClient) {
            if (!OBSWebSocket) return;
            obsClient = new OBSWebSocket();
            obsClient.on('ConnectionClosed', () => { obsConnected = false; });
        }
        if (!obsConnected) {
            await obsClient.connect(obsConfig.url, obsConfig.password || '');
            obsConnected = true;
        }
        const stats = await obsClient.call('GetStats');
        obsFailCount = 0;
        latest.obs = {
            connected: true,
            cpuUsage: stats.cpuUsage,
            memoryUsage: stats.memoryUsage,
            availableDiskSpace: stats.availableDiskSpace,
            activeFps: stats.activeFps,
            averageFrameRenderTime: stats.averageFrameRenderTime,
            renderSkippedFrames: stats.renderSkippedFrames,
            renderTotalFrames: stats.renderTotalFrames,
            outputSkippedFrames: stats.outputSkippedFrames,
            outputTotalFrames: stats.outputTotalFrames,
            timestamp: Date.now(),
        };
        emit('obs');
    } catch (e) {
        obsConnected = false;
        obsFailCount++;
        latest.obs = { connected: false, error: e.message, timestamp: Date.now() };
        emit('obs');
    }
    scheduleObs();
}

function scheduleObs() {
    if (!running || !needed('obs')) return;
    if (obsTimer) clearTimeout(obsTimer);
    const interval = obsFailCount >= 2 ? 15000 : 3000;
    obsTimer = setTimeout(pollObs, interval);
    timers.push(obsTimer);
}

async function pollWeb() {
    if (webTargets.length === 0) {
        // URL未設定のWebタイルが「待機中」のままにならないよう空でも送る
        latest.web = { targets: [], timestamp: Date.now() };
        emit('web');
        return;
    }
    const now = Date.now();
    const results = await Promise.all(webTargets.map(async (target) => {
        const key = `${target.id || ''}|${target.url || ''}`;
        const intervalMs = Math.max(10, Math.min(3600,
            Number(target.intervalSec) || 30)) * 1000;
        const cached = webLastCheck.get(key);
        if (cached && now - cached.at < intervalMs) return cached.result;
        const result = await checkWebTarget(target);
        webLastCheck.set(key, { at: Date.now(), result });
        return result;
    }));
    // 消えた対象のキャッシュは捨てる（メモリ据え置き）
    const liveKeys = new Set(webTargets.map(t => `${t.id || ''}|${t.url || ''}`));
    for (const k of [...webLastCheck.keys()]) {
        if (!liveKeys.has(k)) webLastCheck.delete(k);
    }
    latest.web = { targets: results, timestamp: Date.now() };
    emit('web');
}

function webPollMs() {
    if (webTargets.length === 0) return 30000;
    const minSec = Math.min(...webTargets.map(t =>
        Math.max(10, Math.min(3600, Number(t.intervalSec) || 30))));
    return minSec * 1000;
}

function checkWebTarget(target) {
    return new Promise((resolve) => {
        const started = Date.now();
        let lib;
        try {
            const u = new URL(target.url);
            lib = u.protocol === 'https:' ? https : http;
        } catch (e) {
            return resolve({
                id: target.id, label: target.label, url: target.url,
                ok: false, status: 0, latency: 0, error: 'Invalid URL',
            });
        }
        const req = lib.request(target.url, {
            method: target.method || 'GET',
            timeout: 5000,
        }, (res) => {
            const latency = Date.now() - started;
            const ok = target.expectStatus
                ? res.statusCode === target.expectStatus
                : (res.statusCode >= 200 && res.statusCode < 400);
            res.resume();
            resolve({
                id: target.id, label: target.label, url: target.url,
                ok, status: res.statusCode, latency,
            });
        });
        req.on('error', (e) => {
            resolve({
                id: target.id, label: target.label, url: target.url,
                ok: false, status: 0, latency: Date.now() - started, error: e.message,
            });
        });
        req.on('timeout', () => {
            req.destroy();
            resolve({
                id: target.id, label: target.label, url: target.url,
                ok: false, status: 0, latency: 5000, error: 'Timeout',
            });
        });
        req.end();
    });
}

function setWebTargets(targets) {
    const prevPollMs = webPollMs();
    webTargets = Array.isArray(targets) ? targets : [];
    if (running && needed('web')) {
        // 間隔が変わったらタイマーを張り替える。対象変更だけなら即1回確認する
        // （URLが変わった対象はキャッシュに無いので即チェックされる）。
        if (webPollMs() !== prevPollMs) restartTimers();
        else pollWeb();
    }
}

function pollClock() {
    const d = new Date();
    latest.clock = {
        epoch: d.getTime(),
        iso: d.toISOString(),
        time: `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`,
        date: `${d.getFullYear()}/${pad(d.getMonth() + 1)}/${pad(d.getDate())}`,
        dayOfWeek: ['日', '月', '火', '水', '木', '金', '土'][d.getDay()],
        timestamp: Date.now(),
    };
    emit('clock');
}

function pad(n) { return String(n).padStart(2, '0'); }

// ============================================================
// ★ v0.8 新ソース: weather(Open-Meteo) / api(任意JSON) /
// uptime / process(tasklist)。ボタン単位設定は server が集約して渡す。
// ============================================================
let tileConfigs = { weather: null, apiTiles: [], processTiles: [], settings: {} };
let lastWeatherFetchAt = 0;
const apiCache = new Map(); // url -> {at, json, error}
let lastProcessFetchAt = 0;

function setTileConfigs(cfg) {
    if (!cfg) return;
    tileConfigs = {
        weather: cfg.weather || null,
        apiTiles: Array.isArray(cfg.apiTiles) ? cfg.apiTiles : [],
        processTiles: Array.isArray(cfg.processTiles) ? cfg.processTiles : [],
        settings: cfg.settings || {},
    };
    mediaSettings = {
        artworkEnabled: tileConfigs.settings.artworkEnabled !== false,
        lyricsEnabled: tileConfigs.settings.lyricsEnabled !== false,
        musixmatchApiKey: String(tileConfigs.settings.musixmatchApiKey || ''),
        lyricfindSearchKey: String(tileConfigs.settings.lyricfindSearchKey || ''),
        lyricfindDisplayKey: String(tileConfigs.settings.lyricfindDisplayKey || ''),
    };
    ensureMediaExtras();
    if (running) {
        if (needed('weather')) pollWeather(true);
        if (needed('api')) pollApi();
        if (needed('process')) pollProcess(true);
        if (needed('uptime')) pollUptime();
    }
}

const WEATHER_LABELS = {
    0: '快晴', 1: '晴れ', 2: '一部曇り', 3: '曇り', 45: '霧', 48: '霧',
    51: '霧雨', 53: '霧雨', 55: '霧雨', 56: '着氷性の霧雨', 57: '着氷性の霧雨',
    61: '小雨', 63: '雨', 65: '大雨', 66: '着氷性の雨', 67: '着氷性の雨',
    71: '小雪', 73: '雪', 75: '大雪', 77: '雪粒',
    80: 'にわか雨', 81: 'にわか雨', 82: '激しいにわか雨',
    85: 'にわか雪', 86: 'にわか雪', 95: '雷雨', 96: '雷雨(雹)', 99: '雷雨(雹)',
};

async function pollWeather(force) {
    const w = tileConfigs.weather;
    if (!w || typeof w.lat !== 'number' || typeof w.lon !== 'number') {
        const place = (w && w.place) || '';
        if (latest.weather && !latest.weather.available && latest.weather.place === place) return;
        latest.weather = { available: false, place, updatedAt: Date.now(), timestamp: Date.now() };
        emit('weather');
        return;
    }
    const now = Date.now();
    if (!force && now - lastWeatherFetchAt < 15 * 60 * 1000) return;
    if (force && now - lastWeatherFetchAt < 60 * 1000 && latest.weather) return;
    lastWeatherFetchAt = now;
    try {
        const url = 'https://api.open-meteo.com/v1/forecast?latitude=' + w.lat +
            '&longitude=' + w.lon +
            '&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m&timezone=auto';
        const { json } = await httpGet(url, 128 * 1024, true);
        const cur = (json && json.current) || {};
        latest.weather = {
            available: true,
            tempC: cur.temperature_2m != null ? cur.temperature_2m : null,
            feelsC: cur.apparent_temperature != null ? cur.apparent_temperature : null,
            humidity: cur.relative_humidity_2m != null ? cur.relative_humidity_2m : null,
            windKmh: cur.wind_speed_10m != null ? cur.wind_speed_10m : null,
            code: cur.weather_code != null ? cur.weather_code : -1,
            label: WEATHER_LABELS[cur.weather_code] || '',
            place: w.place || '',
            updatedAt: Date.now(),
            timestamp: Date.now(),
        };
    } catch (e) {
        latest.weather = Object.assign({}, latest.weather || {}, {
            available: !!(latest.weather && latest.weather.available),
            error: e.message, updatedAt: Date.now(), timestamp: Date.now(),
        });
        debug('[Info] 天気取得失敗: ' + e.message);
    }
    emit('weather');
}

function extractJsonPath(obj, pathStr) {
    if (!pathStr) return obj;
    let cur = obj;
    for (const part of String(pathStr).split('.')) {
        if (cur == null) return undefined;
        cur = cur[part];
    }
    return cur;
}

async function pollApi(force) {
    const tiles = tileConfigs.apiTiles;
    if (!tiles.length) {
        latest.api = { available: false, text: '', value: null, items: {}, updatedAt: Date.now(), error: '', timestamp: Date.now() };
        emit('api');
        return;
    }
    const now = Date.now();
    // 同一URLは1回だけ取得して共有。間隔はタイル設定の最小値（下限30秒）
    const byUrl = new Map();
    for (const t of tiles) {
        const intervalMs = Math.max(30, t.intervalSec || 60) * 1000;
        if (!byUrl.has(t.url) || intervalMs < byUrl.get(t.url)) byUrl.set(t.url, intervalMs);
    }
    await Promise.all([...byUrl.entries()].map(async ([url, intervalMs]) => {
        const cached = apiCache.get(url);
        if (!force && cached && now - cached.at < intervalMs) return;
        try {
            const { json } = await httpGet(url, 256 * 1024, true);
            apiCache.set(url, { at: Date.now(), json, error: '' });
        } catch (e) {
            apiCache.set(url, { at: Date.now(), json: cached ? cached.json : null, error: e.message });
        }
    }));
    // キャッシュ上限（URLが増え続けてもメモリを食わない）
    while (apiCache.size > 32) apiCache.delete(apiCache.keys().next().value);

    const items = {};
    for (const t of tiles) {
        const cached = apiCache.get(t.url);
        let value = null, text = '', error = '';
        if (cached) {
            error = cached.error || '';
            if (cached.json != null) {
                value = extractJsonPath(cached.json, t.path);
                if (value === undefined) { value = null; error = error || 'パスが見つかりません'; }
                text = (value !== null && typeof value === 'object')
                    ? JSON.stringify(value).slice(0, 200) : String(value == null ? '' : value).slice(0, 200);
            }
        }
        items[t.id] = { available: value !== null, text, value, updatedAt: cached ? cached.at : now, error };
    }
    const first = tiles.length ? items[tiles[0].id] : null;
    latest.api = {
        available: !!(first && first.available),
        text: first ? first.text : '',
        value: first ? first.value : null,
        error: first ? first.error : '',
        items,
        updatedAt: Math.max(0, ...Object.values(items).map(i => i.updatedAt || 0)),
        timestamp: now,
    };
    emit('api');
}

function pollUptime() {
    const sec = Math.floor(os.uptime());
    const d = Math.floor(sec / 86400), h = Math.floor((sec % 86400) / 3600),
        mi = Math.floor((sec % 3600) / 60);
    const text = d > 0 ? `${d}日 ${h}時間` : h > 0 ? `${h}時間 ${mi}分` : `${mi}分`;
    latest.uptime = { sec, text, timestamp: Date.now() };
    emit('uptime');
}

function pollProcess(force) {
    const tiles = tileConfigs.processTiles;
    if (!tiles.length || process.platform !== 'win32') {
        const items = {};
        for (const t of tiles) items[t.id] = { running: false, name: t.name };
        latest.process = {
            running: false, name: tiles.length ? tiles[0].name : '',
            items, timestamp: Date.now(),
        };
        emit('process');
        return;
    }
    const now = Date.now();
    if (!force && now - lastProcessFetchAt < 55000) return;
    if (force && now - lastProcessFetchAt < 10000 && latest.process) return;
    lastProcessFetchAt = now;
    exec('tasklist /FO CSV /NH', { timeout: 8000, windowsHide: true, maxBuffer: 2 * 1024 * 1024 },
        (err, stdout) => {
            const names = new Set();
            if (!err && stdout) {
                for (const line of String(stdout).split(/\r?\n/)) {
                    const mm = line.match(/^"([^"]+)"/);
                    if (mm) names.add(mm[1].toLowerCase().replace(/\.exe$/, ''));
                }
            }
            const items = {};
            for (const t of tiles) {
                const key = String(t.name).toLowerCase().replace(/\.exe$/, '');
                items[t.id] = { running: names.has(key), name: t.name };
            }
            const first = tiles.length ? items[tiles[0].id] : null;
            latest.process = {
                running: !!(first && first.running),
                name: first ? first.name : '',
                items, timestamp: Date.now(),
            };
            emit('process');
        });
}

function setNeededSources(sources) {
    if (!Array.isArray(sources)) return;
    const next = new Set(sources.filter(s => typeof s === 'string' && s.length > 0));
    const changed = neededSources === null
        || next.size !== neededSources.size
        || [...next].some(s => !neededSources.has(s));
    neededSources = next;
    if (changed && running) {
        debug('[Info] 必要ソース変更: ' + [...next].join(','));
        restartTimers();
    }
}

function restartTimers() {
    timers.forEach(t => { clearInterval(t); clearTimeout(t); });
    timers = [];
    obsTimer = null;
    if (!running) return;

    if (needed('cpu') || needed('mem') || needed('net')) {
        pollDynamic();
        timers.push(setInterval(pollDynamic, refreshMs));
    }
    if (needed('gpu')) {
        pollGpu();
        timers.push(setInterval(pollGpu, 15000));
    }
    if (needed('battery')) {
        pollBattery();
        timers.push(setInterval(pollBattery, 30000));
    }
    // ★ Windows連携ソースが必要な時だけ常駐ワーカーを起動する
    if (winHelper) {
        if (needed('volume') || needed('media') || needed('foreground')) {
            winHelper.start();
        } else {
            winHelper.stop();
        }
    }
    if (needed('disk')) {
        pollDisk();
        timers.push(setInterval(pollDisk, 30000));
    }
    if (needed('clock')) {
        pollClock();
        timers.push(setInterval(pollClock, 1000));
    }
    if (needed('cpu_temp')) {
        pollCpuTemp();
        timers.push(setInterval(pollCpuTemp, 10000));
    }
    if (needed('web')) {
        // 対象が空（URL未設定）でも1回送って「Web監視なし」を表示させる
        pollWeb();
        if (webTargets.length > 0) {
            timers.push(setInterval(pollWeb, webPollMs()));
        }
    }
    if (needed('obs')) {
        pollObs();
    }
    if (needed('weather')) {
        pollWeather(false);
        timers.push(setInterval(() => pollWeather(false), 15 * 60 * 1000));
    }
    if (needed('api')) {
        pollApi();
        timers.push(setInterval(pollApi, 30000));
    }
    if (needed('uptime')) {
        pollUptime();
        timers.push(setInterval(pollUptime, 30000));
    }
    if (needed('process')) {
        pollProcess(false);
        timers.push(setInterval(() => pollProcess(false), 60000));
    }
}

function startPolling() {
    running = true;
    restartTimers();
    console.log('[Info] ポーリング開始 (対象: ' +
        (neededSources === null ? 'all' : ([...neededSources].join(',') || 'なし')) + ')');
}

function stopPolling() {
    running = false;
    if (winHelper) {
        try { winHelper.stop(); } catch (_) {}
    }
    timers.forEach(t => { clearInterval(t); clearTimeout(t); });
    timers = [];
    obsTimer = null;
}

function getLatest() {
    if (winHelper) {
        try {
            const w = winHelper.getLatest();
            for (const k of ['volume', 'foreground']) {
                if (w[k]) latest[k] = w[k];
            }
            // media はアート/歌詞付きの latest を優先（スナップショットで渡す）
            if (w.media && (!latest.media || trackKeyOf(w.media) !== currentTrackKey)) {
                onMediaUpdate(w.media);
            }
        } catch (_) {}
    }
    // ★ 接続直後の info_snapshot でも古い位置を送らない（歌詞巻き戻り防止）
    if (latest.media) advanceMediaPosition(latest.media);
    return latest;
}

// 操作直後の即時再取得（次のポーリング周期を待たない）
function refreshNow(key) {
    try {
        if (key === 'media' || key === 'volume' || key === 'foreground' || key === 'win') {
            if (winHelper && winHelper.refreshNow) return winHelper.refreshNow();
            return Promise.resolve(false);
        }
        if (key === 'obs') { if (needed('obs')) pollObs(); return Promise.resolve(true); }
        if (key === 'weather') { pollWeather(true); return Promise.resolve(true); }
        if (key === 'api') { pollApi(true); return Promise.resolve(true); }
        if (key === 'uptime') { pollUptime(); return Promise.resolve(true); }
        if (key === 'process') { pollProcess(true); return Promise.resolve(true); }
        if (key === 'web') { pollWeb(); return Promise.resolve(true); }
    } catch (_) {}
    return Promise.resolve(false);
}

function setObsConfig(cfg) {
    if (cfg) {
        if (typeof cfg.url === 'string') obsConfig.url = cfg.url;
        if (typeof cfg.password === 'string') obsConfig.password = cfg.password;
    }
}

function setExternalMedia(state) {
    externalMediaAt = Date.now();
    onMediaUpdate(Object.assign({}, state, { positionAt: Date.now() }));
}

module.exports = {
    setExternalMedia,
    startPolling,
    stopPolling,
    getLatest,
    setOnUpdate,
    setOnDebug,
    setWebTargets,
    setObsConfig,
    setNeededSources,
    setRefreshMs,
    setTileConfigs,
    refreshNow,
    ensureMediaExtras,
    // テスト用（歌詞パース・アート/歌詞取得の単体確認）
    _test: { parseSyncedLyrics, fetchArtwork, fetchLyrics, extractJsonPath, httpGet,
             advanceMediaPosition, sendMediaExtras,
             seedMedia: (m) => { latest.media = m; },
             getMedia: () => latest.media },
};
