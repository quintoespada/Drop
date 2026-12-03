using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Automation;
using System.Windows.Media;
using System.Windows.Interop;
using System.Windows.Threading;
using Drop.Core;
using Microsoft.Win32;
using Forms = System.Windows.Forms;

namespace Drop.Windows;

public partial class MainWindow : Window
{
    private readonly CancellationTokenSource _lifetime = new();
    private readonly ObservableCollection<DiscoveredPeer> _peers = new();
    private readonly Dictionary<IPAddress, long> _seen = new();
    private readonly DispatcherTimer _discoveryTimer;
    private DropSettings _settings = SettingsStore.Read();
    private string _publishedName;
    private Forms.NotifyIcon? _tray;
    private TcpListener? _listener;
    private TransferEngine? _engine;
    private Discovery? _discovery;
    private X509Certificate2? _certificate;
    private CancellationTokenSource? _active;
    private bool _listenerAvailable;
    private bool _initialised;
    private bool _settingsOpen;

    public MainWindow()
    {
        AccentPalette.Apply(_settings.AccentId);
        InitializeComponent();
        _publishedName = _settings.Name;
        Devices.ItemsSource = _peers;
        _peers.CollectionChanged += (_, _) => DeviceEmpty.Visibility = _peers.Count == 0 ?
            Visibility.Visible : Visibility.Collapsed;
        _discoveryTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(6) };
        _discoveryTimer.Tick += DiscoveryTick;
        Loaded += Start;
        Closed += (_, _) =>
        {
            _discoveryTimer.Stop();
            _lifetime.Cancel();
            _listener?.Stop();
            _discovery?.Dispose();
            _tray?.Dispose();
            // The process owns the certificate; keep it valid until cancelled work returns.
        };
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        int dark = 1;
        IntPtr handle = new WindowInteropHelper(this).Handle;
        if (DwmSetWindowAttribute(handle, 20, ref dark, sizeof(int)) != 0)
            _ = DwmSetWindowAttribute(handle, 19, ref dark, sizeof(int));
    }

    [DllImport("dwmapi.dll", ExactSpelling = true)]
    private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);

    private async void Start(object sender, RoutedEventArgs e)
    {
        if (_initialised) return;
        _initialised = true;
        ChooseButton.IsEnabled = false;
        try
        {
            _certificate = await Task.Run(() => TransferEngine.OpenIdentity(SettingsStore.DirectoryPath));
            if (_lifetime.IsCancellationRequested) { _certificate.Dispose(); return; }
            _engine = new TransferEngine(_certificate);
        }
        catch (Exception problem)
        {
            LocalStatus.Text = "Не удалось открыть ключ устройства.";
            ShowError(problem);
            return;
        }
        SetupTray();
        try
        {
            _listener = new TcpListener(IPAddress.Any, TransferEngine.TcpPort);
            _listener.Start(4);
            _listenerAvailable = true;
            _ = ListenAsync(_lifetime.Token);
        }
        catch (SocketException) { LastStatus.Text = "Порт 38472 недоступен: входящие файлы отключены."; }
        if (_listenerAvailable)
        {
            try
            {
                _discovery = new Discovery();
                _ = _discovery.RunAsync(() => Volatile.Read(ref _publishedName), peer =>
                {
                    _ = Dispatcher.InvokeAsync(() => RememberPeer(peer));
                }, _lifetime.Token);
            }
            catch (SocketException) { LastStatus.Text = "Автопоиск недоступен. Можно ввести IP вручную."; }
        }
        UpdateLocalStatus();
        ChooseButton.IsEnabled = true;
        _discoveryTimer.Start();
        DiscoveryTick(this, EventArgs.Empty);
    }

    private void SetupTray()
    {
        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Открыть Drop", null, (_, _) => _ = Dispatcher.InvokeAsync(Reveal));
        menu.Items.Add("Выход", null, (_, _) => _ = Dispatcher.InvokeAsync(Close));
        _tray = new Forms.NotifyIcon { Icon = System.Drawing.SystemIcons.Application, Text = "Drop", Visible = true, ContextMenuStrip = menu };
        _tray.DoubleClick += (_, _) => _ = Dispatcher.InvokeAsync(Reveal);
        _tray.BalloonTipClicked += (_, _) => _ = Dispatcher.InvokeAsync(Reveal);
    }

    private void Reveal()
    {
        Show();
        if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
        Activate();
    }

    private void HideClick(object sender, RoutedEventArgs e)
    {
        if (_tray is not null) Hide();
    }

    private async void DiscoveryTick(object? sender, EventArgs e)
    {
        UpdateLocalStatus();
        long threshold = Environment.TickCount64 - 21000;
        foreach (var old in _peers.Where(p => _seen[p.Ip] < threshold).ToArray())
        {
            _peers.Remove(old);
            _seen.Remove(old.Ip);
        }
        try { if (_discovery is not null) await _discovery.FindAsync(_lifetime.Token); }
        catch (Exception problem) when (problem is OperationCanceledException or ObjectDisposedException or SocketException) { }
    }

    private void RememberPeer(DiscoveredPeer peer)
    {
        if (_lifetime.IsCancellationRequested) return;
        _seen[peer.Ip] = Environment.TickCount64;
        int index = _peers.IndexOf(_peers.FirstOrDefault(existing => existing.Ip.Equals(peer.Ip))!);
        if (index >= 0)
        {
            if (_peers[index].Name != peer.Name) _peers[index] = peer;
        }
        else if (_peers.Count < 64) _peers.Add(peer);
        else _seen.Remove(peer.Ip);
    }

    private void UpdateLocalStatus()
    {
        try
        {
            var ips = LocalInterface.List().Select(a => a.Address.ToString()).Distinct().ToArray();
            string state = _listenerAvailable ? "Готов к приёму" : "Приём недоступен";
            LocalStatus.Text = ips.Length == 0 ? "Нет IPv4 в локальной сети" : state + "\nIP ПК: " + string.Join(", ", ips);
        }
        catch (NetworkInformationException) { LocalStatus.Text = "Не удалось проверить локальную сеть."; }
    }

    private void PeerSelected(object sender, SelectionChangedEventArgs e)
    {
        if (Devices.SelectedItem is DiscoveredPeer peer) PeerAddress.Text = peer.Ip.ToString();
    }

    private async Task ListenAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            TcpClient client;
            try { client = await _listener!.AcceptTcpClientAsync(token); }
            catch (Exception ex) when (token.IsCancellationRequested && ex is OperationCanceledException or SocketException or ObjectDisposedException) { break; }
            catch (SocketException)
            {
                try { await Task.Delay(350, token); }
                catch (OperationCanceledException) { break; }
                continue;
            }
            if (client.Client.RemoteEndPoint is not IPEndPoint ep || !LocalInterface.IsSameSubnet(ep.Address) || _active is not null || _settingsOpen)
            {
                client.Dispose();
                continue;
            }
            _ = IncomingAsync(client);
        }
    }

    private CancellationTokenSource BeginTransfer(string title)
    {
        var cts = CancellationTokenSource.CreateLinkedTokenSource(_lifetime.Token);
        _active = cts;
        TransferTitle.Text = title;
        TransferMeta.Text = "Подключение…";
        TransferBar.Value = 0;
        LastStatus.Text = "";
        ClearTrustedPairingCode();
        ChooseButton.IsEnabled = false;
        SettingsButton.IsEnabled = false;
        CancelButton.IsEnabled = true;
        return cts;
    }

    private void EndTransfer(CancellationTokenSource cts)
    {
        if (_active != cts) return;
        _active = null;
        cts.Dispose();
        ClearTrustedPairingCode();
        ChooseButton.IsEnabled = _engine is not null;
        SettingsButton.IsEnabled = true;
        CancelButton.IsEnabled = false;
    }

    private async Task IncomingAsync(TcpClient client)
    {
        using (client)
        {
            var cts = BeginTransfer("Входящее подключение");
            try
            {
                var pairing = new PendingPairing();
                string path = await _engine!.ReceiveAsync(client, _settings.DownloadDirectory, _settings.Name,
                    (peer, token) => ConfirmPeer(peer, pairing, token), OfferPrompt,
                    new Progress<TransferProgress>(p => UpdateProgress(p, cts)), cts.Token,
                    onPaired: (peer, token) => PersistPairedPeer(peer, pairing, token));
                TransferBar.Value = 100;
                TransferMeta.Text = "Принято и проверено";
                LastStatus.Text = "Сохранено: " + path;
                _tray?.ShowBalloonTip(4000, "Файл получен", Path.GetFileName(path), Forms.ToolTipIcon.Info);
            }
            catch (Exception ex) { ShowError(ex, cts); }
            finally { EndTransfer(cts); }
        }
    }

    private void ZoneDragOver(object sender, DragEventArgs e)
    {
        e.Effects = _active is null && _engine is not null && e.Data.GetDataPresent(DataFormats.FileDrop)
            ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private async void ZoneDrop(object sender, DragEventArgs e)
    {
        if (_active is null && e.Data.GetData(DataFormats.FileDrop) is string[] files)
            await SendSelected(files);
        e.Handled = true;
    }

    private async void ChooseClick(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog { Title = "Что отправить через Drop?", Multiselect = true, CheckFileExists = true };
        if (dialog.ShowDialog(this) == true) await SendSelected(dialog.FileNames);
    }

    private async Task SendSelected(string[] files)
    {
        if (_active is not null || _engine is null || files.Length == 0) return;
        if (!IPAddress.TryParse(PeerAddress.Text.Trim(), out var address) || !LocalInterface.IsSameSubnet(address) ||
            LocalInterface.List().Any(a => a.Address.Equals(address)))
        {
            LastStatus.Text = "Выбери телефон или введи его IPv4-адрес из той же локальной сети.";
            PeerAddress.Focus();
            return;
        }
        if (files.Any(file => !File.Exists(file)))
        {
            LastStatus.Text = "Пока можно отправлять только файлы. Папки не поддерживаются.";
            return;
        }
        var cts = BeginTransfer("Отправка на " + address);
        int sent = 0;
        try
        {
            foreach (string file in files)
            {
                TransferTitle.Text = Path.GetFileName(file);
                TransferMeta.Text = $"Ожидание получателя · {sent + 1}/{files.Length}";
                TransferBar.Value = 0;
                ClearTrustedPairingCode();
                var pairing = new PendingPairing();
                await _engine.SendAsync(address, file, _settings.Name, (peer, token) => ConfirmPeer(peer, pairing, token),
                    new Progress<TransferProgress>(p => UpdateProgress(p, cts)), cts.Token,
                    onPaired: (peer, token) => PersistPairedPeer(peer, pairing, token));
                sent++;
            }
            TransferBar.Value = 100;
            TransferMeta.Text = $"Подтверждено получателем: {sent}/{files.Length}";
            LastStatus.Text = "Передача завершена.";
        }
        catch (Exception ex)
        {
            ShowError(ex, cts);
            if (sent > 0) LastStatus.Text += $" До остановки отправлено: {sent}/{files.Length}.";
        }
        finally { EndTransfer(cts); }
    }

    private void UpdateProgress(TransferProgress progress, CancellationTokenSource cts)
    {
        if (_active != cts || cts.IsCancellationRequested) return;
        TransferTitle.Text = progress.FileName;
        double percent = progress.Total == 0 ? 100 : Math.Clamp(progress.Bytes * 100d / progress.Total, 0, 100);
        TransferBar.Value = percent;
        string direction = progress.Incoming ? "Приём" : "Отправка";
        string time = "—";
        if (progress.BytesPerSecond > 0 && double.IsFinite(progress.BytesPerSecond))
        {
            double seconds = Math.Clamp((progress.Total - progress.Bytes) / progress.BytesPerSecond, 0, 86400 * 365);
            TimeSpan estimate = TimeSpan.FromSeconds(seconds);
            time = estimate.TotalHours > 1 ? $"{estimate.TotalHours:F1} ч" : $"{estimate.Minutes}:{estimate.Seconds:00}";
        }
        TransferMeta.Text = $"{direction} · {percent:F0}% · {FormatSize(progress.Bytes)} / {FormatSize(progress.Total)} · {FormatSize(progress.BytesPerSecond)}/с · осталось {time}";
    }

    private void CancelClick(object sender, RoutedEventArgs e) => _active?.Cancel();

    private void ShowError(Exception error, CancellationTokenSource? transfer = null)
    {
        TransferMeta.Text = "Передача не завершена";
        LastStatus.Text = error switch
        {
            OperationCanceledException when transfer?.IsCancellationRequested == true => "Отменено.",
            OperationCanceledException => "Второе устройство не ответило вовремя.",
            SocketException => "Не удалось подключиться. Проверь IP, Wi-Fi и разрешение брандмауэра для частной сети.",
            AuthenticationException => "Не удалось установить защищённое соединение.",
            CryptographicException => "Не удалось открыть или проверить ключ Drop.",
            JsonException => "Получено повреждённое сообщение Drop.",
            IOException or UnauthorizedAccessException => error.Message,
            _ => "Не удалось завершить операцию."
        };
    }

    private void ClearTrustedPairingCode()
    {
        TrustedPairingCode.Text = "";
        TrustedPairingCode.Visibility = Visibility.Collapsed;
    }

    private sealed class PendingPairing
    {
        public string? Fingerprint { get; set; }
    }

    private async Task<bool> ConfirmPeer(RemoteIdentity peer, PendingPairing pairing, CancellationToken token)
    {
        string digest = string.Join(" ", Enumerable.Range(0, 8).Select(i => peer.PairingDigest.Substring(i * 8, 8)));
        bool trusted = await Dispatcher.InvokeAsync(() =>
        {
            if (!_settings.Trusted.Contains(peer.Fingerprint)) return false;
            token.ThrowIfCancellationRequested();
            TrustedPairingCode.Text = "Отпечаток для сверки на другом устройстве:\n" + digest;
            TrustedPairingCode.Visibility = Visibility.Visible;
            return true;
        }, DispatcherPriority.Normal, token);
        if (trusted) return true;
        var response = await AskAsync("Подтвердить устройство",
            $"Устройство «{peer.Name}» хочет подключиться. Сверь весь отпечаток на обоих экранах. Если хотя бы одна группа отличается, отклони подключение.",
            "Подключить", token, digest, true);
        if (response.Accepted && response.Remember) pairing.Fingerprint = peer.Fingerprint;
        return response.Accepted;
    }

    private async Task PersistPairedPeer(RemoteIdentity peer, PendingPairing pairing, CancellationToken token)
    {
        if (pairing.Fingerprint != peer.Fingerprint) return;
        await Dispatcher.InvokeAsync(() =>
        {
            token.ThrowIfCancellationRequested();
            if (_settings.Trusted.Count >= 256) { LastStatus.Text = "Список доверенных устройств заполнен."; return; }
            if (!_settings.Trusted.Add(peer.Fingerprint)) return;
            try { SettingsStore.Save(_settings); }
            catch (Exception problem) when (problem is IOException or UnauthorizedAccessException)
            { _settings.Trusted.Remove(peer.Fingerprint); LastStatus.Text = "Не удалось сохранить доверие."; }
        }, DispatcherPriority.Normal, token);
    }

    private async Task<bool> OfferPrompt(IncomingOffer offer, CancellationToken token) =>
        (await AskAsync("Входящий файл",
            $"«{offer.Peer.Name}» отправляет\n{offer.FileName}\nРазмер: {FormatSize(offer.Size)}",
            "Сохранить", token)).Accepted;

    private async Task<(bool Accepted, bool Remember)> AskAsync(string title, string text, string accept, CancellationToken token,
        string? fingerprint = null, bool remember = false)
    {
        var completion = new TaskCompletionSource<(bool, bool)>(TaskCreationOptions.RunContinuationsAsynchronously);
        Window? prompt = null;
        using var cancellation = token.Register(() =>
        {
            completion.TrySetCanceled(token);
            _ = Dispatcher.InvokeAsync(() => prompt?.Close());
        });
        await Dispatcher.InvokeAsync(() =>
        {
            if (token.IsCancellationRequested) return;
            Reveal();
            _tray?.ShowBalloonTip(4500, "Drop", title, Forms.ToolTipIcon.Info);
            prompt = Dialog(title);
            var content = new StackPanel { Margin = new Thickness(22) };
            content.Children.Add(new TextBlock { Text = text, Margin = new Thickness(0, 0, 0, 14) });
            if (fingerprint is not null)
            {
                var pairingCode = new TextBlock { Text = fingerprint, FontFamily = new FontFamily("Consolas"),
                    FontSize = 15, Margin = new Thickness(0, 0, 0, 14) };
                pairingCode.SetResourceReference(TextBlock.ForegroundProperty, "AccentBrush");
                content.Children.Add(pairingCode);
            }
            var check = new CheckBox { Content = "Запомнить устройство", Foreground = (Brush)FindResource("TextBrush"), Margin = new Thickness(0, 0, 0, 14) };
            if (remember) content.Children.Add(check);
            var actions = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
            var reject = new Button { Content = "Отклонить", Margin = new Thickness(0, 0, 8, 0) };
            var yes = new Button { Content = accept, Foreground = (Brush)FindResource("WindowBrush") };
            yes.SetResourceReference(Control.BackgroundProperty, "AccentBrush");
            reject.Click += (_, _) => prompt.Close();
            yes.Click += (_, _) => { completion.TrySetResult((true, check.IsChecked == true)); prompt.Close(); };
            actions.Children.Add(reject);
            actions.Children.Add(yes);
            content.Children.Add(actions);
            prompt.Content = content;
            prompt.KeyDown += (_, key) => { if (key.Key == System.Windows.Input.Key.Escape) prompt.Close(); };
            prompt.Closed += (_, _) => { completion.TrySetResult((false, false)); prompt = null; };
            prompt.Show();
        });
        return await completion.Task.ConfigureAwait(false);
    }

    private Window Dialog(string title) => new()
    {
        Owner = this, Title = title, Width = 480, SizeToContent = SizeToContent.Height,
        ResizeMode = ResizeMode.NoResize, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.CenterOwner,
        Background = (Brush)FindResource("WindowBrush"), Foreground = (Brush)FindResource("TextBrush"),
        FontFamily = new FontFamily("Segoe UI"), FontSize = 14
    };

    private void SettingsClick(object sender, RoutedEventArgs e)
    {
        var dialog = Dialog("Настройки Drop");
        var content = new StackPanel { Margin = new Thickness(22) };
        content.Children.Add(new TextBlock { Text = "Имя этого ПК", Margin = new Thickness(0, 0, 0, 6) });
        var name = new TextBox { Text = _settings.Name, MaxLength = 64 };
        content.Children.Add(name);
        content.Children.Add(new TextBlock { Text = "Папка для входящих файлов", Margin = new Thickness(0, 14, 0, 6) });
        var folder = new TextBlock { Text = _settings.DownloadDirectory, Margin = new Thickness(0, 0, 0, 8) };
        content.Children.Add(folder);
        var choose = new Button { Content = "Выбрать папку…", HorizontalAlignment = HorizontalAlignment.Left };
        choose.Click += (_, _) =>
        {
            var picker = new OpenFolderDialog { Title = "Папка для файлов Drop", Multiselect = false };
            if (Directory.Exists(folder.Text)) picker.InitialDirectory = folder.Text;
            if (picker.ShowDialog(dialog) == true) folder.Text = picker.FolderName;
        };
        content.Children.Add(choose);
        var forget = new CheckBox { Content = $"Забыть все доверенные устройства ({_settings.Trusted.Count})",
            Foreground = (Brush)FindResource("TextBrush"), Margin = new Thickness(0, 16, 0, 8) };
        content.Children.Add(forget);
        string accentId = _settings.AccentId;
        content.Children.Add(new TextBlock { Text = "Акцент", Margin = new Thickness(0, 9, 0, 6) });
        var swatches = new WrapPanel();
        foreach (var accent in AccentPalette.All)
        {
            var paletteOption = new RadioButton
            {
                GroupName = "DropAccent",
                IsChecked = accent.Id == accentId,
                ToolTip = accent.Label + " · " + accent.Hex,
                Style = (Style)FindResource("AccentSwatchStyle")
            };
            AutomationProperties.SetName(paletteOption, accent.Label + " " + accent.Hex);
            var row = new StackPanel { Orientation = Orientation.Horizontal };
            row.Children.Add(new Border { Width = 12, Height = 12, CornerRadius = new CornerRadius(6),
                Margin = new Thickness(0, 0, 5, 0), Background = AccentPalette.Brush(accent.Color) });
            row.Children.Add(new TextBlock { Text = accent.Label });
            paletteOption.Content = row;
            paletteOption.Checked += (_, _) =>
            {
                accentId = accent.Id;
                AccentPalette.Apply(accentId);
            };
            swatches.Children.Add(paletteOption);
        }
        content.Children.Add(swatches);
        content.Children.Add(new TextBlock { Text = "Приём временно приостановлен, пока открыты настройки.",
            Foreground = (Brush)FindResource("MutedBrush"), Margin = new Thickness(0, 5, 0, 0) });
        var error = new TextBlock { Margin = new Thickness(0, 8, 0, 8) };
        content.Children.Add(error);
        var save = new Button { Content = "Сохранить", HorizontalAlignment = HorizontalAlignment.Right,
            Foreground = (Brush)FindResource("WindowBrush"), IsDefault = true };
        save.SetResourceReference(Control.BackgroundProperty, "AccentBrush");
        save.Click += (_, _) =>
        {
            try
            {
                var replacement = new DropSettings { Name = TransferEngine.ValidateDeviceName(name.Text.Trim()), DownloadDirectory = folder.Text,
                    AccentId = accentId,
                    Trusted = forget.IsChecked == true ? new(StringComparer.Ordinal) : _settings.Trusted };
                SettingsStore.Save(replacement);
                _settings = replacement;
                Volatile.Write(ref _publishedName, replacement.Name);
                dialog.DialogResult = true;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or InvalidDataException)
            { error.Text = ex.Message; }
        };
        var actions = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
        var cancel = new Button { Content = "Отмена", IsCancel = true, Margin = new Thickness(0, 0, 8, 0) };
        actions.Children.Add(cancel);
        actions.Children.Add(save);
        content.Children.Add(actions);
        dialog.Content = content;
        _settingsOpen = true;
        try { dialog.ShowDialog(); }
        finally
        {
            AccentPalette.Apply(_settings.AccentId);
            _settingsOpen = false;
        }
    }

    private static string FormatSize(double size) =>
        size >= 1L << 30 ? $"{size / (1L << 30):F1} ГБ" :
        size >= 1L << 20 ? $"{size / (1L << 20):F1} МБ" :
        size >= 1L << 10 ? $"{size / (1L << 10):F1} КБ" : $"{size:F0} Б";
}
