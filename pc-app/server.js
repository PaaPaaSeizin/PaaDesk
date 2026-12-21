// server.js (v0.8)
// プロトコル: hello/welcome, ping/pong, layout rev+hash+appearance+settings,
// press seq 重複排除, ack error/ms/state, toggle 状態保持。
// 旧アプリ互換: hello 無しでも接続直後に layout + info_snapshot を送り、
// pong を返さない旧アプリは切断しない。
const net = require('net');
const { exec } = require('child_process');
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
let OBSWebSocket = null;
try { OBSWebSocket = require('obs-websocket-js').default; } catch (e) {}

const infoProvider = require('./infoProvider');
// ★ ytBridge は別ファイルにするとビルド対象漏れで起動不能になるため server.js 内蔵
const ytBridge = (() => {
// ytBridge.js — ブラウザ拡張(YouTube/YouTube Music)との連携
// 127.0.0.1:8766 のみ。拡張からの状態受信と、スマホ操作のコマンド配布。
const http = require('http');

let latestState = null;
let latestAt = 0;
let commands = [];
let seq = 0;
let onState = null;
let onList = null;
let started = false;

function isActive() {
  // 裏タブでも切れにくいよう10秒（backgroundが2秒ごとに状態要求する）
  return !!(latestState && latestState.available && Date.now() - latestAt < 10000);
}
function setListListener(cb) { onList = cb; }
function sendCommand(action, value) {
  if (!isActive()) return false;
  commands.push({ seq: ++seq, action, value });
  if (commands.length > 20) commands = commands.slice(-20);
  return true;
}
function start(cb, listCb) {
  if (started) { if (listCb) onList = listCb; return; }
  started = true;
  onState = cb;
  if (listCb) onList = listCb;
  const server = http.createServer((req, res) => {
    const origin = req.headers.origin || '';
    const fromExt = origin.startsWith('chrome-extension://') ||
      origin.startsWith('moz-extension://') || req.headers['x-paadesk'] === '1';
    if (!fromExt) { res.writeHead(403); res.end(); return; }
    if (req.method === 'POST' && req.url === '/yt/state') {
      let body = '';
      req.on('data', c => { body += c; if (body.length > 512 * 1024) req.destroy(); });
      req.on('end', () => {
        try {
          const s = JSON.parse(body);
          if (s && s.title) {
            latestState = s; latestAt = Date.now();
            if (onState) { try { onState(s); } catch (_) {} }
          }
        } catch (_) {}
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end('{"ok":true}');
      });
      return;
    }
    if (req.method === 'POST' && req.url === '/yt/list') {
      let body = '';
      req.on('data', c => { body += c; if (body.length > 2 * 1024 * 1024) req.destroy(); });
      req.on('end', () => {
        try {
          const data = JSON.parse(body);
          if (data && onList) { try { onList(data); } catch (_) {} }
        } catch (_) {}
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end('{"ok":true}');
      });
      return;
    }
    if (req.method === 'GET' && req.url.startsWith('/yt/commands')) {
      const after = Number(new URL(req.url, 'http://127.0.0.1').searchParams.get('after')) || 0;
      const out = commands.filter(c => c.seq > after);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ seq, commands: out }));
      return;
    }
    res.writeHead(404); res.end();
  });
  server.on('error', e => console.warn('[YT] 拡張連携サーバー:', e.message));
  server.listen(8766, '127.0.0.1', () => console.log('[YT] 拡張連携 待受 127.0.0.1:8766'));
}
return { start, isActive, sendCommand, setListListener, getState: () => latestState };

})();


let winHelper = null;
try { winHelper = require('./winHelper'); } catch (e) {}

const VERSION = '2.0.0';

let infoForwardCallback = null;
function setInfoListener(cb) { infoForwardCallback = cb; }
let statusCallback = null;
function setStatusListener(cb) { statusCallback = cb; }
function emitStatus() {
    if (!statusCallback) return;
    try { statusCallback(getConnectionStatus()); } catch (_) {}
}

// timestamp / positionAt を除いた値が前回と同じなら送らない
const lastInfoSent = {};
function infoChanged(key, data) {
    try {
        const copy = Object.assign({}, data);
        delete copy.timestamp;
        delete copy.positionAt;
        const s = JSON.stringify(copy);
        if (lastInfoSent[key] === s) return false;
        lastInfoSent[key] = s;
        return true;
    } catch (_) { return true; }
}

infoProvider.setOnUpdate((key, data) => {
    if (!infoChanged(key, data)) return;
    broadcast({ type: 'info', key, data });
    if (infoForwardCallback) {
        try { infoForwardCallback(key, data); } catch (_) {}
    }
});
infoProvider.setOnDebug((msg) => { console.log(msg); });

let clients = [];
let config = { pages: [] };
let obs = OBSWebSocket ? new OBSWebSocket() : null;
let obsConnected = false;
let layoutRev = 0;
let layoutHash = '';
const toggleStates = {}; // stateKey -> bool（メモリ保持のみ。再起動でリセット）

// ============================================================
// appearance / settings 既定値（旧 config でもそのまま動く）
// ============================================================
const DEFAULT_APPEARANCE = {
    theme: 'midnight', accent: '#5b8cff', bgColor: '#0b0e14', bgColor2: '#141a26',
    bgGradientAngle: 135, bgBlur: 0, bgDim: 0, bgVignette: 0,
    tileGap: 10, pagePadding: 12, tileRadius: 14, tileBorderWidth: 1,
    tileBorderColor: '#ffffff22', tileShadow: 0, tileOpacity: 100,
    labelSize: 11, labelWeight: 600, labelAlign: 'center', labelPosition: 'bottom',
    iconScale: 100, pressStyle: 'scale', pressScale: 94,
    pageTransition: 'slide', indicator: 'dots', fontFamily: 'system',
    showPageName: false, statusStyle: 'dot', progressHeight: 4, progressWidth: 100,
};
const DEFAULT_SETTINGS = {
    confirmDangerous: true, autoReturnPageSec: 0, homePage: 0, haptics: true,
    artworkEnabled: true, lyricsEnabled: true, artworkBlur: 12, artworkDim: 45, lyricsOffsetMs: 0,
    musixmatchApiKey: '', lyricfindSearchKey: '', lyricfindDisplayKey: '',
};
function clampInt(v, min, max, def) {
    const n = Number(v);
    return Number.isFinite(n) ? Math.max(min, Math.min(max, Math.round(n))) : def;
}
function appearanceOf(cfg) {
    const a = Object.assign({}, DEFAULT_APPEARANCE,
        (cfg && cfg.appearance && typeof cfg.appearance === 'object') ? cfg.appearance : {});
    a.progressHeight = clampInt(a.progressHeight, 2, 20, DEFAULT_APPEARANCE.progressHeight);
    a.progressWidth = clampInt(a.progressWidth, 30, 100, DEFAULT_APPEARANCE.progressWidth);
    // 全体タイル不透明度は従来どおり 0〜100（0=全タイル完全透明）
    a.tileOpacity = clampInt(a.tileOpacity, 0, 100, DEFAULT_APPEARANCE.tileOpacity);
    return a;
}
// ★ opacity 新仕様（-1=全体 / 0=完全透明 / 1〜100）の移行ガード。
//   通常は main.js normalizeConfig が移行済みだが、未移行configが直接
//   渡されても「settings.opacityV2=true なのに旧解釈の 0 が残る」状態で
//   スマホへ送らないよう、送信前にここでも 0→-1 へ寄せる。
function migrateOpacityV2(cfg) {
    if (!cfg || typeof cfg !== 'object' || cfg.opacityV2 === true) return cfg;
    for (const page of (Array.isArray(cfg.pages) ? cfg.pages : [])) {
        for (const b of ((page && Array.isArray(page.buttons)) ? page.buttons : [])) {
            if (b && typeof b === 'object' && b.opacity === 0) b.opacity = -1;
        }
    }
    cfg.opacityV2 = true;
    return cfg;
}
function settingsOf(cfg) {
    const s = Object.assign({}, DEFAULT_SETTINGS,
        (cfg && cfg.settings && typeof cfg.settings === 'object') ? cfg.settings : {});
    s.lyricsOffsetMs = clampInt(s.lyricsOffsetMs, -2000, 2000, DEFAULT_SETTINGS.lyricsOffsetMs);
    delete s.musixmatchApiKey; delete s.lyricfindSearchKey; delete s.lyricfindDisplayKey;
    // ★ スマホへ「opacity は新解釈（-1=全体 / 0=完全透明）」と明示する。
    //   この印が無い旧PCからの layout では、アプリ側が旧解釈（0=全体）で
    //   読むため、アプリだけ先に更新しても全タイルが消えない。
    s.opacityV2 = true;
    return s;
}

function buildLayout(cfg, force) {
    const target = migrateOpacityV2(cfg || config);
    return {
        type: 'layout',
        rev: layoutRev,
        hash: layoutHash,
        pages: target.pages || [],
        appearance: appearanceOf(target),
        settings: settingsOf(target),
        toggleStates: Object.assign({}, toggleStates),
        force: !!force,
    };
}

function computeLayoutHash(cfg) {
    const payload = JSON.stringify({
        pages: cfg.pages || [],
        appearance: appearanceOf(cfg),
        settings: settingsOf(cfg),
        toggleStates,
    });
    return crypto.createHash('sha1').update(payload).digest('hex').slice(0, 12);
}

function setConfig(newConfig) {
    config = migrateOpacityV2(newConfig) || { pages: [] };
    const h = computeLayoutHash(config);
    if (h !== layoutHash) { layoutHash = h; layoutRev++; }
    console.log(`[Config] 更新: pages=${config.pages ? config.pages.length : 0} rev=${layoutRev} hash=${layoutHash}`);

    try {
        const needed = new Set();
        const apiTiles = [];
        const processTiles = [];
        const webTiles = [];
        for (const page of (config.pages || [])) {
            for (const b of ((page && page.buttons) || [])) {
                if (!b) continue;
                // メディア操作ボタン／ポップアップ用に media 情報も取得する
                const acts = [b.action, b.longAction];
                if (acts.some(a => a && a.type === 'media')) needed.add('media');
                if (b.tileType !== 'info') continue;
                const src = b.infoSource || 'cpu';
                needed.add(src);
                if (src === 'lyrics') needed.add('media');
                if (src === 'api' && b.infoApiUrl) {
                    apiTiles.push({
                        id: b.id, url: b.infoApiUrl, path: b.infoApiPath || '',
                        intervalSec: Math.max(30, Number(b.infoApiIntervalSec) || 60),
                    });
                }
                if (src === 'process' && b.infoProcessName) {
                    processTiles.push({ id: b.id, name: String(b.infoProcessName) });
                }
                // Web監視タイル: UI はボタン側 infoWebUrl に保存するので、
                // ここで監視対象へ変換する（これが無いと絶対に動かなかった）
                if (src === 'web' && typeof b.infoWebUrl === 'string' && b.infoWebUrl.trim()) {
                    const intervalRaw = Number(
                        b.infoWebIntervalSec != null ? b.infoWebIntervalSec : b.infoIntervalSec);
                    webTiles.push({
                        id: b.id,
                        label: b.infoLabel || 'Web',
                        url: b.infoWebUrl.trim(),
                        intervalSec: Number.isFinite(intervalRaw) && intervalRaw > 0
                            ? Math.max(10, Math.min(3600, intervalRaw)) : 30,
                    });
                }
            }
        }
        // 旧 config の config.info.webTargets も後方互換で併用する
        // （ボタン由来と id が重なるものはボタン側を優先）
        const legacyWeb = (config.info && Array.isArray(config.info.webTargets))
            ? config.info.webTargets.filter(t => t && t.url) : [];
        const webTargets = webTiles.concat(
            legacyWeb.filter(t => !webTiles.some(w => w.id && w.id === t.id)));
        if (webTargets.length > 0) needed.add('web');
        // ★ setWebTargets を setNeededSources より先に呼ぶ。
        //   逆順だと restartTimers 時点で対象が空のままで、
        //   Web監視の定期タイマーが開始されなかった。
        if (typeof infoProvider.setWebTargets === 'function') {
            infoProvider.setWebTargets(webTargets);
        }
        if (typeof infoProvider.setNeededSources === 'function') {
            infoProvider.setNeededSources([...needed]);
        }
        if (typeof infoProvider.setTileConfigs === 'function') {
            infoProvider.setTileConfigs({
                weather: (config.info && config.info.weather) || null,
                apiTiles,
                processTiles,
                settings: Object.assign({}, settingsOf(config), {
                    musixmatchApiKey: (config.settings || {}).musixmatchApiKey || '',
                    lyricfindSearchKey: (config.settings || {}).lyricfindSearchKey || '',
                    lyricfindDisplayKey: (config.settings || {}).lyricfindDisplayKey || '',
                }),
            });
        }
    } catch (_) {}

    try {
        if (typeof infoProvider.setRefreshMs === 'function' && config.info) {
            infoProvider.setRefreshMs(config.info.refreshMs);
        }
    } catch (_) {}

    if (config.info && config.info.obs) {
        infoProvider.setObsConfig(config.info.obs);
    }
}

function findButton(btnId, pageIndex) {
    if (!config || !Array.isArray(config.pages)) return null;
    const page = config.pages[pageIndex];
    if (!page || !Array.isArray(page.buttons)) return null;
    return page.buttons.find(b => b != null && b.id === btnId) || null;
}

async function ensureObs(action) {
    if (!obs) return false;
    if (!obsConnected) {
        const url = (action && action.url) || (config.info && config.info.obs && config.info.obs.url) || 'ws://localhost:4455';
        const password = (action && action.password) || (config.info && config.info.obs && config.info.obs.password) || '';
        try {
            await obs.connect(url, password);
            obsConnected = true;
            obs.on('ConnectionClosed', () => { obsConnected = false; });
        } catch (e) {
            console.error('[OBS] 接続失敗:', e.message || e);
            return false;
        }
    }
    return true;
}

// exec を Promise 化（失敗理由を ack.error に載せるため）
function execP(cmd, opts) {
    return new Promise((resolve) => {
        exec(cmd, Object.assign({ windowsHide: true }, opts || {}), (err, stdout, stderr) => {
            resolve({ ok: !err, error: err ? String((stderr || err.message || '')).trim().slice(0, 200) : '', stdout: stdout || '' });
        });
    });
}

function psQuote(s) { return "'" + String(s).replace(/'/g, "''") + "'"; }

// PowerShell を一時ファイル経由で実行（引用符地獄回避）
async function runPs(script, timeoutMs) {
    const psFile = path.join(os.tmpdir(), `paadesk_ps_${Date.now()}_${Math.random().toString(36).slice(2, 7)}.ps1`);
    try {
        fs.writeFileSync(psFile, '﻿' + script, 'utf8');
        const r = await execP(`powershell -NoProfile -ExecutionPolicy Bypass -File "${psFile}"`,
            { timeout: timeoutMs || 15000 });
        return r;
    } finally {
        setTimeout(() => { try { fs.unlinkSync(psFile); } catch (_) {} }, 1000);
    }
}

function result(ok, error, extra) {
    return Object.assign({ ok: !!ok, error: ok ? '' : (error || '実行に失敗しました') }, extra || {});
}

// ============================================================
// アクション実行。戻り値 {ok, error, state?}
// ============================================================
async function executeAction(action, depth = 0, ctx = {}) {
    if (!action || !action.type) return result(false, 'アクション未設定');
    try {
        switch (action.type) {
            case 'launch': {
                if (!action.path) return result(false, '起動パス未設定');
                if (action.admin) {
                    const argList = action.args ? ` -ArgumentList ${psQuote(action.args)}` : '';
                    const wd = action.cwd ? ` -WorkingDirectory ${psQuote(action.cwd)}` : '';
                    const r = await runPs(`Start-Process -FilePath ${psQuote(action.path)}${argList}${wd} -Verb RunAs`);
                    return result(r.ok, r.error || '管理者起動に失敗');
                }
                const r = await execP(`start "" "${action.path}"${action.args ? ' ' + action.args : ''}`,
                    action.cwd ? { cwd: action.cwd } : {});
                return result(r.ok, r.error || '起動に失敗');
            }
            case 'url': {
                if (!action.url) return result(false, 'URL未設定');
                if (!/^(https?|mailto):/i.test(action.url)) return result(false, '対応していないURLです');
                const r = await execP(`start "" "${String(action.url).replace(/"/g, '%22')}"`);
                return result(r.ok, r.error || 'URLを開けませんでした');
            }
            case 'folder': {
                if (!action.path) return result(false, 'フォルダ未設定');
                const r = await execP(`explorer "${action.path}"`);
                // explorer は成功時も終了コード1を返すことがある
                return result(true);
            }
            case 'clipboard': {
                if (typeof action.text !== 'string') return result(false, 'テキスト未設定');
                const tmpFile = path.join(os.tmpdir(), `paadesk_clip_${Date.now()}.txt`);
                fs.writeFileSync(tmpFile, action.text, 'utf8');
                let script = `$text = Get-Content -Path ${psQuote(tmpFile)} -Encoding UTF8 -Raw; Set-Clipboard -Value $text;`;
                if (action.paste) {
                    script = `Add-Type -AssemblyName System.Windows.Forms; ` + script +
                        ` Start-Sleep -Milliseconds 100; [System.Windows.Forms.SendKeys]::SendWait("^v");`;
                }
                const r = await runPs(script);
                setTimeout(() => { try { fs.unlinkSync(tmpFile); } catch (_) {} }, 1000);
                return result(r.ok, r.error || 'コピーに失敗');
            }
            case 'keys': {
                if (!winHelper) return result(false, 'Windows連携が使えません');
                const ok = await winHelper.sendKeys(action.keys);
                return result(ok, 'キー送信に失敗');
            }
            case 'text': {
                if (typeof action.text !== 'string' || action.text.length === 0) return result(false, 'テキスト未設定');
                const tmpFile = path.join(os.tmpdir(), `paadesk_text_${Date.now()}.txt`);
                fs.writeFileSync(tmpFile, action.text, 'utf8');
                const r = await runPs(
                    `Add-Type -AssemblyName System.Windows.Forms;` +
                    `$text = Get-Content -Path ${psQuote(tmpFile)} -Encoding UTF8 -Raw;` +
                    `Set-Clipboard -Value $text; Start-Sleep -Milliseconds 100;` +
                    `[System.Windows.Forms.SendKeys]::SendWait("^v");`);
                setTimeout(() => { try { fs.unlinkSync(tmpFile); } catch (_) {} }, 1000);
                return result(r.ok, r.error || 'テキスト入力に失敗');
            }
            case 'http': {
                if (!action.url) return result(false, 'URL未設定');
                return await httpAction(action);
            }
            case 'obs': {
                if (!await ensureObs(action)) return result(false, 'OBSに接続できません');
                try {
                    await obsAction(action);
                    return result(true);
                } catch (e) {
                    obsConnected = false;
                    return result(false, 'OBS: ' + String(e.message || e).slice(0, 120));
                }
            }
            case 'focus': {
                if (!winHelper) return result(false, 'Windows連携が使えません');
                const ok = await winHelper.focusWindow({ process: action.process || '', title: action.title || '' });
                return result(ok, 'ウィンドウが見つかりません');
            }
            case 'focusOrLaunch': {
                let focused = false;
                if (winHelper) focused = await winHelper.focusWindow({ process: action.process || '', title: action.title || '' });
                if (focused) return result(true);
                if (!action.path) return result(false, 'ウィンドウが見つからず起動パスも未設定');
                return executeAction({ type: 'launch', path: action.path, args: action.args, cwd: action.cwd, admin: action.admin }, depth + 1, ctx);
            }
            case 'volume': {
                if (!winHelper) return result(false, 'Windows連携が使えません');
                const ok = await winHelper.volumeAction(action);
                return result(ok, '音量操作に失敗');
            }
            case 'media': {
                const mode = action.mode || 'playpause';
                if (ytBridge.isActive()) {
                    return result(ytBridge.sendCommand(mode, action.value), 'YouTube拡張へ送れませんでした');
                }
                if (!winHelper) return result(false, 'Windows連携が使えません');
                let ok;
                if (mode === 'seekBy' || mode === 'seekTo' || mode === 'shuffle' ||
                    mode === 'repeat' || mode === 'volumeSet') {
                    ok = await winHelper.mediaControl(mode, action.value);
                } else {
                    ok = await winHelper.sendMediaKey(mode);
                }
                return result(ok, 'メディア操作に失敗（対応アプリが無い可能性）');
            }
            case 'window': {
                if (!winHelper || !winHelper.windowAction) return result(false, 'Windows連携が使えません');
                const ok = await winHelper.windowAction(action.op || '');
                return result(ok, 'ウィンドウ操作に失敗');
            }
            case 'system': {
                if (!winHelper || !winHelper.systemAction) return result(false, 'Windows連携が使えません');
                const ok = await winHelper.systemAction(action.op || '');
                return result(ok, 'システム操作に失敗');
            }
            case 'timer':
            case 'counter':
                // Android ローカル処理。PC は ack のみ
                return result(true);
            case 'toggle': {
                if (depth >= 3) return result(false, 'トグルが深すぎます');
                const key = action.stateKey || ctx.buttonId || 'toggle';
                const next = !toggleStates[key];
                const branch = next ? action.on : action.off;
                const inner = branch && branch.action ? branch.action : branch;
                if (!inner || !inner.type) return result(false, (next ? 'ON' : 'OFF') + '側アクション未設定');
                const r = await executeAction(inner, depth + 1, ctx);
                if (r.ok) {
                    toggleStates[key] = next;
                    layoutHash = computeLayoutHash(config);
                    // 他クライアントのバッジも揃える
                    broadcast(buildLayout());
                    if (clients.length > 0) lastLayoutBroadcastHash = layoutHash;
                }
                return result(r.ok, r.error, { state: !!toggleStates[key] });
            }
            case 'command': {
                if (!action.command) return result(false, 'コマンド未設定');
                const timeout = Math.max(1, Math.min(120, Number(action.timeoutSec) || 30)) * 1000;
                const r = await execP(action.command, {
                    timeout,
                    cwd: action.cwd || undefined,
                    maxBuffer: 1024 * 1024,
                });
                return result(r.ok, r.error || 'コマンド実行に失敗');
            }
            case 'page':
                if (typeof action.page === 'number') broadcast({ type: 'gotoPage', page: action.page });
                return result(true);
            case 'macro': {
                if (depth >= 3) return result(false, 'マクロが深すぎます');
                const steps = Array.isArray(action.steps) ? action.steps.slice(0, 50) : [];
                let lastError = '';
                for (const step of steps) {
                    if (!step || !step.type) continue;
                    if (step.type === 'delay') {
                        const ms = Math.max(0, Math.min(60000, Number(step.ms) || 0));
                        if (ms > 0) await new Promise(r => setTimeout(r, ms));
                        continue;
                    }
                    const r = await executeAction(step, depth + 1, ctx);
                    if (!r.ok) lastError = r.error;
                }
                return result(!lastError, lastError);
            }
            default:
                return result(false, '未対応のアクション: ' + action.type);
        }
    } catch (e) {
        console.error('[Action] 例外:', e);
        return result(false, String(e.message || e).slice(0, 160));
    }
}

function httpAction(action) {
    return new Promise((resolve) => {
        let url;
        try { url = new URL(action.url); } catch (e) { return resolve(result(false, 'URLが不正です')); }
        const lib = url.protocol === 'https:' ? require('https') : require('http');
        const headers = {};
        if (typeof action.headers === 'string') {
            for (const line of action.headers.split(/\r?\n/)) {
                const i = line.indexOf(':');
                if (i > 0) headers[line.slice(0, i).trim()] = line.slice(i + 1).trim();
            }
        } else if (action.headers && typeof action.headers === 'object') {
            Object.assign(headers, action.headers);
        }
        const timeoutMs = Math.max(1, Math.min(60, Number(action.timeoutSec) || 10)) * 1000;
        const req = lib.request(url, { method: action.method || 'GET', headers, timeout: timeoutMs }, (res) => {
            res.resume();
            res.on('end', () => {
                const expect = Number(action.expectStatus) || 0;
                const ok = expect ? res.statusCode === expect
                    : (res.statusCode >= 200 && res.statusCode < 400);
                resolve(result(ok, ok ? '' : `HTTP ${res.statusCode}`));
            });
        });
        req.on('timeout', () => { req.destroy(); resolve(result(false, 'HTTPタイムアウト')); });
        req.on('error', (e) => resolve(result(false, 'HTTP: ' + e.message)));
        if (action.body) req.write(action.body);
        req.end();
    });
}

async function obsAction(action) {
    if (!action.op) {
        if (action.method) { await obs.call(action.method, action.params || {}); return; }
        throw new Error('操作未設定');
    }
    switch (action.op) {
        case 'scene':
            await obs.call('SetCurrentProgramScene', { sceneName: action.sceneName || '' }); break;
        case 'startStream': await obs.call('StartStream'); break;
        case 'stopStream': await obs.call('StopStream'); break;
        case 'toggleStream': {
            const st = await obs.call('GetStreamStatus');
            await obs.call(st.outputActive ? 'StopStream' : 'StartStream'); break;
        }
        case 'startRecord': await obs.call('StartRecord'); break;
        case 'stopRecord': await obs.call('StopRecord'); break;
        case 'toggleRecord': {
            const st = await obs.call('GetRecordStatus');
            await obs.call(st.outputActive ? 'StopRecord' : 'StartRecord'); break;
        }
        case 'togglePauseRecord': {
            const st = await obs.call('GetRecordStatus');
            await obs.call(st.outputPaused ? 'ResumeRecord' : 'PauseRecord'); break;
        }
        case 'toggleMute': {
            const cur = await obs.call('GetInputMute', { inputName: action.inputName || '' });
            await obs.call('SetInputMute', { inputName: action.inputName || '', inputMuted: !cur.inputMuted }); break;
        }
        case 'setMute':
            await obs.call('SetInputMute', { inputName: action.inputName || '', inputMuted: !!action.muted }); break;
        case 'sourceToggle': {
            const idRes = await obs.call('GetSceneItemId', { sceneName: action.sceneName || '', sourceName: action.itemName || '' });
            const enRes = await obs.call('GetSceneItemEnabled', { sceneName: action.sceneName || '', sceneItemId: idRes.sceneItemId });
            await obs.call('SetSceneItemEnabled', { sceneName: action.sceneName || '', sceneItemId: idRes.sceneItemId, sceneItemEnabled: !enRes.sceneItemEnabled }); break;
        }
        case 'saveReplay': await obs.call('SaveReplayBuffer'); break;
        case 'virtualCamToggle': await obs.call('ToggleVirtualCam'); break;
        case 'studioToggle': {
            const cur = await obs.call('GetStudioModeEnabled');
            await obs.call('SetStudioModeEnabled', { studioModeEnabled: !cur.studioModeEnabled }); break;
        }
        case 'inputVolume': {
            const inputName = action.inputName || '';
            let db;
            if (action.volumeDb !== undefined && action.volumeDb !== '' && action.volumeDb !== null) {
                db = Number(action.volumeDb);
            } else {
                const cur = await obs.call('GetInputVolume', { inputName });
                db = (Number(cur.inputVolumeDb) || 0) + (Number(action.deltaDb) || 0);
            }
            db = Math.max(-100, Math.min(26, db));
            await obs.call('SetInputVolume', { inputName, inputVolumeDb: db }); break;
        }
        case 'sceneCollection':
            await obs.call('SetCurrentSceneCollection', { sceneCollectionName: action.name || '' }); break;
        case 'profile':
            await obs.call('SetCurrentProfile', { profileName: action.name || '' }); break;
        case 'transition':
            await obs.call('SetCurrentSceneTransition', { transitionName: action.name || '' }); break;
        default:
            if (action.method) await obs.call(action.method, action.params || {});
            else throw new Error('未対応のOBS操作: ' + action.op);
    }
}

// 完了を待たず即時 ack してよいアクション（起動系・外部送信系）。
// 失敗した場合は後追いで ok:false の ack を再送する。
const DISPATCH_TYPES = new Set(['launch', 'url', 'folder', 'http', 'command', 'clipboard', 'text', 'focusOrLaunch']);

// 操作後に即時再取得する info キー
function refreshKeysFor(action) {
    if (!action) return [];
    switch (action.type) {
        case 'media': case 'volume': case 'window': case 'system':
        case 'focus': case 'focusOrLaunch': case 'keys': case 'text':
        case 'clipboard': case 'launch':
            return ['win'];
        case 'obs': return ['obs'];
        case 'toggle': return ['win', 'obs'];
        case 'macro': return ['win', 'obs'];
        default: return [];
    }
}
function refreshAfter(action) {
    for (const key of refreshKeysFor(action)) {
        try { infoProvider.refreshNow(key); } catch (_) {}
    }
}

function sendAck(socket, ack) {
    if (socket && !socket.destroyed && socket.writable) {
        try { socket.write(JSON.stringify(ack) + '\n'); return; } catch (_) {}
    }
    broadcast(ack);
}

async function runAction(btnId, pageIndex = 0, useLong = false, socket = null, seq = undefined) {
    const started = Date.now();
    const button = findButton(btnId, pageIndex);
    if (!button) {
        const ack = {
            type: 'ack', id: btnId, ok: false, long: !!useLong,
            error: 'ボタンが見つかりません', ms: Date.now() - started,
        };
        if (seq !== undefined) ack.seq = seq;
        sendAck(socket, ack);
        return ack;
    }
    const action = (useLong && button.longAction && button.longAction.type) ? button.longAction : button.action;

    if (action && DISPATCH_TYPES.has(action.type)) {
        // 即時 ack（dispatched）。実行は裏で続け、失敗時だけ後追い ack。
        const ack = {
            type: 'ack', id: btnId, ok: true, long: !!useLong, dispatched: true,
            error: '', ms: Date.now() - started,
        };
        if (seq !== undefined) ack.seq = seq;
        sendAck(socket, ack);
        executeAction(action, 0, { buttonId: btnId }).then((r) => {
            refreshAfter(action);
            if (!r.ok) {
                const failAck = {
                    type: 'ack', id: btnId, ok: false, long: !!useLong, final: true,
                    error: r.error || '実行に失敗しました', ms: Date.now() - started,
                };
                if (seq !== undefined) failAck.seq = seq;
                sendAck(socket, failAck);
            }
        }).catch((e) => {
            const failAck = {
                type: 'ack', id: btnId, ok: false, long: !!useLong, final: true,
                error: String(e && e.message || e), ms: Date.now() - started,
            };
            if (seq !== undefined) failAck.seq = seq;
            sendAck(socket, failAck);
        });
        return ack;
    }

    const r = await executeAction(action, 0, { buttonId: btnId });
    const ack = {
        type: 'ack', id: btnId, ok: !!r.ok, long: !!useLong,
        error: r.error || '', ms: Date.now() - started,
    };
    if (seq !== undefined) ack.seq = seq;
    if (r.state !== undefined) ack.state = r.state;
    sendAck(socket, ack);
    refreshAfter(action);
    return ack;
}

function broadcast(obj) {
    const line = JSON.stringify(obj) + '\n';
    const dead = [];
    clients.forEach(c => {
        try {
            if (c.destroyed || !c.writable) { dead.push(c); return; }
            c.write(line);
        } catch (e) { dead.push(c); }
    });
    if (dead.length) { clients = clients.filter(c => !dead.includes(c)); emitStatus(); }
}

let lastLayoutBroadcastHash = '';
function sendLayoutToAll(cfg, force) {
    if (cfg && cfg !== config) setConfig(cfg);
    if (force) {
        layoutRev++;
        broadcast(buildLayout(null, true));
        if (clients.length > 0) lastLayoutBroadcastHash = layoutHash;
        console.log(`[Send] レイアウト強制送信 rev=${layoutRev}, clients=${clients.length}`);
        return;
    }
    // 同一 layout は再送しない（JSON化・帯域・再描画の無駄を削る）。
    // 新規接続クライアントへは接続時に直接送るので取りこぼしは無い。
    if (clients.length > 0 && layoutHash === lastLayoutBroadcastHash) return;
    broadcast(buildLayout());
    if (clients.length > 0) lastLayoutBroadcastHash = layoutHash;
    console.log(`[Send] レイアウト送信 rev=${layoutRev}, clients=${clients.length}`);
}

function sendInfoSnapshotTo(socket) {
    try {
        if (!socket.destroyed && socket.writable) {
            socket.write(JSON.stringify({ type: 'info_snapshot', data: infoProvider.getLatest() }) + '\n');
        }
    } catch (e) { /* ignore */ }
}

function getConnectionStatus() {
    const now = Date.now();
    const list = clients.filter(c => !c.destroyed).map(c => ({
        connectedAt: c._connectedAt || 0,
        lastPongAt: c._lastPong || 0,
        lastPongAgoMs: c._lastPong ? now - c._lastPong : -1,
        latencyMs: (typeof c._latencyMs === 'number') ? c._latencyMs : -1,
        version: c._version || '',
        caps: c._caps || [],
    }));
    return {
        clients: list.length,
        list,
        layoutRev,
        layoutHash,
        serverTime: now,
    };
}

let serverStarted = false;
let serverInstance = null;
let listenRetryTimer = null;
let pingTimer = null;
let pingSeq = 0;

function startPing() {
    if (pingTimer) return;
    pingTimer = setInterval(() => {
        pingSeq++;
        const now = Date.now();
        const line = JSON.stringify({ type: 'ping', seq: pingSeq, t: now }) + '\n';
        const dead = [];
        for (const c of clients) {
            if (c.destroyed || !c.writable) { dead.push(c); continue; }
            // hello 済みで ping 対応を名乗ったクライアントだけ、90秒無応答で切断。
            // 旧アプリ（pong を返さない）は絶対に切らない。
            if (c._caps && c._caps.includes('ping') && c._lastPong && now - c._lastPong > 90000) {
                console.log('[TCP] pong 90秒無応答のため切断');
                try { c.destroy(); } catch (_) {}
                dead.push(c);
                continue;
            }
            c._pingSentAt = now;
            c._pingSeq = pingSeq;
            try { c.write(line); } catch (_) { dead.push(c); }
        }
        if (dead.length) { clients = clients.filter(c => !dead.includes(c)); emitStatus(); }
    }, 10000);
    if (pingTimer.unref) pingTimer.unref();
}


// ============================================================
// 仮想 Precision Touchpad（スマホ→USB→PaaTouchpad.exe→HIDMaestro）
// スマホの指座標をそのまま仮想タッチパッドへ流す。ジェスチャ判定は
// Windows標準（2本指スクロール、3/4本指ジェスチャ等）。
// ヘルパーは管理者権限必須のため、開始時にUACが出る。
// ============================================================
const touchpadBridge = (() => {
    const { spawn } = require('child_process');
    const DAEMON_PORT = 8767;
    // ヘルパーはタスクスケジューラ常駐（最上位特権・ログオン時起動）。
    // 初回だけUACで登録し、以後は127.0.0.1:8767へ接続するだけ（UACなし）。
    let session = null;
    function helperPath() {
        const cands = [];
        if (process.resourcesPath) cands.push(path.join(process.resourcesPath, 'touchpad', 'PaaTouchpad.exe'));
        cands.push(path.join(__dirname, 'bin', 'touchpad', 'PaaTouchpad.exe'));
        return cands.find(c => { try { return fs.existsSync(c); } catch (_) { return false; } }) || null;
    }
    function sendStatus(owner, state, error) {
        if (owner && !owner.destroyed) {
            try { owner.write(JSON.stringify({ type: 'touchpadStatus', state, error: error || '' }) + '\n'); } catch (_) {}
        }
    }
    function writeToHelper(s, obj) {
        if (s.helper && !s.helper.destroyed && s.helper.writable) {
            try { s.helper.write(JSON.stringify(obj) + '\n'); } catch (_) {}
        }
    }
    function psQuote(v) { return "'" + String(v).replace(/'/g, "''") + "'"; }
    function fail(s, message) {
        const owner = s.owner;
        if (session === s) session = null;
        if (s.helper) { try { s.helper.destroy(); } catch (_) {} }
        sendStatus(owner, 'error', message);
    }
    function connectDaemon(s, attempt) {
        if (session !== s) return;
        const sock = net.connect(DAEMON_PORT, '127.0.0.1');
        let connected = false;
        let helloSeen = false;
        // 旧常駐（黒い窓版）が生きていると接続は成功してしまう。
        // helloの版が古い／来ない場合はUAC1回で常駐を入れ替える。
        const helloTimer = setTimeout(() => {
            if (helloSeen || session !== s || s.ready) return;
            if (!s.installAttempted) {
                s.installAttempted = true;
                s.reconnecting = true;
                sendStatus(s.owner, 'starting', '常駐ヘルパーを更新します（UAC1回）');
                installDaemon(s);
                try { sock.destroy(); } catch (_) {}
                const rt = setTimeout(() => { s.reconnecting = false; connectDaemon(s, 1); }, 1000);
                if (rt.unref) rt.unref();
            }
        }, 5000);
        if (helloTimer.unref) helloTimer.unref();
        sock.setEncoding('utf8');
        try { sock.setNoDelay(true); } catch (_) {}
        let buf = '';
        sock.on('connect', () => {
            connected = true;
            s.helper = sock;
            writeToHelper(s, { type: 'init', widthMm: s.widthMm, heightMm: s.heightMm });
        });
        sock.on('data', chunk => {
            buf += chunk;
            let idx;
            while ((idx = buf.indexOf('\n')) >= 0) {
                const line = buf.substring(0, idx).trim();
                buf = buf.substring(idx + 1);
                if (!line) continue;
                let m;
                try { m = JSON.parse(line); } catch (_) { continue; }
                if (m.type === 'hello') {
                    helloSeen = true;
                    clearTimeout(helloTimer);
                    if (!(m.version >= 2) && !s.installAttempted) {
                        s.installAttempted = true;
                        s.reconnecting = true;
                        sendStatus(s.owner, 'starting', '常駐ヘルパーを更新します（UAC1回）');
                        installDaemon(s);
                        try { sock.destroy(); } catch (_) {}
                        const rt = setTimeout(() => { s.reconnecting = false; connectDaemon(s, 1); }, 1000);
                        if (rt.unref) rt.unref();
                        return;
                    }
                } else if (m.type === 'ready') {
                    s.ready = true;
                    sendStatus(s.owner, 'ready');
                } else if (m.type === 'error') {
                    fail(s, m.error || '不明なエラー');
                    return;
                }
            }
        });
        sock.on('error', () => {
            if (connected || session !== s) return;
            // 常駐ヘルパーがいない。初回はUACで登録してから再接続を繰り返す。
            if (attempt === 0 && !s.installAttempted) {
                s.installAttempted = true;
                installDaemon(s);
            }
            if (attempt < 60) {
                const t = setTimeout(() => connectDaemon(s, attempt + 1), 1000);
                if (t.unref) t.unref();
            } else {
                fail(s, '常駐ヘルパーに接続できませんでした（UACで「いいえ」を押した可能性）');
            }
        });
        sock.on('close', () => {
            clearTimeout(helloTimer);
            if (!connected || session !== s || s.reconnecting) return;
            const wasReady = s.ready;
            const owner = s.owner;
            session = null;
            sendStatus(owner, wasReady ? 'stopped' : 'error',
                wasReady ? '' : 'ヘルパーが終了しました（ドライバ導入失敗の可能性）');
        });
    }
    function installDaemon(s) {
        const exe = helperPath();
        if (!exe) { fail(s, 'タッチパッド用ヘルパーが見つかりません'); return; }
        sendStatus(s.owner, 'starting', '初回のみUACで常駐登録します');
        const psExe = (() => {
            const cand = path.join(process.env.SystemRoot || 'C:\\Windows',
                'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe');
            try { if (fs.existsSync(cand)) return cand; } catch (_) {}
            return 'powershell.exe';
        })();
        const command =
            "$ErrorActionPreference='Stop'; try { " +
            'Start-Process -FilePath ' + psQuote(exe) +
            " -ArgumentList '--install' -Verb RunAs -WindowStyle Hidden" +
            ' } catch { exit 1 }';
        try {
            const launcher = spawn(psExe,
                ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-Command', command],
                { windowsHide: true, stdio: 'ignore' });
            launcher.on('error', () => {});
        } catch (_) {}
    }
    function start(socket, msg) {
        if (session) {
            session.owner = socket;
            sendStatus(socket, session.ready ? 'ready' : 'starting');
            return;
        }
        const s = {
            owner: socket, ready: false, helper: null,
            widthMm: msg.widthMm || 160, heightMm: msg.heightMm || 90,
        };
        session = s;
        sendStatus(socket, 'starting');
        connectDaemon(s, 0);
    }
    function touch(msg) {
        const s = session;
        if (!s || !s.helper) return;
        writeToHelper(s, { type: 'touch', button: !!msg.button,
                contacts: Array.isArray(msg.contacts) ? msg.contacts.slice(0, 5) : [] });
    }
    function stop(socket) {
        const s = session;
        if (!s) return;
        if (socket && s.owner && socket !== s.owner) return;
        session = null;
        if (s.helper && !s.helper.destroyed) {
            writeToHelper(s, { type: 'touch', button: false, contacts: [] });
            writeToHelper(s, { type: 'stop' });
            const h = s.helper;
            const t = setTimeout(() => { try { h.destroy(); } catch (_) {} }, 1000);
            if (t.unref) t.unref();
        }
        s.owner = null;
    }
    return { start, touch, stop };
})();

function startServer() {
    if (serverStarted) return;
    serverStarted = true;
    ytBridge.start(
        state => infoProvider.setExternalMedia(state),
        data => broadcast({ type: 'ytList', data }));

    const server = net.createServer(socket => {
        console.log('[TCP] スマホが接続しました');
        socket._connectedAt = Date.now();
        socket._lastPong = Date.now();
        socket._caps = [];
        socket._version = '';
        socket._latencyMs = -1;
        socket._seenSeq = new Set();
        socket._seenSeqQueue = [];
        try { socket.setNoDelay(true); socket.setKeepAlive(true, 5000); } catch (_) {}
        clients = clients.filter(c => !c.destroyed && c.writable);
        clients.push(socket);
        socket.setEncoding('utf8');
        emitStatus();

        // 旧アプリ互換: hello を待たず layout + snapshot
        try { socket.write(JSON.stringify(buildLayout(null, true)) + '\n'); } catch (e) {}
        sendInfoSnapshotTo(socket);
                        try { if (infoProvider.ensureMediaExtras) infoProvider.ensureMediaExtras(); } catch (_) {}

        let buffer = '';
        socket.on('data', chunk => {
            buffer += chunk;
            if (buffer.length > 8 * 1024 * 1024) {
                console.warn('[TCP] 受信バッファ上限超過のため切断');
                try { socket.destroy(); } catch (_) {}
                return;
            }
            let idx;
            while ((idx = buffer.indexOf('\n')) >= 0) {
                const line = buffer.substring(0, idx).trim();
                buffer = buffer.substring(idx + 1);
                if (!line) continue;
                let msg;
                try { msg = JSON.parse(line); } catch (e) { continue; }
                try { handleMessage(socket, msg); } catch (e) { console.error('[TCP] 処理例外:', e); }
            }
        });
        socket.on('close', () => {
            touchpadBridge.stop(socket);
            console.log('[TCP] スマホが切断されました');
            clients = clients.filter(c => c !== socket);
            emitStatus();
        });
        socket.on('error', (err) => {
            console.error('[TCP] ソケットエラー:', err.message);
            clients = clients.filter(c => c !== socket);
            emitStatus();
        });
    });

    server.on('error', (err) => {
        if (err.code === 'EADDRINUSE') {
            console.warn('[TCP] ポート8765使用中。3秒後リトライ');
            serverStarted = false;
            if (listenRetryTimer) clearTimeout(listenRetryTimer);
            listenRetryTimer = setTimeout(() => { startServer(); }, 3000);
        } else {
            console.error('[TCP] サーバーエラー:', err);
        }
    });

    server.on('close', () => { serverStarted = false; serverInstance = null; });

    serverInstance = server;
    server.listen(8765, '127.0.0.1', () => {
        console.log('[TCP] サーバー起動 ポート:8765');
        infoProvider.startPolling();
        startPing();
    });
}

function handleMessage(socket, msg) {
    if (!msg || typeof msg.type !== 'string') return;
    switch (msg.type) {
        case 'hello': {
            socket._caps = Array.isArray(msg.caps) ? msg.caps.filter(c => typeof c === 'string') : [];
            socket._version = typeof msg.version === 'string' ? msg.version : '';
            socket._lastPong = Date.now();
            try {
                socket.write(JSON.stringify({
                    type: 'welcome', version: VERSION, layoutRev, serverTime: Date.now(),
                }) + '\n');
                socket.write(JSON.stringify(buildLayout(null, true)) + '\n');
            } catch (e) {}
            sendInfoSnapshotTo(socket);
            emitStatus();
            break;
        }
        case 'press': {
            const seq = (typeof msg.seq === 'number') ? msg.seq : undefined;
            if (seq !== undefined) {
                if (socket._seenSeq.has(seq)) {
                    // 重複実行しない。ack だけ返す
                    try {
                        socket.write(JSON.stringify({
                            type: 'ack', id: msg.id, ok: true, long: !!msg.long,
                            seq, deduped: true, error: '', ms: 0,
                        }) + '\n');
                    } catch (_) {}
                    return;
                }
                socket._seenSeq.add(seq);
                socket._seenSeqQueue.push(seq);
                while (socket._seenSeqQueue.length > 128) {
                    socket._seenSeq.delete(socket._seenSeqQueue.shift());
                }
            }
            runAction(msg.id, msg.page || 0, !!msg.long, socket, seq);
            break;
        }
        case 'touchpad': {
            if (msg.op === 'start') touchpadBridge.start(socket, msg);
            else if (msg.op === 'touch') touchpadBridge.touch(msg);
            else if (msg.op === 'stop') touchpadBridge.stop(socket);
            break;
        }
        case 'mediaAction': {
            if (ytBridge.isActive()) {
                const ok = ytBridge.sendCommand(msg.action || '', msg.value);
                try {
                    socket.write(JSON.stringify({
                        type: 'ack', id: msg.id || 'media', ok,
                        error: ok ? '' : 'YouTube拡張へ送れませんでした', ms: 0,
                    }) + '\n');
                } catch (_) {}
            } else if (winHelper) {
                const started = Date.now();
                winHelper.mediaControl(msg.action || '', msg.value)
                    .then(ok => {
                        try { infoProvider.refreshNow('win'); } catch (_) {}
                        try {
                            socket.write(JSON.stringify({
                                type: 'ack', id: msg.id || 'media', ok: !!ok,
                                error: ok ? '' : 'メディア操作に失敗', ms: Date.now() - started,
                            }) + '\n');
                        } catch (_) {}
                    })
                    .catch(() => {});
            }
            break;
        }
        case 'pong': {
            socket._lastPong = Date.now();
            if (socket._pingSentAt && msg.seq === socket._pingSeq) {
                socket._latencyMs = socket._lastPong - socket._pingSentAt;
            }
            emitStatus();
            break;
        }
        case 'ping': {
            // クライアント発 ping にも応える
            try { socket.write(JSON.stringify({ type: 'pong', seq: msg.seq }) + '\n'); } catch (_) {}
            break;
        }
    }
}

module.exports = {
    startServer, sendLayoutToAll, setConfig, infoProvider, setInfoListener,
    setStatusListener, getConnectionStatus, executeAction, runAction,
    buildLayout, DEFAULT_APPEARANCE, DEFAULT_SETTINGS, VERSION,
};
