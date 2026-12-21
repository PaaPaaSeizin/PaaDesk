using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Runtime.InteropServices;
using HIDMaestro;

// PaaDesk 仮想 Precision Touchpad ヘルパー（管理者権限）
//
// モード:
//   --daemon            常駐。127.0.0.1:8767 で待ち受け、接続ごとにセッション処理。
//                       タスクスケジューラ（最上位特権・ログオン時）から起動され、
//                       以後はUACなしで使える。
//   --install           タスクスケジューラへ常駐タスクを登録して起動（初回のみUAC）。
//   --connect <port> <token>
//                       PaaDeskへ逆接続する旧方式（常駐が使えない場合の予備）。
//   引数なし            stdin/stdout（手動確認用）
//
// 入力: 1行JSON init/touch/stop
// 出力: hello / ready / error

const int DaemonPort = 8767;
const string TaskName = "PaaDeskTouchpad";
const int HelperVersion = 2;

void Log(string msg)
{
    try
    {
        string path = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
            "PaaDeskTouchpad.log");
        var fi = new FileInfo(path);
        if (fi.Exists && fi.Length > 256 * 1024) fi.Delete();
        File.AppendAllText(path,
            DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss ") + msg + "\n");
    }
    catch { }
}

// 待機中はワーキングセットを返してメモリを小さく保つ（CPUは接続待ちで0%）
[DllImport("psapi.dll")]
static extern bool EmptyWorkingSet(IntPtr hProcess);
void TrimMemory()
{
    try
    {
        GC.Collect(2, GCCollectionMode.Forced, true, true);
        GC.WaitForPendingFinalizers();
        EmptyWorkingSet(Process.GetCurrentProcess().Handle);
    }
    catch { }
}

if (args.Length >= 1 && args[0] == "--install")
{
    string exe = Environment.ProcessPath!;
    // 旧常駐（コンソール窓あり等）を止めてから登録し直す
    foreach (var proc in Process.GetProcessesByName("PaaTouchpad"))
    {
        if (proc.Id == Environment.ProcessId) continue;
        try { proc.Kill(); proc.WaitForExit(3000); } catch { }
    }
    // ログオン時に最上位特権で常駐起動するタスクを登録（既存は上書き）
    var create = Process.Start(new ProcessStartInfo
    {
        FileName = "schtasks.exe",
        Arguments = $"/create /tn \"{TaskName}\" /tr \"\\\"{exe}\\\" --daemon\" " +
                    "/sc onlogon /rl highest /f",
        UseShellExecute = false,
        CreateNoWindow = true,
    })!;
    create.WaitForExit();
    if (create.ExitCode != 0) Environment.Exit(create.ExitCode);
    // 既定の「72時間で停止」「失敗したら終わり」を外す
    try
    {
        var tune = Process.Start(new ProcessStartInfo
        {
            FileName = "powershell.exe",
            Arguments = "-NoProfile -NonInteractive -Command \"" +
                "Set-ScheduledTask -TaskName '" + TaskName + "' -Settings (" +
                "New-ScheduledTaskSettingsSet " +
                "-ExecutionTimeLimit (New-TimeSpan -Seconds 0) " +
                "-RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) " +
                "-AllowStartIfOnBatteries -DontStopIfGoingOnBatteries " +
                "-StartWhenAvailable) | Out-Null\"",
            UseShellExecute = false,
            CreateNoWindow = true,
        })!;
        tune.WaitForExit(15000);
    }
    catch { }
    var run = Process.Start(new ProcessStartInfo
    {
        FileName = "schtasks.exe",
        Arguments = $"/run /tn \"{TaskName}\"",
        UseShellExecute = false,
        CreateNoWindow = true,
    })!;
    run.WaitForExit();
    Environment.Exit(run.ExitCode);
}

HMContext ctx;
try
{
    ctx = new HMContext();
    ctx.InstallDriver();
}
catch (Exception ex)
{
    Log("startup: " + ex);
    throw;
}
using var ctxGuard = ctx;

void RunSession(TextReader input, TextWriter output)
{
    void Send(string json)
    {
        lock (output) { output.WriteLine(json); output.Flush(); }
    }
    HMController? pad = null;
    HMTouchLayout? layout = null;
    void EnsurePad(double widthMm, double heightMm)
    {
        if (pad != null) return;
        widthMm = Math.Clamp(widthMm, 60, 300);
        heightMm = Math.Clamp(heightMm, 40, 300);
        var profile = new HMProfileBuilder()
            .Id("paadesk-touchpad").Name("PaaDesk Touchpad").Vendor("PaaDesk")
            .Vid(0x1209).Pid(0x5041)
            .ProductString("PaaDesk Touchpad").ManufacturerString("PaaDesk")
            .Type("touchpad").Connection("usb")
            .FromDescriptorBuilder(new HidDescriptorBuilder().Touchpad(
                contacts: 5, widthMm: (int)widthMm, heightMm: (int)heightMm))
            .Build();
        pad = ctx.CreateController(profile);
        layout = profile.Touch;
        Send("{\"type\":\"ready\"}");
    }
    try
    {
        string? line;
        while ((line = input.ReadLine()) != null)
        {
            if (string.IsNullOrWhiteSpace(line)) continue;
            JsonDocument doc;
            try { doc = JsonDocument.Parse(line); }
            catch { continue; }
            using (doc)
            {
                var root = doc.RootElement;
                var type = root.TryGetProperty("type", out var t) ? t.GetString() : "";
                if (type == "stop") break;
                if (type == "init")
                {
                    double w = root.TryGetProperty("widthMm", out var we) ? we.GetDouble() : 160;
                    double h = root.TryGetProperty("heightMm", out var he) ? he.GetDouble() : 90;
                    EnsurePad(w, h);
                    continue;
                }
                if (type == "touch")
                {
                    EnsurePad(160, 90);
                    var byId = new Dictionary<int, HMTouchContact>();
                    if (root.TryGetProperty("contacts", out var arr) &&
                        arr.ValueKind == JsonValueKind.Array)
                    {
                        foreach (var c in arr.EnumerateArray())
                        {
                            int id = c.TryGetProperty("id", out var ide) ? ide.GetInt32() : byId.Count;
                            id = Math.Clamp(id, 0, 15);
                            double x = c.TryGetProperty("x", out var xe) ? xe.GetDouble() : 0;
                            double y = c.TryGetProperty("y", out var ye) ? ye.GetDouble() : 0;
                            byId[id] = new HMTouchContact
                            {
                                Id = id,
                                X = (int)Math.Round(Math.Clamp(x, 0, 1) * layout!.X.Maximum),
                                Y = (int)Math.Round(Math.Clamp(y, 0, 1) * layout!.Y.Maximum),
                            };
                            if (byId.Count >= 5) break;
                        }
                    }
                    bool button = root.TryGetProperty("button", out var be) &&
                                  be.ValueKind == JsonValueKind.True;
                    pad!.SubmitTouch(byId.Values.ToArray(),
                        button ? HMMouseButtons.Left : HMMouseButtons.None);
                }
            }
        }
    }
    catch (Exception ex)
    {
        try
        {
            Send("{\"type\":\"error\",\"error\":\"" +
                JsonEncodedText.Encode(ex.GetType().Name + ": " + ex.Message) +
                "\"}");
        }
        catch { }
    }
    finally
    {
        try { pad?.SubmitTouch(ReadOnlySpan<HMTouchContact>.Empty); } catch { }
        try { pad?.Dispose(); } catch { }
    }
}

if (args.Length >= 1 && args[0] == "--daemon")
{
    var listener = new TcpListener(IPAddress.Loopback, DaemonPort);
    try { listener.Start(); }
    catch (Exception ex) { Log("listen: " + ex); throw; }
    TrimMemory();
    while (true)
    {
      try
      {
        using var client = listener.AcceptTcpClient();
        client.NoDelay = true;
        try
        {
            client.Client.SetSocketOption(
                SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
        }
        catch { }
        var stream = client.GetStream();
        using var reader = new StreamReader(stream, new UTF8Encoding(false));
        using var writer = new StreamWriter(stream, new UTF8Encoding(false))
        {
            AutoFlush = true,
            NewLine = "\n",
        };
        writer.WriteLine("{\"type\":\"hello\",\"version\":" + HelperVersion + "}");
        RunSession(reader, writer);
        // セッション終了後も常駐し続ける（次回UACなし）
        TrimMemory();
      }
      catch (Exception ex)
      {
        Log("daemon: " + ex);
        Thread.Sleep(500);
      }
    }
}
else if (args.Length >= 3 && args[0] == "--connect")
{
    int port = int.Parse(args[1]);
    string token = args[2];
    TcpClient? client = null;
    Exception? lastError = null;
    for (int attempt = 0; attempt < 25 && client == null; attempt++)
    {
        try
        {
            var c = new TcpClient();
            c.NoDelay = true;
            c.Connect("127.0.0.1", port);
            client = c;
        }
        catch (Exception ex)
        {
            lastError = ex;
            Thread.Sleep(200);
        }
    }
    if (client == null)
        throw new InvalidOperationException(
            "PaaDeskへ接続できませんでした: " + lastError?.Message);
    using (client)
    {
        var stream = client.GetStream();
        using var reader = new StreamReader(stream, new UTF8Encoding(false));
        using var writer = new StreamWriter(stream, new UTF8Encoding(false))
        {
            AutoFlush = true,
            NewLine = "\n",
        };
        writer.WriteLine("{\"type\":\"hello\",\"token\":\"" + JsonEncodedText.Encode(token) + "\"}");
        RunSession(reader, writer);
    }
}
else
{
    RunSession(Console.In, Console.Out);
}
