// WebView2 承载通话页面，初始化异步完成。切换页面或关闭窗口时需要同时处理尚未完成的初始化。
using System;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

sealed partial class Teacher {
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr LoadLibraryW(string lpLibFileName);

    static bool wv2LoaderReady;
    Panel rtcHost;
    WebView2 rtcWebView;
    bool rtcReady;

    // Extract embedded native WebView2Loader.dll (x64/x86) to %LOCALAPPDATA% and preload it so single-EXE WebView2 works without extra files.
    static void EnsureWebView2Loader() {
        if (wv2LoaderReady) return;
        string arch = Environment.Is64BitProcess ? "x64" : "x86";
        string resName = "WebView2Loader." + arch + ".dll";
        string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ClassBoardTeacher", "webview2", arch);
        Directory.CreateDirectory(dir);
        string dllPath = Path.Combine(dir, "WebView2Loader.dll");
        using (var src = Assembly.GetExecutingAssembly().GetManifestResourceStream(resName)) {
            if (src == null) throw new IOException("缺少内置 WebView2Loader 组件。");
            var needWrite = !File.Exists(dllPath) || new FileInfo(dllPath).Length != src.Length;
            if (needWrite) {
                try {
                    using (var dst = new FileStream(dllPath, FileMode.Create, FileAccess.Write, FileShare.Read)) {
                        src.CopyTo(dst);
                    }
                } catch (IOException) {
                    // Another running instance already loaded WebView2Loader.dll; reuse existing file.
                }
            }
        }
        if (LoadLibraryW(dllPath) == IntPtr.Zero) {
            throw new IOException("无法加载 WebView2Loader.dll，请确认系统已安装 Microsoft Edge WebView2 运行时。");
        }
        wv2LoaderReady = true;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    static async Task<bool> InstallEmbeddedWebView2Async() {
        string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ClassBoardTeacher", "webview2");
        Directory.CreateDirectory(dir);
        string setupPath = Path.Combine(dir, "MicrosoftEdgeWebview2Setup.exe");
        using (var src = Assembly.GetExecutingAssembly().GetManifestResourceStream("MicrosoftEdgeWebview2Setup.exe")) {
            if (src == null) return false;
            using (var dst = new FileStream(setupPath, FileMode.Create, FileAccess.Write, FileShare.Read)) {
                src.CopyTo(dst);
            }
        }
        return await Task.Run(() => {
            try {
                using (var p = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(setupPath, "/silent /install") {
                    UseShellExecute = false,
                    CreateNoWindow = true
                })) {
                    if (p == null) return false;
                    p.WaitForExit();
                }
                try {
                    return !string.IsNullOrEmpty(CoreWebView2Environment.GetAvailableBrowserVersionString());
                } catch {
                    return false;
                }
            } catch {
                return false;
            } finally {
                try { File.Delete(setupPath); } catch { }
            }
        });
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    // 控件创建与浏览器内核就绪是两个阶段，导航和脚本调用需要等待后者。
    async Task EnsureWebRtcViewAsync() {
        EnsureWebView2Loader();
        if (rtcHost == null || rtcHost.IsDisposed) {
            rtcHost = new Panel { Dock = DockStyle.Fill, BackColor = Color.Black, Visible = false };
            rtcWebView = new WebView2 { Dock = DockStyle.Fill, DefaultBackgroundColor = Color.Black };
            rtcHost.Controls.Add(rtcWebView);
            callStageHost.Controls.Add(rtcHost);
            rtcReady = false;
        }
        if (rtcReady && rtcWebView != null && rtcWebView.CoreWebView2 != null) return;
        try {
            if (string.IsNullOrEmpty(CoreWebView2Environment.GetAvailableBrowserVersionString())) {
                throw new WebView2RuntimeNotFoundException();
            }
            string userData = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ClassBoardTeacher", "WebView2Data");
            Directory.CreateDirectory(userData);
            var opts = new CoreWebView2EnvironmentOptions("--autoplay-policy=no-user-gesture-required");
            var env = await CoreWebView2Environment.CreateAsync(null, userData, opts);
            await rtcWebView.EnsureCoreWebView2Async(env);
        } catch (WebView2RuntimeNotFoundException) {
            throw new IOException("本机未安装 Microsoft Edge WebView2 运行时");
        } catch (FileNotFoundException ex) when (ex.HResult == unchecked((int)0x80070002)) {
            throw new IOException("本机未安装 Microsoft Edge WebView2 运行时");
        }
        var core = rtcWebView.CoreWebView2;
        core.Settings.AreDefaultContextMenusEnabled = false;
        core.Settings.AreDevToolsEnabled = false;
        core.Settings.IsStatusBarEnabled = false;
        core.Settings.IsZoomControlEnabled = false;
        core.WebMessageReceived += (s,e) => {
            if(!rtcActive||origin==null||!Uri.TryCreate(e.Source,UriKind.Absolute,out var source)||
               source.GetLeftPart(UriPartial.Authority)!=origin.GetLeftPart(UriPartial.Authority)||source.AbsolutePath!="/call")return;
            string state;
            try{state=e.TryGetWebMessageAsString();}catch(ArgumentException){return;}
            if(state=="classboard-call-connected"){
                SetCallState("视频通话已接通",NoticeTone.Success);
                SyncEmbeddedWebRtcMic(callMic.Checked);
            }
            else if(state=="classboard-call-ended")SetCallState("通话已结束",NoticeTone.Progress);
        };
        core.PermissionRequested += (s, e) => {
            if (e.PermissionKind == CoreWebView2PermissionKind.Microphone || e.PermissionKind == CoreWebView2PermissionKind.Camera) {
                e.State = CoreWebView2PermissionState.Allow;
            }
        };
        rtcReady = true;
    }

    // 将外层 WinForms「开启教师端麦克风」复选框状态同步到内嵌 WebView2 通话页。
    [MethodImpl(MethodImplOptions.NoInlining)]
    void SyncEmbeddedWebRtcMic(bool on) {
        try {
            if (rtcActive && rtcReady && rtcWebView != null && !rtcWebView.IsDisposed && rtcWebView.CoreWebView2 != null) {
                var _ = rtcWebView.CoreWebView2.ExecuteScriptAsync("if(typeof window.setNativeMic==='function')window.setNativeMic(" + (on ? "true" : "false") + ");");
            }
        } catch { }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    async Task StartEmbeddedWebRtcAsync(Item room, bool withVideo) {
        await EnsureWebRtcViewAsync();
        string mode = withVideo ? "embed" : "embeda";
        string url = new Uri(origin, "/call#" + room.Id + "/room/" + key + "/" + mode).AbsoluteUri;
        classroom.Visible = false;
        rtcHost.Visible = true;
        rtcHost.BringToFront();
        // Force fresh navigation even when re-entering the same room hash
        rtcWebView.CoreWebView2.Navigate("about:blank");
        await Task.Delay(60);
        if (!rtcActive || IsDisposed || rtcWebView == null || rtcWebView.IsDisposed) return;
        rtcWebView.CoreWebView2.Navigate(url);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    void StopEmbeddedWebRtcCore() {
        try {
            if (rtcReady && rtcWebView != null && !rtcWebView.IsDisposed && rtcWebView.CoreWebView2 != null) {
                var _ = rtcWebView.CoreWebView2.ExecuteScriptAsync("if(typeof current!=='undefined'&&current&&typeof stop==='function')stop(current,'已结束通话。');");
                rtcWebView.CoreWebView2.Navigate("about:blank");
            }
        } catch { }
        if (rtcHost != null && !rtcHost.IsDisposed) rtcHost.Visible = false;
        if (!classroom.IsDisposed) { classroom.Visible = true; classroom.BringToFront(); }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    void DisposeWebRtcView() {
        try {
            if (rtcWebView != null && !rtcWebView.IsDisposed) {
                StopEmbeddedWebRtcCore();
                rtcWebView.Dispose();
            }
        } catch { }
        rtcWebView = null;
        rtcReady = false;
        if (rtcHost != null && !rtcHost.IsDisposed) {
            try { rtcHost.Dispose(); } catch { }
        }
        rtcHost = null;
    }
}
