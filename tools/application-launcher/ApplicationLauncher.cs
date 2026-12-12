using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Runtime.InteropServices;
using System.Windows.Forms;

internal static class ApplicationLauncher
{
    [DllImport("kernel32.dll")]
    private static extern IntPtr GetStdHandle(int kind);
    [DllImport("kernel32.dll")]
    private static extern uint GetFileType(IntPtr handle);
    [DllImport("kernel32.dll")]
    private static extern bool AttachConsole(uint processId);

    [STAThread]
    private static int Main(string[] args)
    {
        uint outputType = GetFileType(GetStdHandle(-11));
        bool desktop = Environment.UserInteractive && outputType != 1 && outputType != 3;
        try
        {
            string mode = args.FirstOrDefault();
            if (mode == "--desktop" || mode == "--headless" || mode == "--stop" || mode == "--stop-now")
            {
                desktop = mode == "--desktop";
                args = args.Skip(1).ToArray();
            }
            if (args.Length != 0 && (args.Length != 2 || args[0] != "--profile" ||
                String.IsNullOrWhiteSpace(args[1])))
            {
                Console.Error.WriteLine("Uso: CreatorContentHubLauncher.exe [--desktop|--headless|--stop|--stop-now] [--profile DIRETORIO]");
                return 2;
            }
            string profile = args.Length == 2 ? Path.GetFullPath(args[1]) :
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                             "CreatorContentHub", "Launcher");
            string root = AppDomain.CurrentDomain.BaseDirectory;
            string eventName;
            using (SHA256 hash = SHA256.Create())
                eventName = ProcessSession.Name + ".Stop." + BitConverter.ToString(hash.ComputeHash(
                    Encoding.UTF8.GetBytes(profile.TrimEnd('\\').ToUpperInvariant()))).Replace("-", "");
            if (mode == "--stop" || mode == "--stop-now")
            {
                using (var signal = EventWaitHandle.OpenExisting(mode == "--stop" ? eventName : eventName + ".Now")) signal.Set();
                return 0;
            }
            if (mode == "--headless" && outputType == 0) AttachConsole(0xffffffff);
            if (!ProcessSession.Enter())
            {
                if (desktop)
                {
                    EventWaitHandle existing;
                    if (EventWaitHandle.TryOpenExisting(ProcessSession.Name + ".Controls", out existing))
                        using (existing) existing.Set();
                }
                Console.Error.WriteLine("Launcher ja ativo para este usuario.");
                return 3;
            }
            using (var drain = new EventWaitHandle(false, EventResetMode.ManualReset, eventName))
            using (var immediate = new EventWaitHandle(false, EventResetMode.ManualReset, eventName + ".Now"))
            {
                if (!desktop)
                {
                    Console.CancelKeyPress += delegate(object sender, ConsoleCancelEventArgs e) { e.Cancel = true; drain.Set(); };
                    return Supervise(root, profile, eventName, immediate, null);
                }
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                using (var show = new EventWaitHandle(false, EventResetMode.AutoReset, ProcessSession.Name + ".Controls"))
                using (var window = new LauncherWindow(drain, immediate))
                {
                    var showWait = ThreadPool.RegisterWaitForSingleObject(show,
                        delegate { window.Dispatch(window.Reveal); }, null, Timeout.Infinite, false);
                    window.Shown += delegate {
                        Task.Run(delegate {
                            int result;
                            string message = null;
                            try { result = Supervise(root, profile, eventName, immediate, window); }
                            catch (Exception ex) { result = 1; message = ex.Message; ProcessSession.StopNow(); }
                            window.Dispatch(delegate { window.Finish(result, message); });
                        });
                    };
                    try { Application.Run(window); } finally { showWait.Unregister(null); }
                    return window.Result;
                }
            }
        }
        catch (Exception error)
        {
            Console.Error.WriteLine(error.Message);
            if (desktop) MessageBox.Show(error.Message, "Creator Content Hub", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return 1;
        }
        finally { ProcessSession.Release(); }
    }

    private static int Supervise(string root, string profile, string eventName, EventWaitHandle immediate, LauncherWindow window)
    {
        string system = Environment.SystemDirectory;
        var start = new ProcessStartInfo {
            FileName = Path.Combine(system, @"WindowsPowerShell\v1.0\powershell.exe"),
            Arguments = "-NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"" +
                        Path.Combine(root, @"launcher\launch.ps1") + "\"",
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            WorkingDirectory = root
        };
        start.EnvironmentVariables.Clear();
        foreach (string name in new[] { "SystemRoot", "WINDIR", "ComSpec", "TEMP", "TMP",
            "LOCALAPPDATA", "APPDATA", "USERPROFILE", "ProgramData", "ProgramFiles",
            "ProgramFiles(x86)", "CommonProgramFiles", "SystemDrive", "USERNAME", "USERDOMAIN",
            "PROCESSOR_ARCHITECTURE", "NUMBER_OF_PROCESSORS", "OS" })
        {
            string value = Environment.GetEnvironmentVariable(name);
            if (!String.IsNullOrEmpty(value)) start.EnvironmentVariables[name] = value;
        }
        start.EnvironmentVariables["PATH"] = system + ";" + Path.GetDirectoryName(system);
        start.EnvironmentVariables["PATHEXT"] = ".COM;.EXE;.BAT;.CMD";
        start.EnvironmentVariables["PSModulePath"] = Path.Combine(system, @"WindowsPowerShell\v1.0\Modules");
        start.EnvironmentVariables["CCH_LAUNCHER_PROFILE"] = profile;
        start.EnvironmentVariables["CCH_STOP_EVENT"] = eventName;
        using (var exited = new ManualResetEvent(false))
        using (Process child = new Process { StartInfo = start, EnableRaisingEvents = true })
        {
            string lastError = null;
            child.Exited += delegate { exited.Set(); };
            child.OutputDataReceived += delegate(object sender, DataReceivedEventArgs e) {
                if (e.Data == null) return;
                Console.WriteLine(e.Data);
                Uri uri;
                if (window != null && Uri.TryCreate(e.Data, UriKind.Absolute, out uri) &&
                    uri.Scheme == "http" && uri.Host == "127.0.0.1" && uri.AbsolutePath == "/" &&
                    uri.Query == "" && uri.Fragment == "" && uri.UserInfo == "")
                    window.Dispatch(delegate { window.Ready(uri); });
            };
            child.ErrorDataReceived += delegate(object sender, DataReceivedEventArgs e) {
                if (String.IsNullOrWhiteSpace(e.Data)) return;
                Console.Error.WriteLine(e.Data);
                Interlocked.Exchange(ref lastError, e.Data);
                if (window != null && e.Data.StartsWith("Encerramento solicitado.", StringComparison.Ordinal))
                    window.Dispatch(window.Draining);
            };
            child.Start();
            try {
                child.BeginOutputReadLine();
                child.BeginErrorReadLine();
                ProcessSession.Attach(child);
                child.StandardInput.WriteLine("CCH-START");
            } finally { child.StandardInput.Close(); }
            if (WaitHandle.WaitAny(new WaitHandle[] { immediate, exited }) == 0)
            {
                ProcessSession.StopNow();
                exited.WaitOne();
                return 4;
            }
            if (child.ExitCode != 0 && window != null)
                throw new InvalidOperationException(lastError ?? "Consulte os logs em " + Path.Combine(profile, "logs"));
            return child.ExitCode;
        }
    }
}
