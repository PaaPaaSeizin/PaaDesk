// PaaDesk PC (127.0.0.1:8766) との橋渡し
const BASE = 'http://127.0.0.1:8766';
let activeTabId = null;
let lastCmdSeq = 0;
let lastWakeAt = 0;

async function post(path, body) {
  try {
    await fetch(BASE + path, { method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-PaaDesk': '1' },
      body: JSON.stringify(body) });
  } catch (_) { /* PaaDesk未起動なら捨てる */ }
}
function setActiveTab(tabId) {
  if (tabId == null) return;
  const changed = activeTabId !== tabId;
  activeTabId = tabId;
  if (changed) {
    // 裏タブでも破棄されず操作できるようにする
    try { chrome.tabs.update(tabId, { autoDiscardable: false }); } catch (_) {}
  }
}
chrome.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || !sender.tab) return;
  if (msg.type === 'paadesk-yt-state') {
    if (msg.state.playing || activeTabId === null || activeTabId === sender.tab.id) {
      setActiveTab(sender.tab.id);
      post('/yt/state', msg.state);
    }
  } else if (msg.type === 'paadesk-yt-list') {
    setActiveTab(sender.tab.id);
    post('/yt/list', msg.data || {});
  }
});


// 拡張を更新/再読み込みしても、開きっぱなしのタブには新しいcontent scriptが入らない。
// そのままだと listRequest に誰も応答せず永遠に読み込み中になるので、こちらから注入する。
async function injectIntoTab(tabId) {
  try {
    await chrome.scripting.executeScript({
      target: { tabId }, files: ['content.js'] });
  } catch (_) {}
  try {
    await chrome.scripting.executeScript({
      target: { tabId }, files: ['page.js'], world: 'MAIN' });
  } catch (_) {}
}
async function injectIntoAllTabs() {
  try {
    const tabs = await chrome.tabs.query({
      url: ['https://music.youtube.com/*', 'https://www.youtube.com/*'] });
    for (const t of tabs) if (!t.discarded) await injectIntoTab(t.id);
  } catch (_) {}
}
chrome.runtime.onInstalled.addListener(() => injectIntoAllTabs());
chrome.runtime.onStartup.addListener(() => injectIntoAllTabs());
injectIntoAllTabs();

// 操作対象タブが消えていたら YouTube / YouTube Music タブを探し直す
async function findTab() {
  if (activeTabId !== null) {
    try {
      const tab = await chrome.tabs.get(activeTabId);
      if (tab && !tab.discarded) return activeTabId;
    } catch (_) { activeTabId = null; }
  }
  try {
    const tabs = await chrome.tabs.query({
      url: ['https://music.youtube.com/*', 'https://www.youtube.com/*'] });
    const usable = tabs.filter(t => !t.discarded);
    const pick = usable.find(t => t.audible) ||
      usable.find(t => (t.url || '').includes('music.youtube.com')) || usable[0];
    if (pick) { setActiveTab(pick.id); return pick.id; }
  } catch (_) {}
  return activeTabId;
}
async function sendToTab(message) {
  const tabId = await findTab();
  if (tabId === null) return false;
  try {
    await chrome.tabs.sendMessage(tabId, message);
    return true;
  } catch (_) {
    // content script が居ない（拡張更新直後等）。注入して1回だけ再送する
    await injectIntoTab(tabId);
    try {
      await chrome.tabs.sendMessage(tabId, message);
      return true;
    } catch (_) { return false; }
  }
}

async function pollCommands() {
  try {
    const r = await fetch(`${BASE}/yt/commands?after=${lastCmdSeq}`,
      { headers: { 'X-PaaDesk': '1' } });
    if (r.ok) {
      const data = await r.json();
      for (const cmd of (data.commands || [])) {
        lastCmdSeq = Math.max(lastCmdSeq, cmd.seq);
        // value は数値・文字列・オブジェクト（listRequest/playItem）いずれもそのまま渡す
        await sendToTab({ type: 'paadesk-yt-command',
          action: cmd.action, value: cmd.value });
      }
      if (data.seq) lastCmdSeq = Math.max(lastCmdSeq, data.seq);
    }
  } catch (_) {}
  // 裏タブのタイマーが絞られても状態が途切れないよう、定期的に起こす
  const now = Date.now();
  if (now - lastWakeAt >= 2000) {
    lastWakeAt = now;
    if (activeTabId !== null) {
      sendToTab({ type: 'paadesk-yt-state-request' });
    }
  }
  setTimeout(pollCommands, 700);
}
pollCommands();
