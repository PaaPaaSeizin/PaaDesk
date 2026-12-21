// preload.js
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('api', {
    loadConfig: () => ipcRenderer.invoke('load-config'),
    saveConfig: (config) => ipcRenderer.invoke('save-config', config),
    sendLayout: (config, force) => ipcRenderer.invoke('send-layout', config, !!force),
    setAutoStart: (enable) => ipcRenderer.invoke('set-auto-start', enable),
    getAutoStart: () => ipcRenderer.invoke('get-auto-start'),
    launchAndroidApp: () => ipcRenderer.invoke('launch-android-app'),
    getConfigPath: () => ipcRenderer.invoke('get-config-path'),
    resetAll: () => ipcRenderer.invoke('reset-all'),
    // ★ v0.8 export/import・テスト実行・接続状態
    exportConfig: () => ipcRenderer.invoke('export-config'),
    importConfig: () => ipcRenderer.invoke('import-config'),
    testAction: (action) => ipcRenderer.invoke('test-action', action),
    getConnectionStatus: () => ipcRenderer.invoke('get-connection-status'),
    onConnectionStatus: (callback) => {
        ipcRenderer.on('connection-status', (event, payload) => callback(payload));
    },
    // ★ 情報パネル: サーバーからの更新を renderer に転送
    onInfoUpdate: (callback) => {
        ipcRenderer.on('info-update', (event, payload) => callback(payload));
    },
});