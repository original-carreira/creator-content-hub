using System;
using System.Diagnostics;
using System.Drawing;
using System.Threading;
using System.Windows.Forms;

internal sealed class LauncherWindow : Form
{
    private const string Product = "Creator Content Hub";
    private readonly Label status = new Label { AutoSize = true, MaximumSize = new Size(440, 0) };
    private readonly Button open = new Button { Text = "Abrir no navegador", AutoSize = true };
    private readonly Button drain = new Button { Text = "Aguardar e encerrar", AutoSize = true };
    private readonly Button immediate = new Button { Text = "Encerrar agora…", AutoSize = true };
    private readonly NotifyIcon tray;
    private readonly ContextMenuStrip menu = new ContextMenuStrip();
    private readonly ToolStripItem openItem, drainItem, immediateItem;
    private Uri address;
    private bool stopping, ended;
    public int Result { get; private set; }

    internal LauncherWindow(EventWaitHandle drainSignal, EventWaitHandle immediateSignal)
    {
        Text = Product;
        Icon = System.Drawing.Icon.ExtractAssociatedIcon(Application.ExecutablePath) ?? SystemIcons.Application;
        Font = SystemFonts.MessageBoxFont;
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoSize = true;
        AutoSizeMode = AutoSizeMode.GrowAndShrink;
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        var layout = new FlowLayoutPanel { AutoSize = true, FlowDirection = FlowDirection.TopDown,
            WrapContents = false, Padding = new Padding(16), Dock = DockStyle.Fill };
        var buttons = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0, 12, 0, 0) };
        buttons.Controls.AddRange(new Control[] { open, drain, immediate });
        layout.Controls.Add(status);
        layout.Controls.Add(buttons);
        Controls.Add(layout);
        menu.Items.Add("Mostrar controles", null, delegate { Reveal(); });
        openItem = menu.Items.Add(open.Text, null, delegate { OpenBrowser(); });
        menu.Items.Add(new ToolStripSeparator());
        drainItem = menu.Items.Add(drain.Text, null, delegate { Draining(); drainSignal.Set(); });
        immediateItem = menu.Items.Add(immediate.Text, null, delegate { ConfirmImmediate(immediateSignal); });
        tray = new NotifyIcon { Icon = Icon, ContextMenuStrip = menu, Visible = true };
        tray.DoubleClick += delegate { Reveal(); };
        open.Click += delegate { OpenBrowser(); };
        drain.Click += delegate { Draining(); drainSignal.Set(); };
        immediate.Click += delegate { ConfirmImmediate(immediateSignal); };
        open.Enabled = openItem.Enabled = false;
        SetStatus("Iniciando os serviços locais…", "Iniciando");
    }

    internal void Dispatch(Action action)
    {
        if (IsDisposed || Disposing || !IsHandleCreated) return;
        try { BeginInvoke(action); } catch (InvalidOperationException) { /* Window already closed. */ }
    }

    private void SetStatus(string message, string shortStatus)
    {
        status.Text = message;
        tray.Text = Product + " — " + shortStatus;
    }

    internal void Ready(Uri uri)
    {
        if (address != null || stopping || ended) return;
        address = uri;
        open.Enabled = openItem.Enabled = true;
        SetStatus("Em execução em " + uri.AbsoluteUri, "Em execução");
        OpenBrowser();
    }

    private void OpenBrowser()
    {
        if (address == null || ended) return;
        try { Process.Start(new ProcessStartInfo(address.AbsoluteUri) { UseShellExecute = true }); }
        catch (Exception) { SetStatus("Abra " + address.AbsoluteUri + " no navegador.", "Navegador indisponível"); Reveal(); }
    }

    internal void Reveal()
    {
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    internal void Draining()
    {
        if (ended || !immediate.Enabled) return;
        stopping = true;
        drain.Enabled = drainItem.Enabled = false;
        SetStatus("Aguardando a conclusão da tentativa em curso para encerrar.", "Aguardando o Job");
    }

    private void ConfirmImmediate(EventWaitHandle signal)
    {
        if (ended || !immediate.Enabled) return;
        Reveal();
        if (MessageBox.Show(this, "Interromper os serviços agora? Se houver um Job em curso, a fila avaliará a recuperação na próxima abertura.",
            "Encerrar agora", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
        stopping = true;
        immediate.Enabled = immediateItem.Enabled = drain.Enabled = drainItem.Enabled = false;
        SetStatus("Encerrando a sessão imediatamente…", "Encerrando");
        signal.Set();
    }

    internal void Finish(int result, string error)
    {
        ended = true;
        Result = result;
        if (error != null) {
            Reveal();
            SetStatus("Falha na execução.", "Falha");
            MessageBox.Show(this, error, Product, MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        if (error != null || !Visible) { Close(); return; }
        open.Enabled = drain.Enabled = immediate.Enabled = false;
        openItem.Enabled = drainItem.Enabled = immediateItem.Enabled = false;
        SetStatus("Serviços encerrados.", "Encerrado");
        var dismiss = new System.Windows.Forms.Timer { Interval = 1200 };
        dismiss.Tick += delegate { dismiss.Dispose(); Close(); };
        dismiss.Start();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (!ended && (e.CloseReason == CloseReason.UserClosing || e.CloseReason == CloseReason.None ||
                       e.CloseReason == CloseReason.TaskManagerClosing)) {
            e.Cancel = true;
            Hide();
            tray.ShowBalloonTip(2000, Product, "Os controles continuam na área de notificação.", ToolTipIcon.Info);
        }
        base.OnFormClosing(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) { tray.Dispose(); menu.Dispose(); }
        base.Dispose(disposing);
    }
}
