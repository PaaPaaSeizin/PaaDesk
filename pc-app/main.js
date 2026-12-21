// main.js
const { app, BrowserWindow, ipcMain, Tray, Menu, nativeImage, dialog, shell } = require('electron');
const { execFile } = require('child_process');
const path = require('path');
const fs = require('fs');
const { startServer, sendLayoutToAll, setConfig, infoProvider, setInfoListener,
        setStatusListener, getConnectionStatus, executeAction,
        DEFAULT_APPEARANCE, DEFAULT_SETTINGS } = require('./server');

// ============================================================
// シングルインスタンスロック (EADDRINUSE 対策)
// ============================================================
const gotTheLock = app.requestSingleInstanceLock();

if (!gotTheLock) {
    console.log('[App] 既に別のPaaDeskが起動中。このプロセスは終了します。');
    app.quit();
} else {
    main();
}

function main() {
    let mainWindow = null;
    let setupWindow = null;
    let tray = null;
    let isQuitting = false;
    let usbMonitorTimer = null;
    let setupPollTimer = null;
    let lastDevice = '';
    let lastPromptedDevice = '';
    // ★ 定期リフレッシュ用
    let lastReverseTime = 0;
    let lastConfigSyncTime = 0;

    const REVERSE_REFRESH_MS = 15000;  // 15秒ごとに adb reverse 再確立（元8秒）
    const CONFIG_SYNC_MS     = 8000;   // config は mtime が変わった時だけ再読込する

    const startHidden = process.argv.includes('--hidden');

    // ★ 情報パネルの更新を PC側 renderer に転送
    setInfoListener((key, data) => {
        if (mainWindow && !mainWindow.isDestroyed()) {
            try {
                mainWindow.webContents.send('info-update', { key, data });
            } catch (_) {}
        }
    });

    // ★ v0.8 接続状態（clients数・最終pong・latency）を renderer へ
    setStatusListener((status) => {
        if (mainWindow && !mainWindow.isDestroyed()) {
            try { mainWindow.webContents.send('connection-status', status); } catch (_) {}
        }
    });

    // ============================================================
    // パス解決
    // ============================================================
    let _configPath = null;
    let _setupFlagPath = null;
    let _knownDevicesPath = null;

    function getConfigPath() {
        if (!_configPath) {
            _configPath = app.isPackaged
                ? path.join(app.getPath('userData'), 'config.json')
                : path.join(__dirname, 'config.json');
        }
        return _configPath;
    }

    function getSetupFlagPath() {
        if (!_setupFlagPath) {
            _setupFlagPath = path.join(app.getPath('userData'), '.setup_complete');
        }
        return _setupFlagPath;
    }

    function getKnownDevicesPath() {
        if (!_knownDevicesPath) {
            _knownDevicesPath = path.join(app.getPath('userData'), 'known_devices.json');
        }
        return _knownDevicesPath;
    }

    // ★ APK パス解決
    function resolveApkPath() {
        if (app.isPackaged) {
            const bundled = path.join(process.resourcesPath, 'apk', 'PaaDeskClient.apk');
            if (fs.existsSync(bundled)) return bundled;
        }
        const devBundled = path.join(__dirname, 'bin', 'apk', 'PaaDeskClient.apk');
        if (fs.existsSync(devBundled)) return devBundled;
        return null;
    }

    // ============================================================
    // 既知デバイス管理 (シリアルごとに「もう聞かない」を記録)
    // ============================================================
    function loadKnownDevices() {
        try {
            const p = getKnownDevicesPath();
            if (!fs.existsSync(p)) return {};
            return JSON.parse(fs.readFileSync(p, 'utf8')) || {};
        } catch (e) { return {}; }
    }

    function saveKnownDevices(data) {
        try {
            fs.writeFileSync(getKnownDevicesPath(), JSON.stringify(data, null, 2), 'utf8');
        } catch (e) { console.error('known_devices 保存失敗:', e); }
    }

    function isDeviceSetupDone(device) {
        const d = loadKnownDevices();
        return !!d[device];
    }

    function markDeviceSetup(device, status) {
        const d = loadKnownDevices();
        d[device] = {
            status: status || 'done',   // 'installed' | 'declined'
            at: new Date().toISOString(),
        };
        saveKnownDevices(d);
    }

    // ============================================================
    // adb パス解決
    // ============================================================
    function resolveAdbPath() {
        if (app.isPackaged) {
            const bundled = path.join(process.resourcesPath, 'adb', 'adb.exe');
            if (fs.existsSync(bundled)) return bundled;
        }
        const devBundled = path.join(__dirname, 'bin', 'adb', 'adb.exe');
        if (fs.existsSync(devBundled)) return devBundled;
        return 'adb';
    }

    let ADB_PATH = 'adb';

    function runAdb(args, cb) {
        execFile(ADB_PATH, args, { encoding: 'utf8' }, (err, stdout, stderr) => {
            if (cb) cb(err, stdout || '', stderr || '');
        });
    }

    function runAdbAsync(args, timeoutMs) {
        return new Promise((resolve) => {
            const opts = { encoding: 'utf8' };
            if (timeoutMs) opts.timeout = timeoutMs;
            execFile(ADB_PATH, args, opts, (err, stdout, stderr) => {
                resolve({ err, stdout: stdout || '', stderr: stderr || '' });
            });
        });
    }

    // ============================================================
    // 設定ファイル
    // ============================================================
    function loadConfig() {
        try {
            const p = getConfigPath();
            if (!fs.existsSync(p)) {
                const initial = { opacityV2: true, pages: [{ name: "Main", columns: 5, rows: 6, btnSize: 90, buttons: [] }] };
                fs.writeFileSync(p, JSON.stringify(initial, null, 2), 'utf8');
                console.log('[Config] 初期config作成:', p);
                return initial;
            }
            const data = fs.readFileSync(p, 'utf8');
            const parsed = JSON.parse(data);
            return normalizeConfig(parsed);
        } catch (e) {
            console.error('config.json 読み込みエラー:', e);
            // ★ v0.8: .bak 1世代から復旧を試みる
            try {
                const bak = getConfigPath() + '.bak';
                if (fs.existsSync(bak)) {
                    const parsed = JSON.parse(fs.readFileSync(bak, 'utf8'));
                    console.log('[Config] .bak から復旧しました');
                    return normalizeConfig(parsed);
                }
            } catch (e2) { console.error('.bak 復旧も失敗:', e2); }
            return { opacityV2: true, pages: [{ name: "Main", columns: 5, rows: 6, btnSize: 90, buttons: [] }] };
        }
    }

    // ★ 情報パネルのデフォルト設定
    function defaultInfoConfig() {
        return {
            enabled: true,
            obs: { url: 'ws://localhost:4455', password: '' },
            webTargets: [],
        };
    }

    function normalizeConfig(cfg) {
        if (!cfg || !Array.isArray(cfg.pages) || cfg.pages.length === 0) {
            return {
                opacityV2: true,
                pages: [{ name: "Main", columns: 5, rows: 6, btnSize: 90, buttons: [] }],
                info: defaultInfoConfig(),
                appearance: Object.assign({}, DEFAULT_APPEARANCE),
                settings: Object.assign({}, DEFAULT_SETTINGS),
                autoStart: true,
            };
        }
        // ★ 自動起動: config に保存して尊重する（項目が無い旧configは従来どおりON）
        if (typeof cfg.autoStart !== 'boolean') cfg.autoStart = true;
        // ★ info 設定のデフォルト
        if (!cfg.info || typeof cfg.info !== 'object') cfg.info = defaultInfoConfig();
        if (!Array.isArray(cfg.info.webTargets)) cfg.info.webTargets = [];
        if (typeof cfg.info.refreshMs !== 'number') cfg.info.refreshMs = 2000;
        if (!cfg.info.obs || typeof cfg.info.obs !== 'object') {
            cfg.info.obs = { url: 'ws://localhost:4455', password: '' };
        }
        // ★ v0.8 appearance / settings（無ければ既定値。旧 config 互換）
        cfg.appearance = Object.assign({}, DEFAULT_APPEARANCE,
            (cfg.appearance && typeof cfg.appearance === 'object') ? cfg.appearance : {});
        cfg.settings = Object.assign({}, DEFAULT_SETTINGS,
            (cfg.settings && typeof cfg.settings === 'object') ? cfg.settings : {});
        // ★ 数値項目は整数化＋範囲クランプ（壊れた config でもスマホへ範囲外を送らない）
        const clampInt = (v, min, max, def) => {
            const n = Number(v);
            return Number.isFinite(n) ? Math.max(min, Math.min(max, Math.round(n))) : def;
        };
        cfg.appearance.progressHeight = clampInt(cfg.appearance.progressHeight, 2, 20, DEFAULT_APPEARANCE.progressHeight);
        cfg.appearance.progressWidth = clampInt(cfg.appearance.progressWidth, 30, 100, DEFAULT_APPEARANCE.progressWidth);
        cfg.appearance.tileOpacity = clampInt(cfg.appearance.tileOpacity, 0, 100, DEFAULT_APPEARANCE.tileOpacity);
        cfg.settings.lyricsOffsetMs = clampInt(cfg.settings.lyricsOffsetMs, -2000, 2000, DEFAULT_SETTINGS.lyricsOffsetMs);
        // ★ opacity 新仕様: -1=全体設定に従う / 0=完全透明 / 1〜100=その不透明度。
        //   旧config（マーカー無し）では opacity 0 が「全体」だったため、
        //   そのまま新解釈すると全タイルが消える。読み込み時に 0→-1 へ
        //   移行してマーカーを立てる（import/undo復元もここを通る）。
        //   マーカー有りでは 0（完全透明）をそのまま保持する。
        const migrateOpacity = cfg.opacityV2 !== true;
        cfg.opacityV2 = true;

        if (!cfg.info.weather || typeof cfg.info.weather !== 'object') {
            cfg.info.weather = { lat: null, lon: null, place: '' };
        }
        cfg.pages.forEach((page, idx) => {
            if (!page || typeof page !== 'object') {
                cfg.pages[idx] = { name: `Page ${idx + 1}`, columns: 5, rows: 6, btnSize: 90, buttons: [] };
                return;
            }
            if (!page.name) page.name = `Page ${idx + 1}`;
            if (typeof page.columns !== 'number' || page.columns < 2) page.columns = 5;
            if (typeof page.rows !== 'number' || page.rows < 1) page.rows = 6;
            if (typeof page.btnSize !== 'number') page.btnSize = 90;
            if (!Array.isArray(page.buttons)) page.buttons = [];
            if (typeof page.bgScale !== 'number') page.bgScale = 100;
            if (typeof page.bgX !== 'number') page.bgX = 0;
            if (typeof page.bgY !== 'number') page.bgY = 0;

            page.buttons = page.buttons.map(b => {
                if (!b || typeof b !== 'object') return null;
                if (!b.id) b.id = `btn_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
                if (!b.label) b.label = '';
                if (!b.action || typeof b.action !== 'object') b.action = {};
                if (typeof b.iconScale !== 'number') b.iconScale = 1.0;
                if (typeof b.iconX !== 'number') b.iconX = 0;
                if (typeof b.iconY !== 'number') b.iconY = 0;
                if (typeof b.bgColor !== 'string') b.bgColor = '#000000';
                if (typeof b.bgAlpha !== 'number') b.bgAlpha = 20;
                // ★ 情報タイル用
                if (typeof b.tileType !== 'string') b.tileType = 'button';
                if (typeof b.infoSource !== 'string') b.infoSource = '';
                if (typeof b.infoLabel !== 'string') b.infoLabel = '';
                if (typeof b.infoFormat !== 'string') b.infoFormat = 'percent';
                if (typeof b.infoWebUrl !== 'string') b.infoWebUrl = '';
                if (typeof b.infoFontSize !== 'number') b.infoFontSize = 18;
                if (typeof b.infoImage !== 'string') b.infoImage = '';
                // ★ v0.6 外観・長押しのデフォルト
                if (typeof b.bgColor2 !== 'string') b.bgColor2 = '';
                if (typeof b.textColor !== 'string') b.textColor = '#ffffff';
                if (typeof b.labelFontSize !== 'number') b.labelFontSize = 10;
                if (typeof b.cornerRadius !== 'number') b.cornerRadius = 14;
                if (typeof b.labelVisible !== 'boolean') b.labelVisible = true;
                if (!b.longAction || typeof b.longAction !== 'object') b.longAction = {};
                if (typeof b.action.args !== 'string') b.action.args = '';
                // ★ v0.8 ボタン追加フィールド（-1/0/"" = 全体設定に従う）
                if (typeof b.borderColor !== 'string') b.borderColor = '';
                if (typeof b.borderWidth !== 'number') b.borderWidth = -1;
                if (typeof b.shadow !== 'number') b.shadow = -1;
                // opacity: -1=全体 / 0=完全透明 / 1〜100（欠落・不正値は -1=全体。
                // null/"" を Number() で 0 に化けさせて消さないよう型で判定する）
                b.opacity = (typeof b.opacity === 'number' && Number.isFinite(b.opacity))
                    ? clampInt(b.opacity, -1, 100, -1) : -1;
                if (migrateOpacity && b.opacity === 0) b.opacity = -1;
                b.spanX = clampInt(b.spanX, 1, 4, 1);
                b.spanY = clampInt(b.spanY, 1, 4, 1);
                if (typeof b.labelColor !== 'string') b.labelColor = '';
                if (typeof b.labelSize !== 'number') b.labelSize = 0;
                if (typeof b.labelAlign !== 'string') b.labelAlign = '';
                if (typeof b.gradAngle !== 'number') b.gradAngle = 135;
                if (typeof b.badge !== 'string') b.badge = '';
                if (typeof b.iconTint !== 'string') b.iconTint = '';
                if (typeof b.infoApiUrl !== 'string') b.infoApiUrl = '';
                if (typeof b.infoApiPath !== 'string') b.infoApiPath = '';
                if (typeof b.infoApiIntervalSec !== 'number') b.infoApiIntervalSec = 60;
                if (typeof b.infoProcessName !== 'string') b.infoProcessName = '';
                if (typeof b.mediaArtwork !== 'boolean') b.mediaArtwork = true;
                if (typeof b.mediaLyrics !== 'boolean') b.mediaLyrics = true;
                return b;
            });
        });
        return cfg;
    }

    function saveConfig(config) {
        try {
            const p = getConfigPath();
            // ★ v0.8: 保存前に現行ファイルを .bak へ1世代退避（壊れた保存からの復旧用）
            try {
                if (fs.existsSync(p)) {
                    JSON.parse(fs.readFileSync(p, 'utf8')); // 壊れているものは退避しない
                    fs.copyFileSync(p, p + '.bak');
                }
            } catch (_) {}
            const tmp = p + '.tmp';
            fs.writeFileSync(tmp, JSON.stringify(config, null, 2), 'utf8');
            fs.renameSync(tmp, p);
            // config の自動起動設定をOS側へも反映する（インポート/undo経由でも追従）
            try {
                app.setLoginItemSettings({
                    openAtLogin: config.autoStart !== false,
                    path: process.execPath, args: ['--hidden'],
                });
            } catch (_) {}
            setConfig(config);
            return { success: true };
        } catch (e) {
            console.error('config.json 保存エラー:', e);
            return { success: false, error: String(e && e.message || e) };
        }
    }

    // ============================================================
    // 初回セットアップ (PC側)
    // ============================================================
    function needsSetup() {
        try { return !fs.existsSync(getSetupFlagPath()); }
        catch (e) { return true; }
    }

    function markSetupComplete() {
        try { fs.writeFileSync(getSetupFlagPath(), new Date().toISOString(), 'utf8'); }
        catch (e) { console.error('setup flag 書き込み失敗:', e); }
    }

    // ============================================================
    // セットアップウィンドウ
    // ============================================================
    function openSetupWindow() {
        if (setupWindow && !setupWindow.isDestroyed()) { setupWindow.show(); return; }
        setupWindow = new BrowserWindow({
            width: 560, height: 500, resizable: false, minimizable: false,
            maximizable: false, fullscreenable: false, show: false,
            backgroundColor: '#1a1a1a', title: 'PaaDesk セットアップ',
            webPreferences: {
                preload: path.join(__dirname, 'preload-setup.js'),
                contextIsolation: true, nodeIntegration: false,
            },
        });
        setupWindow.loadFile(path.join(__dirname, 'renderer', 'setup.html'));
        setupWindow.setMenuBarVisibility(false);
        setupWindow.once('ready-to-show', () => {
            if (setupWindow && !setupWindow.isDestroyed()) setupWindow.show();
        });
        setupWindow.on('closed', () => {
            setupWindow = null;
            if (setupPollTimer) { clearInterval(setupPollTimer); setupPollTimer = null; }
        });
        startSetupPolling();
    }

    function startSetupPolling() {
        if (setupPollTimer) clearInterval(setupPollTimer);
        const poll = async () => {
            if (!setupWindow || setupWindow.isDestroyed()) return;
            const { err, stdout } = await runAdbAsync(['devices']);
            let state = 'no-device';
            let device = '';
            if (!err) {
                const lines = stdout.split(/\r?\n/).filter(l => l.trim().length > 0);
                for (const line of lines) {
                    const m = line.match(/^(\S+)\t(device|unauthorized|offline)$/);
                    if (m) {
                        device = m[1];
                        if (m[2] === 'device') state = 'authorized';
                        else if (m[2] === 'unauthorized') state = 'unauthorized';
                        else state = 'offline';
                        break;
                    }
                }
            } else { state = 'adb-error'; }
            try {
                if (setupWindow && !setupWindow.isDestroyed()) {
                    setupWindow.webContents.send('setup-adb-status', { state, device });
                }
            } catch (e) {}
        };
        poll();
        setupPollTimer = setInterval(poll, 1000);
    }

    // ============================================================
    // メインウィンドウ
    // ============================================================
    function createSettingsWindow(hidden = false) {
        if (mainWindow && !mainWindow.isDestroyed()) {
            if (!hidden) mainWindow.show();
            return;
        }
        mainWindow = new BrowserWindow({
            width: 1280, height: 820, show: !hidden,
            backgroundColor: '#1a1a1a', title: 'PaaDesk',
            webPreferences: {
                preload: path.join(__dirname, 'preload.js'),
                contextIsolation: true, nodeIntegration: false,
            },
        });
        mainWindow.loadFile(path.join(__dirname, 'renderer', 'index.html'));

        mainWindow.on('close', (event) => {
            if (isQuitting) return;
            if (!mainWindow || mainWindow.isDestroyed()) return;
            event.preventDefault();
            showBackgroundDialog();
        });
        mainWindow.on('closed', () => { mainWindow = null; });
        mainWindow.once('ready-to-show', () => {
            if (mainWindow && !mainWindow.isDestroyed() && !hidden) mainWindow.show();
        });
    }

    async function showBackgroundDialog() {
        if (!mainWindow || mainWindow.isDestroyed()) return;
        try {
            const result = await dialog.showMessageBox(mainWindow, {
                type: 'question',
                buttons: ['はい (トレイ常駐)', 'いいえ (終了)'],
                defaultId: 0, cancelId: 1, title: 'PaaDesk',
                message: 'ウィンドウを閉じます。',
                detail: 'バックグラウンド動作を続けますか？\n\n' +
                        '・「はい」を選ぶと、タスクトレイに常駐し、USB接続を監視し続けます。\n' +
                        '・「いいえ」を選ぶと、PaaDesk を完全に終了します。',
                noLink: true,
            });
            if (!mainWindow || mainWindow.isDestroyed()) return;
            if (result.response === 0) { mainWindow.hide(); }
            else { isQuitting = true; app.quit(); }
        } catch (e) { console.error('dialog error:', e); }
    }

    // ============================================================
    // USB デバイス操作
    // ============================================================

    // ★ アプリがインストールされているか
    function isAppInstalled(device) {
        return new Promise((resolve) => {
            runAdb(['-s', device, 'shell', 'pm', 'path', 'com.paadesk.client'], (err, stdout) => {
                if (err) return resolve(false);
                resolve(!!stdout.trim());
            });
        });
    }

    // ★ アプリが起動中か
    function isAppRunning(device) {
        return new Promise((resolve) => {
            runAdb(['-s', device, 'shell', 'pidof', 'com.paadesk.client'], (err, stdout) => {
                resolve(!!stdout.trim());
            });
        });
    }

    // ★ アプリ起動
    function launchAppOnDevice(device) {
        runAdb(['-s', device, 'shell', 'monkey', '-p', 'com.paadesk.client',
                '-c', 'android.intent.category.LAUNCHER', '1'], (err, stdout) => {
            if (err) { console.error('[Launch] 失敗:', err.message); return; }
            console.log('[Launch] 起動:', stdout.trim());
        });
    }

    // ★ APK インストール
    //   -r: 既存を置換
    //   -t: テスト(debug) APK を許可
    function installApkToDevice(device) {
        return new Promise((resolve) => {
            const apkPath = resolveApkPath();
            if (!apkPath) {
                console.error('[Install] APK が見つかりません (bin/apk/PaaDeskClient.apk)');
                return resolve({ ok: false, reason: 'apk-not-found' });
            }
            console.log(`[Install] ${device} へ ${apkPath} をインストール中...`);
            runAdb(['-s', device, 'install', '-r', '-t', apkPath], (err, stdout, stderr) => {
                const out = (stdout || '') + (stderr || '');
                if (err || /Failure/i.test(out)) {
                    console.error('[Install] 失敗:', err ? err.message : out);
                    return resolve({ ok: false, reason: 'install-failed', output: out });
                }
                console.log('[Install] 成功:', stdout.trim());
                resolve({ ok: true });
            });
        });
    }

    // ============================================================
    // USB監視
    // ============================================================
    async function checkUsbAndConnect() {
        const { err, stdout } = await runAdbAsync(['devices']);
        if (err) return;

        const lines = stdout.split(/\r?\n/).filter(l => l.trim().length > 0);
        let currentDevice = '';
        for (const line of lines) {
            const m = line.match(/^(\S+)\t(device|unauthorized|offline)$/);
            if (m && m[2] === 'device') { currentDevice = m[1]; break; }
        }

        const now = Date.now();

        // ============================================================
        // ★ 定期的に adb reverse を再確立（ちらつき防止のため layout 再送はしない）
        // ============================================================
        if (currentDevice && (now - lastReverseTime > REVERSE_REFRESH_MS)) {
            const rev = await runAdbAsync(['-s', currentDevice, 'reverse', 'tcp:8765', 'tcp:8765']);
            if (rev.err) {
                console.error('[USB] adb reverse 失敗:', rev.err.message);
            } else {
                lastReverseTime = now;
                console.log('[USB] adb reverse 再確立');
            }
        }

        // ============================================================
        // ★ 定期的に config をメモリと再同期
        // ============================================================
        if (now - lastConfigSyncTime > CONFIG_SYNC_MS) {
            lastConfigSyncTime = now;
            try {
                // ★ 最適化: ファイルが変わっていなければ読み直さない（元は8秒ごとに全parse）
                const st = fs.statSync(getConfigPath());
                if (!checkUsbAndConnect._cfgMtime || st.mtimeMs !== checkUsbAndConnect._cfgMtime) {
                    checkUsbAndConnect._cfgMtime = st.mtimeMs;
                    const fresh = loadConfig();
                    setConfig(fresh);
                }
            } catch (e) { /* ignore */ }
        }

        // ============================================================
        // ★ 新規デバイス接続時
        // ============================================================
        if (currentDevice && currentDevice !== lastDevice) {
            lastDevice = currentDevice;
            console.log(`[USB] デバイス接続: ${currentDevice}`);

            // adb reverse をもう一度確実に貼る（-s で対象デバイスを明示。無いと複数台時に失敗する）
            const rev2 = await runAdbAsync(['-s', currentDevice, 'reverse', 'tcp:8765', 'tcp:8765']);
            if (!rev2.err) lastReverseTime = Date.now();

            // 新規接続時に layout 送信（既存挙動）
            setTimeout(() => sendLayoutToAll(loadConfig(), true), 800);

            // ウィンドウが見えている時のみダイアログ
            if (!mainWindow || mainWindow.isDestroyed() || !mainWindow.isVisible()) {
                return;
            }
            if (currentDevice === lastPromptedDevice) return;
            lastPromptedDevice = currentDevice;

            // ============================================================
            // ① デバイスが未セットアップの場合
            // ============================================================
            if (!isDeviceSetupDone(currentDevice)) {
                // アプリがインストール済みか確認
                const installed = await isAppInstalled(currentDevice);

                if (!installed) {
                    // ★ 「このデバイスでPaaDeskを使いますか？」ダイアログ
                    const apkPath = resolveApkPath();
                    const apkInfo = apkPath
                        ? `APK: ${path.basename(apkPath)}`
                        : '⚠ APKファイルが見つかりません（bin/apk/PaaDeskClient.apk を配置してください）';

                    const result = await dialog.showMessageBox(mainWindow, {
                        type: 'question',
                        buttons: apkPath ? ['はい', 'いいえ'] : ['OK'],
                        defaultId: 0,
                        cancelId: apkPath ? 1 : 0,
                        title: 'PaaDesk',
                        message: 'このデバイスで PaaDesk を使いますか？',
                        detail:
                            `デバイス: ${currentDevice}\n\n` +
                            `スマホ側のアプリをインストールします。\n` +
                            `${apkInfo}\n\n` +
                            `※ スマホ側でインストールを許可する必要があります。`,
                        noLink: true,
                    });

                    if (!apkPath) {
                        // APK がない場合は記録せず終了（次回また聞く）
                        return;
                    }

                    if (result.response === 0) {
                        // インストール実行
                        const res = await installApkToDevice(currentDevice);
                        if (res.ok) {
                            markDeviceSetup(currentDevice, 'installed');
                            // 少し待ってから起動
                            setTimeout(() => launchAppOnDevice(currentDevice), 1500);
                        } else {
                            // 失敗通知
                            try {
                                await dialog.showMessageBox(mainWindow, {
                                    type: 'error',
                                    buttons: ['OK'],
                                    title: 'PaaDesk インストール失敗',
                                    message: 'APK のインストールに失敗しました。',
                                    detail:
                                        `出力:\n${res.output || res.reason}\n\n` +
                                        `手動インストール:\n` +
                                        `adb install -r -t "${resolveApkPath() || 'bin/apk/PaaDeskClient.apk'}"`,
                                    noLink: true,
                                });
                            } catch (_) {}
                        }
                    } else {
                        // 「いいえ」→ もう聞かない
                        markDeviceSetup(currentDevice, 'declined');
                    }
                    return;   // 新規セットアップフローはここで終わり
                } else {
                    // インストール済みだが未セットアップ扱い → 記録して起動チェックへ
                    markDeviceSetup(currentDevice, 'installed');
                }
            }

            // ============================================================
            // ② セットアップ済み：起動チェック
            // ============================================================
            const running = await isAppRunning(currentDevice);
            if (!running) {
                try {
                    const result = await dialog.showMessageBox(mainWindow, {
                        type: 'question',
                        buttons: ['はい', 'いいえ'],
                        defaultId: 0, cancelId: 1, title: 'PaaDesk',
                        message: 'スマホを接続しました。PaaDeskアプリを起動しますか？',
                        detail: '「はい」を押すと、スマホ側のアプリを自動起動します。',
                        noLink: true,
                    });
                    if (result.response === 0) launchAppOnDevice(currentDevice);
                } catch (e) { console.error('prompt error:', e); }
            }
        } else if (!currentDevice) {
            if (lastDevice) console.log('[USB] 切断検出');
            lastDevice = '';
            lastPromptedDevice = '';
            lastReverseTime = 0;
        }
    }

    // ============================================================
    // トレイ
    // ============================================================
    function createTray() {
        if (tray) return;
        try {
            const iconPath = path.join(__dirname, 'build', 'icon.png');
            let img;
            if (fs.existsSync(iconPath)) {
                img = nativeImage.createFromPath(iconPath);
                if (img.isEmpty()) img = nativeImage.createEmpty();
            } else { img = nativeImage.createEmpty(); }
            tray = new Tray(img);
            const contextMenu = Menu.buildFromTemplate([
                { label: 'PaaDesk を開く', click: () => {
                    if (!mainWindow || mainWindow.isDestroyed()) createSettingsWindow(false);
                    else mainWindow.show();
                }},
                { type: 'separator' },
                { label: '終了', click: () => { isQuitting = true; app.quit(); } }
            ]);
            tray.setToolTip('PaaDesk');
            tray.setContextMenu(contextMenu);
            tray.on('double-click', () => {
                if (!mainWindow || mainWindow.isDestroyed()) createSettingsWindow(false);
                else mainWindow.show();
            });
        } catch (e) { console.error('トレイ作成失敗:', e); }
    }

    // ============================================================
    // 起動
    // ============================================================
    function startNormalMode(hidden = false) {
        createSettingsWindow(hidden);
        createTray();
        startServer();
        checkUsbAndConnect();
        if (usbMonitorTimer) clearInterval(usbMonitorTimer);
        usbMonitorTimer = setInterval(checkUsbAndConnect, 4000); // 元2000: adb.exe 起動頻度を半分に
    }

    app.on('second-instance', () => {
        if (mainWindow && !mainWindow.isDestroyed()) {
            if (mainWindow.isMinimized()) mainWindow.restore();
            mainWindow.show();
            mainWindow.focus();
        } else if (!needsSetup()) {
            startNormalMode(false);
        } else {
            openSetupWindow();
        }
    });

    app.whenReady().then(() => {
        ADB_PATH = resolveAdbPath();
        console.log('[adb]', ADB_PATH);

        const initial = loadConfig();
        try {
            // 無条件にONへ戻さない。config の設定（OFF含む）を尊重する。
            app.setLoginItemSettings({
                openAtLogin: initial.autoStart !== false,
                path: process.execPath, args: ['--hidden'],
            });
        } catch (e) { console.error('自動起動失敗:', e); }

        setConfig(initial);

        if (needsSetup()) {
            openSetupWindow();
            createTray();
        } else {
            startNormalMode(startHidden);
        }

        app.on('activate', () => {
            if (BrowserWindow.getAllWindows().length === 0) {
                if (needsSetup()) openSetupWindow();
                else startNormalMode(false);
            }
        });
    });

    app.on('window-all-closed', () => {
        if (isQuitting) app.quit();
    });

    app.on('before-quit', () => {
        isQuitting = true;
        if (usbMonitorTimer) clearInterval(usbMonitorTimer);
        if (setupPollTimer) clearInterval(setupPollTimer);
        try { infoProvider.stopPolling(); } catch (_) {}
    });

    // ============================================================
    // IPC
    // ============================================================
    ipcMain.handle('load-config', () => loadConfig());

    // config.json を手で置き換えた場合も、再起動なしでスマホへ反映する
    try {
        let watchTimer = null;
        let lastMtime = 0;
        try { lastMtime = fs.statSync(getConfigPath()).mtimeMs; } catch (_) {}
        fs.watch(getConfigPath(), () => {
            if (watchTimer) clearTimeout(watchTimer);
            watchTimer = setTimeout(() => {
                try {
                    const m = fs.statSync(getConfigPath()).mtimeMs;
                    if (m === lastMtime) return;
                    lastMtime = m;
                    const fresh = normalizeConfig(loadConfig());
                    setConfig(fresh);
                    sendLayoutToAll(fresh, true);
                    console.log('[Config] 外部変更を検知してスマホへ強制送信');
                } catch (e) { console.warn('[Config] 外部変更の読み込み失敗:', e.message); }
            }, 400);
        });
    } catch (_) {}

    // ★ v0.8 高速化: ディスク保存を待たず layout だけ即送信
    ipcMain.handle('send-layout', (event, config, force) => {
        const normalized = normalizeConfig(config);
        setConfig(normalized);
        sendLayoutToAll(normalized, !!force);
        return { success: true };
    });

    ipcMain.handle('save-config', (event, config) => {
        const normalized = normalizeConfig(config);
        const r = saveConfig(normalized);
        if (r.success) sendLayoutToAll(normalized);
        return r;
    });

    // ★ v0.8 設定のエクスポート / インポート
    ipcMain.handle('export-config', async () => {
        try {
            const result = await dialog.showSaveDialog(mainWindow, {
                title: 'PaaDesk 設定をエクスポート',
                defaultPath: 'paadesk-config.json',
                filters: [{ name: 'JSON', extensions: ['json'] }],
            });
            if (result.canceled || !result.filePath) return { success: false, canceled: true };
            fs.writeFileSync(result.filePath, JSON.stringify(loadConfig(), null, 2), 'utf8');
            return { success: true, path: result.filePath };
        } catch (e) { return { success: false, error: String(e && e.message || e) }; }
    });

    ipcMain.handle('import-config', async () => {
        try {
            const result = await dialog.showOpenDialog(mainWindow, {
                title: 'PaaDesk 設定をインポート',
                filters: [{ name: 'JSON', extensions: ['json'] }],
                properties: ['openFile'],
            });
            if (result.canceled || !result.filePaths.length) return { success: false, canceled: true };
            const parsed = JSON.parse(fs.readFileSync(result.filePaths[0], 'utf8'));
            if (!parsed || !Array.isArray(parsed.pages)) {
                return { success: false, error: 'PaaDesk の設定ファイルではありません' };
            }
            const normalized = normalizeConfig(parsed);
            const r = saveConfig(normalized);
            if (!r.success) return r;
            sendLayoutToAll(normalized);
            return { success: true, config: normalized };
        } catch (e) { return { success: false, error: String(e && e.message || e) }; }
    });

    // ★ v0.8 アクションのテスト実行（editor から）
    ipcMain.handle('test-action', async (event, action) => {
        try {
            const r = await executeAction(action, 0, { buttonId: 'editor-test' });
            return { success: !!r.ok, ok: !!r.ok, error: r.error || '', state: r.state };
        } catch (e) { return { success: false, ok: false, error: String(e && e.message || e) }; }
    });

    ipcMain.handle('get-connection-status', () => {
        try { return getConnectionStatus(); }
        catch (e) { return { clients: 0, list: [] }; }
    });

    ipcMain.handle('set-auto-start', (event, enable) => {
        try {
            app.setLoginItemSettings({
                openAtLogin: !!enable, path: process.execPath, args: ['--hidden'],
            });
            // 次回起動で上書きされないよう config にも保存する
            try {
                const cfg = loadConfig();
                cfg.autoStart = !!enable;
                saveConfig(cfg);
            } catch (e) { console.error('自動起動設定の保存失敗:', e); }
            return { success: true };
        } catch (e) { return { success: false, error: String(e) }; }
    });

    ipcMain.handle('get-auto-start', () => {
        try { return app.getLoginItemSettings().openAtLogin; }
        catch (e) { return false; }
    });

    ipcMain.handle('launch-android-app', async () => {
        const { stdout } = await runAdbAsync(['devices']);
        const lines = stdout.split(/\r?\n/).filter(l => l.trim().length > 0);
        for (const line of lines) {
            const m = line.match(/^(\S+)\t(device|unauthorized|offline)$/);
            if (m && m[2] === 'device') {
                launchAppOnDevice(m[1]);
                return { success: true, device: m[1] };
            }
        }
        return { success: false, error: 'デバイスが見つかりません' };
    });

    // ★ 手動インストールIPC（設定画面から呼べる用）
    ipcMain.handle('install-apk-to-device', async () => {
        const { stdout } = await runAdbAsync(['devices']);
        const lines = stdout.split(/\r?\n/).filter(l => l.trim().length > 0);
        for (const line of lines) {
            const m = line.match(/^(\S+)\t(device|unauthorized|offline)$/);
            if (m && m[2] === 'device') {
                const res = await installApkToDevice(m[1]);
                if (res.ok) markDeviceSetup(m[1], 'installed');
                return { success: res.ok, device: m[1], reason: res.reason, output: res.output };
            }
        }
        return { success: false, error: 'デバイスが見つかりません' };
    });

    // ★ 既知デバイスのリセット（次回また聞くようにする）
    ipcMain.handle('reset-known-devices', async () => {
        try {
            const p = getKnownDevicesPath();
            if (fs.existsSync(p)) fs.unlinkSync(p);
            return { success: true };
        } catch (e) { return { success: false, error: String(e) }; }
    });

    ipcMain.handle('get-config-path', () => getConfigPath());

    ipcMain.handle('reset-all', async () => {
        if (!mainWindow || mainWindow.isDestroyed()) return { success: false };
        const result = await dialog.showMessageBox(mainWindow, {
            type: 'warning',
            buttons: ['はい、初期化する', 'キャンセル'],
            defaultId: 1, cancelId: 1, title: 'PaaDesk 初期化',
            message: 'すべての設定を初期化しますか？',
            detail: '・config.json（ボタン配置・画像）を削除します\n' +
                    '・初回セットアップをもう一度実行します\n' +
                    '・この操作は元に戻せません',
            noLink: true,
        });
        if (result.response !== 0) return { success: false, canceled: true };
        try {
            const cp = getConfigPath();
            const sp = getSetupFlagPath();
            const kp = getKnownDevicesPath();
            if (fs.existsSync(cp)) fs.unlinkSync(cp);
            if (fs.existsSync(cp + '.bak')) fs.unlinkSync(cp + '.bak');
            if (fs.existsSync(cp + '.tmp')) fs.unlinkSync(cp + '.tmp');
            if (fs.existsSync(sp)) fs.unlinkSync(sp);
            if (fs.existsSync(kp)) fs.unlinkSync(kp);
        } catch (e) { console.error('reset error:', e); }
        isQuitting = true;
        app.relaunch();
        app.exit(0);
        return { success: true };
    });

    ipcMain.handle('setup-open-external', (event, url) => {
        if (typeof url === 'string' && /^https?:\/\//.test(url)) {
            shell.openExternal(url);
            return { success: true };
        }
        return { success: false };
    });

    ipcMain.handle('setup-check-adb', async () => {
        return new Promise((resolve) => {
            execFile(ADB_PATH, ['version'], (err, stdout) => {
                if (err) resolve({ success: false, error: err.message });
                else resolve({ success: true, version: (stdout || '').split('\n')[0] });
            });
        });
    });

    ipcMain.handle('setup-complete', async () => {
        markSetupComplete();
        if (setupWindow && !setupWindow.isDestroyed()) setupWindow.close();
        if (!mainWindow || mainWindow.isDestroyed()) startNormalMode(false);
        else mainWindow.show();
        return { success: true };
    });

    ipcMain.handle('setup-skip', async () => {
        markSetupComplete();
        if (setupWindow && !setupWindow.isDestroyed()) setupWindow.close();
        if (!mainWindow || mainWindow.isDestroyed()) startNormalMode(false);
        else mainWindow.show();
        return { success: true };
    });
}