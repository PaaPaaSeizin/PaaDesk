// winHelper.js (v0.6 new)
// ============================================================
// Windows 連携ヘルパー。
// - 常駐ワーカー（PowerShell 1プロセス）: 前面ウィンドウ / 音量 / 再生中メディア を
//   1.5秒ごとに JSON 1行で送ってくる。必要なタイルがある時だけ起動する。
//   ※ 毎回 PowerShell を起動し直す方式より CPU が大幅に安い。
// - ワンショット操作: メディアキー / 音量変更 / ウィンドウ前面化。
//   ボタン押下時のみ PowerShell を1回起動する（頻度が低いので許容範囲）。
// Windows 以外では全て no-op。
// ============================================================
const { spawn, execFile } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const readline = require('readline');

const IS_WIN = process.platform === 'win32';

// ============================================================
// C# 定義（音量 CoreAudio / 前面ウィンドウ user32）
// ============================================================
const CS_CODE = `
using System;
using System.Runtime.InteropServices;
public enum EDataFlow { eRender = 0, eCapture = 1, eAll = 2 }
public enum ERole { eConsole = 0, eMultimedia = 1, eCommunications = 2 }
[ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
public class MMDeviceEnumerator { }
[ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IMMDeviceEnumerator {
  int EnumAudioEndpoints(EDataFlow dataFlow, uint stateMask, out IntPtr devices);
  int GetDefaultAudioEndpoint(EDataFlow dataFlow, ERole role, out IMMDevice endpoint);
  int GetDevice(string id, out IMMDevice device);
  int RegisterEndpointNotificationCallback(IntPtr client);
  int UnregisterEndpointNotificationCallback(IntPtr client);
}
[ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IMMDevice {
  int Activate(ref Guid iid, uint clsCtx, IntPtr activationParams, [MarshalAs(UnmanagedType.IUnknown)] out object iface);
  int OpenPropertyStore(uint access, out IntPtr properties);
  int GetId([MarshalAs(UnmanagedType.LPWStr)] out string id);
  int GetState(out uint state);
}
[ComImport, Guid("5CDF2C82-841E-4546-9722-0CF74078229A"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IAudioEndpointVolume {
  int RegisterControlChangeNotify(IntPtr notify);
  int UnregisterControlChangeNotify(IntPtr notify);
  int GetChannelCount(out uint count);
  int SetMasterVolumeLevel(float levelDb, Guid eventContext);
  int SetMasterVolumeLevelScalar(float level, Guid eventContext);
  int GetMasterVolumeLevel(out float levelDb);
  int GetMasterVolumeLevelScalar(out float level);
  int SetChannelVolumeLevel(uint channel, float levelDb, Guid eventContext);
  int SetChannelVolumeLevelScalar(uint channel, float level, Guid eventContext);
  int GetChannelVolumeLevel(uint channel, out float levelDb);
  int GetChannelVolumeLevelScalar(uint channel, out float level);
  int SetMute([MarshalAs(UnmanagedType.Bool)] bool mute, Guid eventContext);
  int GetMute(out bool mute);
  int GetVolumeStepInfo(out uint step, out uint stepCount);
  int VolumeStepUp(Guid eventContext);
  int VolumeStepDown(Guid eventContext);
  int QueryHardwareSupport(out uint mask);
  int GetVolumeRange(out float minDb, out float maxDb, out float incrementDb);
}
public static class PaaAudio {
  static IAudioEndpointVolume Vol() { return VolFlow(EDataFlow.eRender); }
  static IAudioEndpointVolume VolFlow(EDataFlow flow) {
    IMMDeviceEnumerator en = (IMMDeviceEnumerator)(new MMDeviceEnumerator());
    IMMDevice dev;
    Marshal.ThrowExceptionForHR(en.GetDefaultAudioEndpoint(flow, ERole.eMultimedia, out dev));
    Guid iid = typeof(IAudioEndpointVolume).GUID;
    object o;
    Marshal.ThrowExceptionForHR(dev.Activate(ref iid, 23, IntPtr.Zero, out o));
    return (IAudioEndpointVolume)o;
  }
  public static float GetLevel() { float l; Vol().GetMasterVolumeLevelScalar(out l); return l; }
  public static bool GetMute() { bool m; Vol().GetMute(out m); return m; }
  public static void SetLevel(float l) { Vol().SetMasterVolumeLevelScalar(l, Guid.Empty); }
  public static void SetMute(bool m) { Vol().SetMute(m, Guid.Empty); }
  public static bool GetMicMute() { bool m; VolFlow(EDataFlow.eCapture).GetMute(out m); return m; }
  public static void SetMicMute(bool m) { VolFlow(EDataFlow.eCapture).SetMute(m, Guid.Empty); }
}
public static class PaaWin {
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, System.Text.StringBuilder text, int count);
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hWnd, int cmd);
  [DllImport("user32.dll")] public static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
  public static string FgTitle() { System.Text.StringBuilder sb = new System.Text.StringBuilder(1024); GetWindowText(GetForegroundWindow(), sb, 1024); return sb.ToString(); }
  public static uint FgPid() { uint pid; GetWindowThreadProcessId(GetForegroundWindow(), out pid); return pid; }
  public static void Key(byte vk) { keybd_event(vk, 0, 0, UIntPtr.Zero); keybd_event(vk, 0, 2, UIntPtr.Zero); }
  [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr hWnd, IntPtr after, int x, int y, int cx, int cy, uint flags);
  [DllImport("user32.dll")] public static extern int GetWindowLong(IntPtr hWnd, int index);
  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);
  [DllImport("user32.dll")] public static extern IntPtr MonitorFromWindow(IntPtr hWnd, uint flags);
  [DllImport("user32.dll")] public static extern bool GetMonitorInfo(IntPtr hMon, ref MONITORINFO info);
  [DllImport("user32.dll")] public static extern bool LockWorkStation();
  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
  [StructLayout(LayoutKind.Sequential, CharSet=CharSet.Unicode)] public struct MONITORINFO {
    public int cbSize; public RECT rcMonitor; public RECT rcWork; public uint dwFlags;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst=32)] public string szDevice;
  }
  // 前面ウィンドウ操作: minimize/maximize/restore/close/snapLeft/snapRight/alwaysOnTop
  public static bool WindowOp(string op) {
    IntPtr h = GetForegroundWindow();
    if (h == IntPtr.Zero) return false;
    switch (op) {
      case "minimize": return ShowWindow(h, 6); // SW_MINIMIZE
      case "maximize": return ShowWindow(h, 3); // SW_MAXIMIZE
      case "restore": return ShowWindow(h, 9);  // SW_RESTORE
      case "close": return PostMessage(h, 0x0010, IntPtr.Zero, IntPtr.Zero); // WM_CLOSE
      case "alwaysOnTop": {
        int ex = GetWindowLong(h, -20); // GWL_EXSTYLE
        bool isTop = (ex & 0x00000008) != 0; // WS_EX_TOPMOST
        return SetWindowPos(h, isTop ? new IntPtr(-2) : new IntPtr(-1), 0, 0, 0, 0, 0x0001 | 0x0002 | 0x0010);
      }
      case "snapLeft":
      case "snapRight": {
        IntPtr mon = MonitorFromWindow(h, 2); // MONITOR_DEFAULTTONEAREST
        MONITORINFO mi = new MONITORINFO();
        mi.cbSize = Marshal.SizeOf(typeof(MONITORINFO));
        if (!GetMonitorInfo(mon, ref mi)) return false;
        int w = (mi.rcWork.Right - mi.rcWork.Left) / 2;
        int x = op == "snapLeft" ? mi.rcWork.Left : mi.rcWork.Left + w;
        ShowWindow(h, 9);
        return SetWindowPos(h, IntPtr.Zero, x, mi.rcWork.Top, w, mi.rcWork.Bottom - mi.rcWork.Top, 0x0004);
      }
      default: return false;
    }
  }
  // ★ ショートカット送信: 全キーを「押したまま」にしてから逆順に離すことで、
  //   Win+D や Ctrl+Shift+Esc のような複合キーも同時押しとして正しく送る。
  public static void SendCombo(int[] vks) {
    System.Collections.Generic.HashSet<int> ext = new System.Collections.Generic.HashSet<int> {
      0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2C, 0x2D, 0x2E, 0x5C, 0x6F, 0x90, 0xA3, 0xA5
    };
    foreach (int vk in vks) {
      keybd_event((byte)vk, 0, ext.Contains(vk) ? 1u : 0u, UIntPtr.Zero);
    }
    System.Threading.Thread.Sleep(40);
    for (int i = vks.Length - 1; i >= 0; i--) {
      keybd_event((byte)vks[i], 0, (ext.Contains(vks[i]) ? 1u : 0u) | 2u, UIntPtr.Zero);
    }
  }
}
public static class PaaFocus {
  private delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
  [DllImport("user32.dll")] private static extern bool EnumWindows(EnumWindowsProc cb, IntPtr lp);
  [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr h);
  [DllImport("user32.dll")] private static extern bool IsIconic(IntPtr h);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] private static extern int GetWindowText(IntPtr h, System.Text.StringBuilder sb, int n);
  [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
  [DllImport("user32.dll")] private static extern bool ShowWindow(IntPtr h, int cmd);
  [DllImport("user32.dll")] private static extern bool SetForegroundWindow(IntPtr h);
  [DllImport("user32.dll")] private static extern bool BringWindowToTop(IntPtr h);
  [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] private static extern bool AttachThreadInput(uint a, uint b, bool attach);
  [DllImport("user32.dll")] private static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
  [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
  // ★ v2: 全トップレベルウィンドウを列挙して探す（最小化・タスクバー格納中も対象）。
  //   候補は「表示中 → 最小化中 → 非表示」の優先順で拾い、最小化は復元してから
  //   前面化する。前面化は Alt キーの空打ち＋AttachThreadInput で
  //   Windows のフォアグラウンド制限を回避し、結果を実際に検証する。
  public static bool Focus(string wantProc, string wantTitle) {
    IntPtr candVisible = IntPtr.Zero;
    IntPtr candIconic = IntPtr.Zero;
    IntPtr candHidden = IntPtr.Zero;
    EnumWindows(delegate(IntPtr h, IntPtr lp) {
      System.Text.StringBuilder sb = new System.Text.StringBuilder(1024);
      GetWindowText(h, sb, 1024);
      string title = sb.ToString();
      if (title.Length == 0) return true;
      bool match = false;
      if (!string.IsNullOrEmpty(wantTitle) && title.IndexOf(wantTitle, StringComparison.OrdinalIgnoreCase) >= 0) match = true;
      if (!match && !string.IsNullOrEmpty(wantProc)) {
        uint pid;
        GetWindowThreadProcessId(h, out pid);
        try {
          string proc = System.Diagnostics.Process.GetProcessById((int)pid).ProcessName;
          if (string.Equals(proc, wantProc, StringComparison.OrdinalIgnoreCase)) match = true;
        } catch { }
      }
      if (match) {
        if (IsIconic(h)) { if (candIconic == IntPtr.Zero) candIconic = h; }
        else if (IsWindowVisible(h)) { if (candVisible == IntPtr.Zero) candVisible = h; }
        else { if (candHidden == IntPtr.Zero) candHidden = h; }
      }
      return true;
    }, IntPtr.Zero);
    IntPtr target = candVisible != IntPtr.Zero ? candVisible
                  : candIconic != IntPtr.Zero ? candIconic : candHidden;
    if (target == IntPtr.Zero) return false;
    bool wasIconic = IsIconic(target);
    if (wasIconic) ShowWindow(target, 9); // SW_RESTORE: 最小化から復元
    if (!IsWindowVisible(target)) ShowWindow(target, 5); // SW_SHOW: 非表示化されていた場合
    for (int attempt = 0; attempt < 2; attempt++) {
      // フォアグラウンド制限の回避: Alt キーを空打ちすると自スレッドに前面化権限が付く
      keybd_event(0x12, 0, 0, UIntPtr.Zero);
      keybd_event(0x12, 0, 2, UIntPtr.Zero);
      IntPtr fg = GetForegroundWindow();
      uint dummy;
      uint fgThread = fg != IntPtr.Zero ? GetWindowThreadProcessId(fg, out dummy) : 0;
      uint tgtThread = GetWindowThreadProcessId(target, out dummy);
      uint cur = GetCurrentThreadId();
      bool attFg = false;
      bool attTgt = false;
      if (fgThread != 0 && fgThread != cur) attFg = AttachThreadInput(cur, fgThread, true);
      if (tgtThread != 0 && tgtThread != cur && tgtThread != fgThread) attTgt = AttachThreadInput(cur, tgtThread, true);
      BringWindowToTop(target);
      SetForegroundWindow(target);
      if (attFg) AttachThreadInput(cur, fgThread, false);
      if (attTgt) AttachThreadInput(cur, tgtThread, false);
      if (GetForegroundWindow() == target) return true;
      System.Threading.Thread.Sleep(60);
    }
    // 前面化までは届かなくても、最小化が解除されて表示されていれば成功扱いにする
    if (wasIconic && !IsIconic(target) && IsWindowVisible(target)) return true;
    if (!wasIconic && IsWindowVisible(target) && GetForegroundWindow() == target) return true;
    return !wasIconic && IsWindowVisible(target);
  }
}
`;

// ============================================================
// 共通アクション PowerShell（常駐ワーカー / ワンショット共用）
// Invoke-PaaAction は $true/$false だけを返す。
// 常駐ワーカーでは Add-Type 済み・SMTC 初期化済みなので、
// 操作のたびに PowerShell を起動＋コンパイルする遅延が無くなる。
// ============================================================
const ACTION_PS = `
function Get-SmtcSession {
    if (-not $script:smtcMgr) {
        try {
            Add-Type -AssemblyName System.Runtime.WindowsRuntime
            $generic = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -like 'IAsyncOperation*' })[0]
            $script:awaitFn = { param($op, $type) $t = $generic.MakeGenericMethod($type); $task = $t.Invoke($null, @($op)); $task.Wait(-1) | Out-Null; $task.Result }
            [void][Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
            $script:smtcMgr = & $script:awaitFn ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])
        } catch { return $null }
    }
    if (-not $script:smtcMgr) { return $null }
    try { return $script:smtcMgr.GetCurrentSession() } catch { return $null }
}

function Invoke-PaaAction {
    param([string]$Mode, [hashtable]$P)
    if ($null -eq $P) { $P = @{} }
    try {
        switch ($Mode) {
            'mediakey' {
                $vkMap = @{ playpause = 0xB3; next = 0xB0; prev = 0xB1; stop = 0xB2 }
                $name = [string]$P.PAA_MEDIA
                if ($vkMap.ContainsKey($name)) { [PaaWin]::Key([byte]$vkMap[$name]); return $true }
                return $false
            }
            'volup'   { [PaaWin]::Key(0xAF); return $true }
            'voldown' { [PaaWin]::Key(0xAE); return $true }
            'mutekey' { [PaaWin]::Key(0xAD); return $true }
            'setvolume' {
                $v = 0
                if ([int]::TryParse([string]$P.PAA_VALUE, [ref]$v)) {
                    if ($v -lt 0) { $v = 0 }
                    if ($v -gt 100) { $v = 100 }
                    [PaaAudio]::SetLevel($v / 100.0)
                    return $true
                }
                return $false
            }
            'setmute' {
                if ($P.PAA_VALUE -eq 'toggle') { [PaaAudio]::SetMute(-not [PaaAudio]::GetMute()) }
                elseif ($P.PAA_VALUE -eq 'on') { [PaaAudio]::SetMute($true) }
                else { [PaaAudio]::SetMute($false) }
                return $true
            }
            'seekto' {
                $session = Get-SmtcSession
                $sec = 0.0
                if ($session -and [double]::TryParse([string]$P.PAA_VALUE, [ref]$sec)) {
                    $tl = $session.GetTimelineProperties()
                    $targetTicks = $tl.StartTime.Ticks + [long]($sec * 10000000)
                    $done = & $script:awaitFn ($session.TryChangePlaybackPositionAsync($targetTicks)) ([bool])
                    return [bool]$done
                }
                return $false
            }
            'shuffle' {
                $session = Get-SmtcSession
                if (-not $session) { return $false }
                $cur = $false
                try { $cur = [bool]$session.GetPlaybackInfo().IsShuffleActive } catch {}
                $done = & $script:awaitFn ($session.TryChangeShuffleActiveAsync(-not $cur)) ([bool])
                return [bool]$done
            }
            'repeat' {
                [void][Windows.Media.MediaPlaybackAutoRepeatMode, Windows.Media, ContentType=WindowsRuntime]
                $session = Get-SmtcSession
                if (-not $session) { return $false }
                $cur = 'None'
                try { $cur = [string]$session.GetPlaybackInfo().AutoRepeatMode } catch {}
                $next = if ($cur -eq 'None') { [Windows.Media.MediaPlaybackAutoRepeatMode]::Track }
                        elseif ($cur -eq 'Track') { [Windows.Media.MediaPlaybackAutoRepeatMode]::List }
                        else { [Windows.Media.MediaPlaybackAutoRepeatMode]::None }
                $done = & $script:awaitFn ($session.TryChangeAutoRepeatModeAsync($next)) ([bool])
                return [bool]$done
            }
            'window' {
                return [bool][PaaWin]::WindowOp([string]$P.PAA_OP)
            }
            'micmute' {
                [PaaAudio]::SetMicMute(-not [PaaAudio]::GetMicMute())
                return $true
            }
            'system' {
                $op = [string]$P.PAA_OP
                switch ($op) {
                    'lock' { [PaaWin]::LockWorkStation(); return $true }
                    'sleep' { Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.Application]::SetSuspendState([System.Windows.Forms.PowerState]::Suspend, $false, $false) | Out-Null; return $true }
                    'shutdown' { Start-Process 'shutdown.exe' -ArgumentList '/s','/t','0'; return $true }
                    'restart' { Start-Process 'shutdown.exe' -ArgumentList '/r','/t','0'; return $true }
                    'muteMic' { [PaaAudio]::SetMicMute(-not [PaaAudio]::GetMicMute()); return $true }
                    'brightnessUp' {
                        $m = Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightness -ErrorAction Stop | Select-Object -First 1
                        $next = [math]::Min(100, [int]$m.CurrentBrightness + 10)
                        Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightnessMethods -ErrorAction Stop | Invoke-CimMethod -MethodName WmiSetBrightness -Arguments @{ Timeout = 1; Brightness = [byte]$next } | Out-Null
                        return $true
                    }
                    'brightnessDown' {
                        $m = Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightness -ErrorAction Stop | Select-Object -First 1
                        $next = [math]::Max(0, [int]$m.CurrentBrightness - 10)
                        Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightnessMethods -ErrorAction Stop | Invoke-CimMethod -MethodName WmiSetBrightness -Arguments @{ Timeout = 1; Brightness = [byte]$next } | Out-Null
                        return $true
                    }
                    'screenshot' { [PaaWin]::SendCombo([int[]]@(0x5B, 0x10, 0x53)); return $true }
                    'taskManager' { Start-Process 'taskmgr.exe'; return $true }
                    'settings' { Start-Process 'ms-settings:'; return $true }
                    'recycleEmpty' { Clear-RecycleBin -Force -ErrorAction Stop; return $true }
                    default { return $false }
                }
            }
            'focus' {
                $wantProc = ([string]$P.PAA_PROCESS) -replace '\\.exe$', ''
                $wantTitle = [string]$P.PAA_TITLE
                return [bool][PaaFocus]::Focus($wantProc, $wantTitle)
            }
            'sendkeys' {
                $codes = @()
                foreach ($part in ([string]$P.PAA_KEYS -split ',')) {
                    $n = 0
                    if ([int]::TryParse($part.Trim(), [ref]$n)) { $codes += $n }
                }
                if ($codes.Count -gt 0) {
                    [PaaWin]::SendCombo([int[]]$codes)
                    return $true
                }
                return $false
            }
            default { return $false }
        }
    } catch { return $false }
    return $false
}
`;

// ============================================================
// 常駐ワーカー用 PowerShell
// - 情報出力: 1.5秒ごと JSON 1行（従来どおり）
// - コマンド受信: 別 Runspace のスレッドが stdin を読み続け
//   ConcurrentQueue に積む。メインループは 30ms ごとにキューを
//   確認して実行し、{__cmd:id, ok:bool} を stdout へ返す。
//   情報出力ループと競合しない（実行はメインスレッドのみ）。
// - コマンド実行後は情報を即時再送し、700ms 後にもう一度送る
//   （操作結果がスマホ表示へポーリング周期を待たず反映される）。
// ============================================================
function buildWorkerScript() {
    return `
$ErrorActionPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch {}
try { $OutputEncoding = [System.Text.Encoding]::UTF8 } catch {}
$cs = @'
${CS_CODE}
'@
try { Add-Type -TypeDefinition $cs -Language CSharp } catch {}
${ACTION_PS}
# ---- SMTC 初期化 ----
$script:smtcMgr = $null
$script:smtcOk = $false
$script:awaitFn = $null
try {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    $generic = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -like 'IAsyncOperation*' })[0]
    $script:awaitFn = { param($op, $type) $t = $generic.MakeGenericMethod($type); $task = $t.Invoke($null, @($op)); $task.Wait(-1) | Out-Null; $task.Result }
    [void][Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
    $script:smtcMgr = & $script:awaitFn ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])
    if ($script:smtcMgr) { $script:smtcOk = $true }
} catch { $script:smtcOk = $false }

function Get-MediaInfo {
    if ($script:smtcOk -and $script:smtcMgr) {
        try {
            $session = $script:smtcMgr.GetCurrentSession()
            if ($session) {
                $props = & $script:awaitFn ($session.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])
                $playback = $session.GetPlaybackInfo()
                $status = [string]$playback.PlaybackStatus
                $shuffle = $false
                $repeat = 'None'
                try { $shuffle = [bool]$playback.IsShuffleActive } catch {}
                try { $repeat = [string]$playback.AutoRepeatMode } catch {}
                $posSec = -1.0
                $durSec = -1.0
                try {
                    $tl = $session.GetTimelineProperties()
                    if ($tl) {
                        $posSec = [math]::Round(($tl.Position - $tl.StartTime).TotalSeconds, 1)
                        $durSec = [math]::Round(($tl.EndTime - $tl.StartTime).TotalSeconds, 1)
                        # ★ Position は LastUpdatedTime 時点の値。再生中は現在時刻まで
                        #   前進させないと、古い位置を「今の位置」として送ってしまい
                        #   歌詞が巻き戻る。LastUpdatedTime が取れなければ従来どおり。
                        if ($status -eq 'Playing' -and $posSec -ge 0) {
                            try {
                                $rate = 1.0
                                try { if ($playback.PlaybackRate) { $rate = [double]$playback.PlaybackRate } } catch {}
                                if ($rate -le 0) { $rate = 1.0 }
                                $elapsed = ([DateTimeOffset]::Now - $tl.LastUpdatedTime).TotalSeconds
                                if ($elapsed -gt 0) {
                                    $advanced = $posSec + $elapsed * $rate
                                    if ($durSec -gt 0 -and $advanced -gt $durSec) { $advanced = $durSec }
                                    if ($advanced -lt 0) { $advanced = 0 }
                                    $posSec = [math]::Round($advanced, 1)
                                }
                            } catch {}
                        }
                    }
                } catch {}
                return @{ available = $true; title = [string]$props.Title; artist = [string]$props.Artist; album = [string]$props.AlbumTitle; app = [string]$session.SourceAppUserModelId; status = $status; playing = ($status -eq 'Playing'); positionSec = $posSec; durationSec = $durSec; shuffle = $shuffle; repeat = $repeat }
            }
        } catch {}
    }
    try {
        $sp = Get-Process -Name 'Spotify' -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowTitle -and $_.MainWindowTitle -ne 'Spotify' -and $_.MainWindowTitle -ne 'Spotify Premium' } | Select-Object -First 1
        if ($sp) {
            $parts = $sp.MainWindowTitle -split ' - ', 2
            if ($parts.Count -eq 2) { return @{ available = $true; title = $parts[1]; artist = $parts[0]; album = ''; app = 'Spotify'; status = 'Playing'; playing = $true; positionSec = -1.0; durationSec = -1.0 } }
            return @{ available = $true; title = $sp.MainWindowTitle; artist = ''; album = ''; app = 'Spotify'; status = 'Playing'; playing = $true; positionSec = -1.0; durationSec = -1.0 }
        }
    } catch {}
    return @{ available = $false; title = ''; artist = ''; album = ''; app = ''; status = ''; playing = $false; positionSec = -1.0; durationSec = -1.0 }
}

function Send-Info {
    try {
        $fgProcess = ''
        $fgTitle = ''
        try {
            $pidFg = [PaaWin]::FgPid()
            $proc = Get-Process -Id $pidFg -ErrorAction SilentlyContinue
            if ($proc) { $fgProcess = [string]$proc.ProcessName }
            $fgTitle = [PaaWin]::FgTitle()
        } catch {}
        $volLevel = -1
        $volMuted = $false
        try {
            $volLevel = [math]::Round([PaaAudio]::GetLevel() * 100)
            $volMuted = [PaaAudio]::GetMute()
        } catch {}
        $media = Get-MediaInfo
        $obj = @{
            foreground = @{ process = $fgProcess; title = $fgTitle }
            volume = @{ level = $volLevel; muted = $volMuted }
            media = $media
        }
        [Console]::Out.WriteLine(($obj | ConvertTo-Json -Compress))
        [Console]::Out.Flush()
    } catch {}
}

# ---- stdin コマンド受信スレッド（別 Runspace） ----
$script:cmdQueue = [System.Collections.Concurrent.ConcurrentQueue[string]]::new()
try {
    $rs = [runspacefactory]::CreateRunspace()
    $rs.ApartmentState = 'MTA'
    $rs.ThreadOptions = 'ReuseThread'
    $rs.Open()
    $rs.SessionStateProxy.SetVariable('cmdQueue', $script:cmdQueue)
    $reader = [powershell]::Create()
    $reader.Runspace = $rs
    [void]$reader.AddScript({
        while ($true) {
            $line = [Console]::In.ReadLine()
            if ($null -eq $line) { break }
            if ($line.Length -gt 0) { $cmdQueue.Enqueue($line) }
        }
    })
    [void]$reader.BeginInvoke()
} catch {}

$nextInfoAt = [DateTime]::UtcNow
$extraInfoAt = $null
while ($true) {
    # コマンド処理（溜まっている分を全部）
    $line = $null
    while ($script:cmdQueue.TryDequeue([ref]$line)) {
        $cmdId = $null
        $ok = $false
        try {
            $cmd = $line | ConvertFrom-Json
            $cmdId = $cmd.id
            if ($cmd.mode -eq '__refresh') {
                $ok = $true
            } else {
                $params = @{}
                if ($cmd.params) {
                    foreach ($prop in $cmd.params.PSObject.Properties) {
                        $params[$prop.Name] = [string]$prop.Value
                    }
                }
                $ok = Invoke-PaaAction ([string]$cmd.mode) $params
            }
        } catch { $ok = $false }
        try {
            [Console]::Out.WriteLine((@{ __cmd = $cmdId; ok = [bool]$ok } | ConvertTo-Json -Compress))
            [Console]::Out.Flush()
        } catch {}
        # 操作結果を即時反映: すぐ1回 + 700ms後にもう1回
        $nextInfoAt = [DateTime]::UtcNow
        $extraInfoAt = [DateTime]::UtcNow.AddMilliseconds(700)
    }
    $now = [DateTime]::UtcNow
    if ($now -ge $nextInfoAt -or ($extraInfoAt -and $now -ge $extraInfoAt)) {
        Send-Info
        if ($now -ge $nextInfoAt) { $nextInfoAt = $now.AddMilliseconds(1500) }
        if ($extraInfoAt -and $now -ge $extraInfoAt) { $extraInfoAt = $null }
    }
    Start-Sleep -Milliseconds 30
}
`;
}

// ============================================================
// ワンショット操作用 PowerShell（フォールバック）
// ============================================================
function buildActionScript() {
    return `
param([string]$Mode)
$ErrorActionPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch {}
$cs = @'
${CS_CODE}
'@
try { Add-Type -TypeDefinition $cs -Language CSharp } catch {}
$script:smtcMgr = $null
$script:awaitFn = $null
${ACTION_PS}
$params = @{}
foreach ($name in @('PAA_MEDIA','PAA_VALUE','PAA_PROCESS','PAA_TITLE','PAA_KEYS','PAA_OP')) {
    $params[$name] = [string][Environment]::GetEnvironmentVariable($name)
}
if (Invoke-PaaAction $Mode $params) { Write-Output 'OK' } else { Write-Output 'NG' }
`;
}

let workerScriptPath = null;
let actionScriptPath = null;
function ensureScripts() {
    if (!IS_WIN) return;
    const dir = os.tmpdir();
    if (!workerScriptPath) {
        workerScriptPath = path.join(dir, 'paadesk_win_worker.ps1');
        fs.writeFileSync(workerScriptPath, '\uFEFF' + buildWorkerScript(), 'utf8');
    }
    if (!actionScriptPath) {
        actionScriptPath = path.join(dir, 'paadesk_win_action.ps1');
        fs.writeFileSync(actionScriptPath, '\uFEFF' + buildActionScript(), 'utf8');
    }
}

// ============================================================
// ワーカー管理
// ============================================================
let workerProc = null;
let workerWanted = false;      // 情報タイル用に必要
let workerWantedForActions = false; // 操作用に常駐させたい（初回操作後に立つ）
let workerReady = false;       // 最初の情報行を受けたら true
const pendingCmds = new Map(); // id -> {resolve, timer}
let cmdSeq = 0;
let restartTimer = null;
let listener = null;
let latestWin = { volume: null, media: null, foreground: null };
let lastSentJson = {};
let lastMediaSig = '';
let lastMediaSentAt = 0;
let lastMediaPos = -1;

function setListener(cb) { listener = cb; }

function start() {
    if (!IS_WIN) return;
    workerWanted = true;
    startWorker();
}

function startWorker() {
    if (!IS_WIN) return;
    if (workerProc) return;
    try { ensureScripts(); } catch (e) {
        console.error('[WinHelper] スクリプト配置失敗:', e.message);
        scheduleRestart();
        return;
    }
    try {
        workerProc = spawn('powershell', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', workerScriptPath], {
            windowsHide: true,
            stdio: ['pipe', 'pipe', 'ignore'],
        });
        workerReady = false;
        if (workerProc.stdin) workerProc.stdin.on('error', () => {});
    } catch (e) {
        workerProc = null;
        scheduleRestart();
        return;
    }
    const rl = readline.createInterface({ input: workerProc.stdout });
    rl.on('line', (line) => {
        let obj = null;
        try { obj = JSON.parse(line); } catch (_) { return; }
        if (!obj) return;
        workerReady = true;
        // コマンド応答
        if (obj.__cmd !== undefined && obj.__cmd !== null) {
            const pending = pendingCmds.get(obj.__cmd);
            if (pending) {
                pendingCmds.delete(obj.__cmd);
                clearTimeout(pending.timer);
                pending.resolve(!!obj.ok);
            }
            return;
        }
        for (const key of ['volume', 'media', 'foreground']) {
            if (obj[key] === undefined) continue;
            const now = Date.now();
            const data = Object.assign({}, obj[key], { timestamp: now });
            if (key === 'media') data.positionAt = now;
            latestWin[key] = data;
            if (key === 'media') {
                // 位置だけの変化では通知しない（10秒同期 or シーク検知時のみ）
                const sigObj = Object.assign({}, obj[key]);
                delete sigObj.positionSec;
                const sig = JSON.stringify(sigObj);
                const pos = typeof obj[key].positionSec === 'number' ? obj[key].positionSec : -1;
                let seeked = false;
                if (lastMediaPos >= 0 && pos >= 0 && lastMediaSentAt > 0) {
                    const expected = lastMediaPos + (obj[key].playing ? (now - lastMediaSentAt) / 1000 : 0);
                    if (Math.abs(pos - expected) > 3) seeked = true;
                }
                if (sig === lastMediaSig && !seeked && now - lastMediaSentAt < 10000) continue;
                lastMediaSig = sig;
                lastMediaSentAt = now;
                lastMediaPos = pos;
                if (listener) { try { listener(key, data); } catch (_) {} }
                continue;
            }
            const s = JSON.stringify(obj[key]);
            if (lastSentJson[key] !== s) {
                lastSentJson[key] = s;
                if (listener) {
                    try { listener(key, latestWin[key]); } catch (_) {}
                }
            }
        }
    });
    const onGone = () => {
        workerProc = null;
        workerReady = false;
        // 応答待ちコマンドは失敗として解決（呼び出し側がフォールバック判断）
        for (const [id, pending] of pendingCmds) {
            clearTimeout(pending.timer);
            pending.resolve(null);
        }
        pendingCmds.clear();
        if (workerWanted || workerWantedForActions) scheduleRestart();
    };
    workerProc.on('close', onGone);
    workerProc.on('error', onGone);
}

function scheduleRestart() {
    if (restartTimer) return;
    restartTimer = setTimeout(() => {
        restartTimer = null;
        if ((workerWanted || workerWantedForActions) && !workerProc) startWorker();
    }, 5000);
}

function stop() {
    workerWanted = false;
    // 操作用に常駐している場合は止めない（次回操作を高速に保つ）
    if (workerWantedForActions) return;
    if (restartTimer) { clearTimeout(restartTimer); restartTimer = null; }
    if (workerProc) {
        try { workerProc.kill(); } catch (_) {}
        workerProc = null;
        workerReady = false;
    }
}

// 常駐ワーカーへコマンドを送る。応答が無ければ null（フォールバック用）
function sendWorkerCommand(mode, env, timeoutMs) {
    return new Promise((resolve) => {
        if (!workerProc || !workerReady || !workerProc.stdin || !workerProc.stdin.writable) {
            return resolve(null);
        }
        const id = ++cmdSeq;
        const timer = setTimeout(() => {
            pendingCmds.delete(id);
            resolve(null);
        }, timeoutMs || 8000);
        pendingCmds.set(id, { resolve, timer });
        try {
            workerProc.stdin.write(JSON.stringify({ id, mode, params: env || {} }) + '\n');
        } catch (_) {
            pendingCmds.delete(id);
            clearTimeout(timer);
            resolve(null);
        }
    });
}

// 操作直後の即時再取得（media/volume/foreground をポーリング周期待ちなしで）
function refreshNow() {
    if (!IS_WIN) return Promise.resolve(false);
    if (workerProc && workerReady) {
        return sendWorkerCommand('__refresh', {}, 3000).then(r => r === true);
    }
    // ワーカー起動直後なら少し待って再試行
    if (workerProc) {
        return new Promise((resolve) => {
            setTimeout(() => {
                if (workerProc && workerReady) {
                    sendWorkerCommand('__refresh', {}, 3000).then(r => resolve(r === true));
                } else resolve(false);
            }, 1000);
        });
    }
    return Promise.resolve(false);
}

function getLatest() { return latestWin; }
function isRunning() { return !!workerProc; }

// ============================================================
// ワンショット操作
// ============================================================
async function runActionScript(mode, env) {
    if (!IS_WIN) return false;
    // 常駐ワーカーが使えればそちらで実行（PowerShell起動+Add-Typeの遅延なし）
    if (workerProc && workerReady) {
        const r = await sendWorkerCommand(mode, env || {}, 8000);
        if (r !== null) return r;
        // タイムアウト/ワーカー死亡時のみワンショットへフォールバック
    } else {
        // 次回から高速化するためワーカーを裏で起動しておく（今回はワンショット）
        workerWantedForActions = true;
        try { startWorker(); } catch (_) {}
    }
    return runActionScriptOneShot(mode, env);
}

function runActionScriptOneShot(mode, env) {
    return new Promise((resolve) => {
        if (!IS_WIN) return resolve(false);
        try { ensureScripts(); } catch (e) { return resolve(false); }
        execFile('powershell', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', actionScriptPath, '-Mode', mode], {
            env: Object.assign({}, process.env, env || {}),
            timeout: 15000, // Add-Type のコンパイルが初回に遅い環境でも切れないように
            windowsHide: true,
        }, (err, stdout) => {
            resolve(!err && String(stdout || '').includes('OK'));
        });
    });
}

function sendMediaKey(mode) {
    return runActionScript('mediakey', { PAA_MEDIA: String(mode || 'playpause') });
}

// ============================================================
// ★ ショートカット送信（キー名 → 仮想キーコード）
//   旧方式（VBScript SendKeys）は Win キーを Ctrl+Esc で代用していたため
//   Win+D 等が壊れていた。keybd_event で全キーを同時押しする方式に刷新し、
//   Ctrl+Shift+Esc / Win+Shift+S のような3キー以上にも完全対応する。
// ============================================================
const VK_MAP = {
    'ctrl': 0x11, 'control': 0x11, 'lctrl': 0xA2, 'rctrl': 0xA3,
    'alt': 0x12, 'lalt': 0xA4, 'ralt': 0xA5,
    'shift': 0x10, 'lshift': 0xA0, 'rshift': 0xA1,
    'win': 0x5B, 'windows': 0x5B, 'meta': 0x5B, 'lwin': 0x5B, 'rwin': 0x5C,
    'esc': 0x1B, 'escape': 0x1B, 'tab': 0x09, 'enter': 0x0D, 'return': 0x0D,
    'space': 0x20, 'backspace': 0x08, 'bksp': 0x08,
    'delete': 0x2E, 'del': 0x2E, 'insert': 0x2D, 'ins': 0x2D,
    'home': 0x24, 'end': 0x23, 'pageup': 0x21, 'pgup': 0x21, 'pagedown': 0x22, 'pgdn': 0x22,
    'up': 0x26, 'down': 0x28, 'left': 0x25, 'right': 0x27,
    'arrowup': 0x26, 'arrowdown': 0x28, 'arrowleft': 0x25, 'arrowright': 0x27,
    'capslock': 0x14, 'numlock': 0x90, 'scrolllock': 0x91,
    'printscreen': 0x2C, 'prtsc': 0x2C, 'pause': 0x13, 'break': 0x13,
    'apps': 0x5D, 'menu': 0x5D,
    '-': 0xBD, '=': 0xBB, '[': 0xDB, ']': 0xDD, '\\': 0xDC, ';': 0xBA,
    "'": 0xDE, ',': 0xBC, '.': 0xBE, '/': 0xBF, '`': 0xC0,
    'numpad0': 0x60, 'numpad1': 0x61, 'numpad2': 0x62, 'numpad3': 0x63, 'numpad4': 0x64,
    'numpad5': 0x65, 'numpad6': 0x66, 'numpad7': 0x67, 'numpad8': 0x68, 'numpad9': 0x69,
    'multiply': 0x6A, 'add': 0x6B, 'subtract': 0x6D, 'decimal': 0x6E, 'divide': 0x6F,
    'volumemute': 0xAD, 'volumedown': 0xAE, 'volumeup': 0xAF,
    'medianext': 0xB0, 'mediaprev': 0xB1, 'mediastop': 0xB2, 'mediaplaypause': 0xB3,
};

function vkFor(token) {
    const t = String(token || '').toLowerCase().trim();
    if (!t) return null;
    if (VK_MAP[t] !== undefined) return VK_MAP[t];
    if (/^f([1-9]|1[0-9]|2[0-4])$/.test(t)) return 0x70 + parseInt(t.slice(1), 10) - 1;
    if (/^[a-z]$/.test(t)) return t.toUpperCase().charCodeAt(0);
    if (/^[0-9]$/.test(t)) return t.charCodeAt(0);
    return null;
}

function sendKeys(keys) {
    if (!IS_WIN) return Promise.resolve(false);
    if (!Array.isArray(keys) || keys.length === 0) return Promise.resolve(false);
    const codes = [];
    for (const k of keys) {
        const vk = vkFor(k);
        if (vk !== null) codes.push(vk);
    }
    if (codes.length === 0) return Promise.resolve(false);
    return runActionScript('sendkeys', { PAA_KEYS: codes.join(',') });
}

// ★ メディア操作（ポップアップ用）: 前後曲・再生停止はメディアキー、シークは SMTC
function mediaControl(action, value) {
    if (!IS_WIN) return Promise.resolve(false);
    if (action === 'shuffle') return runActionScript('shuffle', {});
    if (action === 'repeat') return runActionScript('repeat', {});
    if (action === 'volumeSet') {
        const v = Math.max(0, Math.min(100, Math.round(Number(value) || 0)));
        return runActionScript('setvolume', { PAA_VALUE: String(v) });
    }
    if (action === 'seekTo') {
        return runActionScript('seekto', { PAA_VALUE: String(Math.max(0, Number(value) || 0)) });
    }
    if (action === 'seekBy') {
        let cur = latestWin.media && typeof latestWin.media.positionSec === 'number'
            ? latestWin.media.positionSec : -1;
        if (cur < 0) return Promise.resolve(false);
        // 保持している位置は positionAt 時点の値なので現在まで前進させる
        if (latestWin.media.playing && latestWin.media.positionAt) {
            cur += Math.max(0, Date.now() - latestWin.media.positionAt) / 1000;
            const dur = latestWin.media.durationSec;
            if (typeof dur === 'number' && dur > 0) cur = Math.min(cur, dur);
        }
        const target = Math.max(0, cur + (Number(value) || 0));
        return runActionScript('seekto', { PAA_VALUE: String(target) });
    }
    return sendMediaKey(action); // playpause / next / prev / stop
}

function volumeAction(action) {
    if (!action) return Promise.resolve(false);
    const mode = action.mode || '';
    if (mode === 'set') return runActionScript('setvolume', { PAA_VALUE: String(Math.round(Number(action.value) || 0)) });
    if (mode === 'up') return runActionScript('volup', {});
    if (mode === 'down') return runActionScript('voldown', {});
    if (mode === 'mute') return runActionScript('setmute', { PAA_VALUE: 'on' });
    if (mode === 'unmute') return runActionScript('setmute', { PAA_VALUE: 'off' });
    if (mode === 'toggleMute') return runActionScript('setmute', { PAA_VALUE: 'toggle' });
    return Promise.resolve(false);
}

function windowAction(op) {
    if (!IS_WIN) return Promise.resolve(false);
    const allowed = ['minimize', 'maximize', 'restore', 'close', 'snapLeft', 'snapRight', 'alwaysOnTop'];
    if (!allowed.includes(op)) return Promise.resolve(false);
    return runActionScript('window', { PAA_OP: op });
}

function systemAction(op) {
    if (!IS_WIN) return Promise.resolve(false);
    const allowed = ['lock', 'sleep', 'shutdown', 'restart', 'muteMic',
        'brightnessUp', 'brightnessDown', 'screenshot', 'taskManager', 'settings', 'recycleEmpty'];
    if (!allowed.includes(op)) return Promise.resolve(false);
    return runActionScript('system', { PAA_OP: op });
}

function focusWindow(opts) {
    const o = opts || {};
    return runActionScript('focus', {
        PAA_PROCESS: String(o.process || ''),
        PAA_TITLE: String(o.title || ''),
    });
}

module.exports = {
    setListener,
    start,
    stop,
    getLatest,
    isRunning,
    sendMediaKey,
    mediaControl,
    sendKeys,
    volumeAction,
    focusWindow,
    windowAction,
    systemAction,
    refreshNow,
};
