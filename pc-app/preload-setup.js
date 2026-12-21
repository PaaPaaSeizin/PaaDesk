// preload-setup.js
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('setupApi', {
    openExternal: (url) => ipcRenderer.invoke('setup-open-external', url),
    checkAdb: () => ipcRenderer.invoke('setup-check-adb'),
    complete: () => ipcRenderer.invoke('setup-complete'),
    skip: () => ipcRenderer.invoke('setup-skip'),
    onAdbStatus: (callback) => {
        ipcRenderer.on('setup-adb-status', (event, data) => callback(data));
    },
});