using Microsoft.Win32;
using NAudio.Wave;
using System.Collections.ObjectModel;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace OmniLink.Desktop;

public sealed class DeviceProfile
{
    public string Name { get; set; } = "Android device";
    public string Ip { get; set; } = "";
    public string DeviceId { get; set; } = "";
    public string DisplayName => Name + "  •  " + Ip;
}

public sealed class RemoteFileItem
{
    public string Name { get; set; } = "";
    public long Size { get; set; }
    public string Display => Name + "    (" + Size.ToString("N0") + " bytes)";
}

public partial class MainWindow : Window
{
    private bool _dark = true;
    private const int TcpPort = 43821;
    private const int DiscoveryPort = 43822;
    private string _pin = "";
    private readonly ObservableCollection<DeviceProfile> _devices = new();
    private readonly string _profilePath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "OmniLink", "devices.json");
    private string? _pendingFile;
    private TcpClient? _screenClient;
    private CancellationTokenSource? _screenCancellation;
    private Task? _screenTask;
    private WaveOutEvent? _audioOutput;
    private BufferedWaveProvider? _audioBuffer;

    public MainWindow()
    {
        InitializeComponent();
        DevicesBox.ItemsSource = _devices;
        LoadProfiles();
        _pendingFile = Environment.GetCommandLineArgs().Skip(1).FirstOrDefault(File.Exists);
        if (_pendingFile != null)
            ActivityText.Text = "Explorer file selected: " + Path.GetFileName(_pendingFile) + ". Connect to a phone to send it.";
    }

    private static async Task WriteLineAsync(NetworkStream stream, string value, CancellationToken cancellationToken = default)
    {
        byte[] data = Encoding.UTF8.GetBytes(value + "\n");
        await stream.WriteAsync(data, cancellationToken);
        await stream.FlushAsync(cancellationToken);
    }

    private static async Task<string> ReadLineAsync(NetworkStream stream, CancellationToken cancellationToken = default)
    {
        using var data = new MemoryStream();
        byte[] one = new byte[1];
        while (data.Length < 8192)
        {
            int count = await stream.ReadAsync(one, cancellationToken);
            if (count == 0) throw new IOException("Phone closed the connection.");
            if (one[0] == 10) break;
            if (one[0] != 13) data.WriteByte(one[0]);
        }
        return Encoding.UTF8.GetString(data.ToArray());
    }

    private static async Task ReadExactlyAsync(Stream stream, byte[] buffer, int count, CancellationToken cancellationToken = default)
    {
        int offset = 0;
        while (offset < count)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, count - offset), cancellationToken);
            if (read == 0) throw new EndOfStreamException("The phone disconnected during data transfer.");
            offset += read;
        }
    }

    private async Task<(TcpClient Client, NetworkStream Stream)> OpenAuthenticatedAsync(CancellationToken cancellationToken = default)
    {
        string ip = IpBox.Text.Trim();
        if (string.IsNullOrWhiteSpace(ip)) throw new InvalidOperationException("Discover or enter the phone's IP address first.");
        if (!IPAddress.TryParse(ip, out _)) throw new InvalidOperationException("The IP address is not valid.");
        var client = new TcpClient();
        try
        {
            await client.ConnectAsync(ip, TcpPort, cancellationToken);
            client.ReceiveTimeout = 15000;
            client.SendTimeout = 15000;
            var stream = client.GetStream();
            string challenge = await ReadLineAsync(stream, cancellationToken);
            var challengeParts = challenge.Split('|');
            if (challengeParts.Length != 2 || challengeParts[0] != "CHALLENGE")
                throw new UnauthorizedAccessException("Phone did not provide a valid authentication challenge.");
            byte[] nonce = DecodeBase64UrlBytes(challengeParts[1]);
            byte[] proof = HMACSHA256.HashData(Encoding.UTF8.GetBytes(_pin), nonce);
            await WriteLineAsync(stream, "AUTH|" + EncodeBase64Url(proof), cancellationToken);
            string auth = await ReadLineAsync(stream, cancellationToken);
            if (auth != "OK|AUTH") throw new UnauthorizedAccessException(auth);
            return (client, stream);
        }
        catch
        {
            client.Dispose();
            throw;
        }
    }

    private void LoadProfiles()
    {
        try
        {
            if (!File.Exists(_profilePath)) return;
            var items = JsonSerializer.Deserialize<List<DeviceProfile>>(File.ReadAllText(_profilePath));
            if (items == null) return;
            foreach (var item in items.Where(x => !string.IsNullOrWhiteSpace(x.Ip)))
                _devices.Add(item);
        }
        catch { ActivityText.Text = "Saved device profiles could not be read; new connections are still available."; }
    }

    private void SaveProfiles()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_profilePath)!);
            File.WriteAllText(_profilePath, JsonSerializer.Serialize(_devices, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch (Exception ex) { ActivityText.Text = "Could not save device profile: " + ex.Message; }
    }

    private void RememberDevice(string name, string ip, string deviceId)
    {
        var existing = _devices.FirstOrDefault(x => x.DeviceId == deviceId || x.Ip == ip);
        if (existing == null)
        {
            existing = new DeviceProfile();
            _devices.Add(existing);
        }
        existing.Name = name;
        existing.Ip = ip;
        if (!string.IsNullOrWhiteSpace(deviceId)) existing.DeviceId = deviceId;
        DevicesBox.SelectedItem = existing;
        SaveProfiles();
    }

    private async void Discover_Click(object sender, RoutedEventArgs e)
    {
        DiscoverButtonBusy(true);
        try
        {
            using var udp = new UdpClient();
            udp.EnableBroadcast = true;
            byte[] request = Encoding.UTF8.GetBytes("OMNILINK_DISCOVER");
            await udp.SendAsync(request, new IPEndPoint(IPAddress.Broadcast, DiscoveryPort));
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
            int found = 0;
            while (!timeout.IsCancellationRequested)
            {
                UdpReceiveResult packet;
                try { packet = await udp.ReceiveAsync(timeout.Token); }
                catch (OperationCanceledException) { break; }
                string[] parts = Encoding.UTF8.GetString(packet.Buffer).Split('|');
                if (parts.Length != 5 || parts[0] != "OMNILINK" || parts[1] != "1") continue;
                string ip = packet.RemoteEndPoint.Address.ToString();
                string name;
                try { name = DecodeBase64Url(parts[4]); } catch { name = "Android device"; }
                RememberDevice(name, ip, parts[3]);
                IpBox.Text = ip;
                found++;
            }
            ActivityText.Text = found > 0 ? "Discovered " + found + " OmniLink device(s) on the local network." : "No OmniLink phones found. Check Wi-Fi and start the phone's local server.";
        }
        catch (Exception ex) { ActivityText.Text = "Discovery failed: " + ex.Message; }
        finally { DiscoverButtonBusy(false); }
    }

    private void DiscoverButtonBusy(bool busy)
    {
        if (FindName("DiscoverButton") is System.Windows.Controls.Button button)
            button.IsEnabled = !busy;
    }

    private void DevicesBox_SelectionChanged(object sender, System.Windows.Controls.SelectionChangedEventArgs e)
    {
        if (DevicesBox.SelectedItem is DeviceProfile profile) IpBox.Text = profile.Ip;
    }

    private async void Connect_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new PinDialog { Owner = this };
        if (dialog.ShowDialog() != true) return;
        _pin = dialog.PinValue;
        try
        {
            var (client, stream) = await OpenAuthenticatedAsync();
            using (client)
            {
                await WriteLineAsync(stream, "STATUS");
                string response = await ReadLineAsync(stream);
                var parts = response.Split('|');
                if (parts.Length < 9 || parts[0] != "OK" || parts[1] != "STATUS")
                    throw new IOException(response);
                string name = DecodeBase64Url(parts[2]);
                BatteryValue.Text = parts[3] + "%";
                StorageValue.Text = parts[4] + " / " + parts[5] + " MB free";
                ChargingValue.Text = bool.TryParse(parts[6], out bool charging) && charging ? "Charging" : "On battery";
                PhoneNameValue.Text = name;
                ConnectionValue.Text = "Connected";
                StatusText.Text = "Connected to " + name + " (" + IpBox.Text.Trim() + ")";
                StatusDot.Fill = new SolidColorBrush(Color.FromRgb(75, 205, 145));
                ActivityText.Text = "Authenticated with Android " + parts[7] + ". Local device status received.";
                RememberDevice(name, IpBox.Text.Trim(), "");
            }
            if (_pendingFile != null && File.Exists(_pendingFile))
            {
                string pending = _pendingFile;
                _pendingFile = null;
                await SendFilePathAsync(pending);
            }
        }
        catch (Exception ex)
        {
            StatusText.Text = "Connection failed";
            ConnectionValue.Text = "Offline";
            StatusDot.Fill = Brushes.OrangeRed;
            MessageBox.Show(ex.Message, "OmniLink connection", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private async void SendClipboard_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            byte[] data = Encoding.UTF8.GetBytes(ClipboardBox.Text);
            var (client, stream) = await OpenAuthenticatedAsync();
            using (client)
            {
                await WriteLineAsync(stream, "CLIP");
                await WriteLineAsync(stream, data.Length.ToString());
                await stream.WriteAsync(data);
                await stream.FlushAsync();
                string response = await ReadLineAsync(stream);
                if (!response.StartsWith("OK|")) throw new IOException(response);
            }
            ActivityText.Text = "Clipboard text sent to Android.";
        }
        catch (Exception ex) { MessageBox.Show(ex.Message, "Clipboard transfer", MessageBoxButton.OK, MessageBoxImage.Error); }
    }

    private async void SendClipboardToAll_Click(object sender, RoutedEventArgs e)
    {
        if (_devices.Count == 0) { MessageBox.Show("Discover and save at least one phone first.", "OmniLink"); return; }
        byte[] payload = Encoding.UTF8.GetBytes(ClipboardBox.Text);
        if (payload.Length > 1000000) { MessageBox.Show("Clipboard text is limited to 1 MB.", "OmniLink"); return; }
        string originalIp = IpBox.Text;
        string originalPin = _pin;
        int sent = 0;
        var failures = new List<string>();
        foreach (var profile in _devices.ToList())
        {
            var dialog = new PinDialog(profile.Name) { Owner = this };
            if (dialog.ShowDialog() != true) { failures.Add(profile.Name + ": skipped"); continue; }
            try
            {
                IpBox.Text = profile.Ip;
                _pin = dialog.PinValue;
                var (client, stream) = await OpenAuthenticatedAsync();
                using (client)
                {
                    await WriteLineAsync(stream, "CLIP");
                    await WriteLineAsync(stream, payload.Length.ToString());
                    await stream.WriteAsync(payload);
                    await stream.FlushAsync();
                    string response = await ReadLineAsync(stream);
                    if (!response.StartsWith("OK|")) throw new IOException(response);
                }
                sent++;
            }
            catch (Exception ex) { failures.Add(profile.Name + ": " + ex.Message); }
        }
        IpBox.Text = originalIp;
        _pin = originalPin;
        ActivityText.Text = "Clipboard sent to " + sent + " of " + _devices.Count + " saved phone(s).";
        if (failures.Count > 0) MessageBox.Show(string.Join(Environment.NewLine, failures), "Group clipboard results", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private async void GetClipboard_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var (client, stream) = await OpenAuthenticatedAsync();
            using (client)
            {
                await WriteLineAsync(stream, "GETCLIP");
                string header = await ReadLineAsync(stream);
                var parts = header.Split('|');
                if (parts.Length != 3 || parts[0] != "OK" || parts[1] != "CLIP") throw new IOException(header);
                int length = int.Parse(parts[2]);
                if (length < 0 || length > 1000000) throw new IOException("Clipboard data is too large.");
                byte[] data = new byte[length];
                await ReadExactlyAsync(stream, data, length);
                ClipboardBox.Text = Encoding.UTF8.GetString(data);
                if (!string.IsNullOrEmpty(ClipboardBox.Text)) Clipboard.SetText(ClipboardBox.Text);
            }
            ActivityText.Text = "Clipboard text received from Android.";
        }
        catch (Exception ex) { MessageBox.Show(ex.Message, "Clipboard receive", MessageBoxButton.OK, MessageBoxImage.Warning); }
    }

    private async void SendFile_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog { Title = "Choose a file to send" };
        if (dialog.ShowDialog() == true) await SendFilePathAsync(dialog.FileName);
    }

    private async Task SendFilePathAsync(string path)
    {
        try
        {
            var info = new FileInfo(path);
            if (info.Length > 1024L * 1024L * 1024L) throw new IOException("Maximum supported file size is 1 GB.");
            var (client, stream) = await OpenAuthenticatedAsync();
            using (client)
            {
                await using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 131072, true);
                await WriteLineAsync(stream, "FILE");
                await WriteLineAsync(stream, Path.GetFileName(info.Name) + "|" + info.Length);
                await file.CopyToAsync(stream, 131072);
                await stream.FlushAsync();
                string response = await ReadLineAsync(stream);
                if (!response.StartsWith("OK|")) throw new IOException(response);
            }
            FileStatus.Text = "Sent " + info.Name + " (" + info.Length.ToString("N0") + " bytes).";
            ActivityText.Text = "File transfer completed.";
        }
        catch (Exception ex) { FileStatus.Text = "Transfer failed: " + ex.Message; }
    }

    private async void SendFileToAll_Click(object sender, RoutedEventArgs e)
    {
        if (_devices.Count == 0) { MessageBox.Show("Discover and save at least one phone first.", "OmniLink"); return; }
        var picker = new OpenFileDialog { Title = "Choose a file to send to saved phones" };
        if (picker.ShowDialog() != true) return;
        string originalIp = IpBox.Text;
        string originalPin = _pin;
        int sent = 0;
        var failures = new List<string>();
        foreach (var profile in _devices.ToList())
        {
            var dialog = new PinDialog(profile.Name) { Owner = this };
            if (dialog.ShowDialog() != true) { failures.Add(profile.Name + ": skipped"); continue; }
            try
            {
                IpBox.Text = profile.Ip;
                _pin = dialog.PinValue;
                await SendFilePathAsync(picker.FileName);
                if (FileStatus.Text.StartsWith("Transfer failed:")) throw new IOException(FileStatus.Text);
                sent++;
            }
            catch (Exception ex) { failures.Add(profile.Name + ": " + ex.Message); }
        }
        IpBox.Text = originalIp;
        _pin = originalPin;
        ActivityText.Text = "File sent to " + sent + " of " + _devices.Count + " saved phone(s).";
        if (failures.Count > 0) MessageBox.Show(string.Join(Environment.NewLine, failures), "Group file-transfer results", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private async void RefreshFiles_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var (client, stream) = await OpenAuthenticatedAsync();
            using (client)
            {
                await WriteLineAsync(stream, "LISTFILES");
                string header = await ReadLineAsync(stream);
                var parts = header.Split('|');
                if (parts.Length != 3 || parts[0] != "OK" || parts[1] != "LIST") throw new IOException(header);
                int count = int.Parse(parts[2]);
                if (count < 0 || count > 1000) throw new IOException("Invalid phone file list.");
                var result = new List<RemoteFileItem>();
                for (int i = 0; i < count; i++)
                {
                    var row = (await ReadLineAsync(stream)).Split('|');
                    if (row.Length < 2) continue;
                    result.Add(new RemoteFileItem { Name = DecodeBase64Url(row[0]), Size = long.Parse(row[1]) });
                }
                RemoteFilesList.ItemsSource = result;
                FileStatus.Text = result.Count + " file(s) available in the phone's OmniLink folder.";
            }
        }
        catch (Exception ex) { FileStatus.Text = "Could not list phone files: " + ex.Message; }
    }

    private async void DownloadFile_Click(object sender, RoutedEventArgs e)
    {
        if (RemoteFilesList.SelectedItem is not RemoteFileItem item)
        {
            MessageBox.Show("Select a file from the phone list first.", "OmniLink");
            return;
        }
        var dialog = new SaveFileDialog { FileName = item.Name, Title = "Save file from Android" };
        if (dialog.ShowDialog() != true) return;
        try
        {
            var (client, stream) = await OpenAuthenticatedAsync();
            using (client)
            {
                await WriteLineAsync(stream, "GETFILE|" + EncodeBase64Url(item.Name));
                string header = await ReadLineAsync(stream);
                var parts = header.Split('|');
                if (parts.Length != 4 || parts[0] != "OK" || parts[1] != "FILE") throw new IOException(header);
                long size = long.Parse(parts[2]);
                if (size < 0 || size > 1024L * 1024L * 1024L) throw new IOException("Unsupported file size.");
                string name = DecodeBase64Url(parts[3]);
                await using var output = new FileStream(dialog.FileName, FileMode.Create, FileAccess.Write, FileShare.None, 131072, true);
                byte[] buffer = new byte[131072];
                long remaining = size;
                while (remaining > 0)
                {
                    int take = (int)Math.Min(buffer.Length, remaining);
                    await ReadExactlyAsync(stream, buffer, take);
                    await output.WriteAsync(buffer.AsMemory(0, take));
                    remaining -= take;
                }
                FileStatus.Text = "Downloaded " + name + " (" + size.ToString("N0") + " bytes).";
            }
        }
        catch (Exception ex) { FileStatus.Text = "Download failed: " + ex.Message; }
    }

    private async void StartScreen_Click(object sender, RoutedEventArgs e)
    {
        await StopScreenInternalAsync();
        try
        {
            var connection = await OpenAuthenticatedAsync();
            _screenClient = connection.Client;
            await WriteLineAsync(connection.Stream, "SCREEN");
            string response = await ReadLineAsync(connection.Stream);
            if (response != "OK|SCREEN") throw new IOException(response);
            _screenCancellation = new CancellationTokenSource();
            try
            {
                _audioBuffer = new BufferedWaveProvider(new WaveFormat(44100, 16, 2))
                {
                    DiscardOnBufferOverflow = true,
                    BufferDuration = TimeSpan.FromSeconds(3)
                };
                _audioOutput = new WaveOutEvent();
                _audioOutput.Init(_audioBuffer);
                _audioOutput.Play();
            }
            catch (Exception audioError)
            {
                _audioOutput?.Dispose();
                _audioOutput = null;
                _audioBuffer = null;
                ActivityText.Text = "Screen connected; PC audio output unavailable: " + audioError.Message;
            }
            var token = _screenCancellation.Token;
            _screenTask = Task.Run(() => ScreenLoopAsync(connection.Stream, token), token);
            ActivityText.Text = "Receiving live screen and available media/game audio from Android.";
        }
        catch (Exception ex)
        {
            await StopScreenInternalAsync();
            MessageBox.Show(ex.Message, "Screen sharing", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private async Task ScreenLoopAsync(NetworkStream stream, CancellationToken token)
    {
        try
        {
            while (!token.IsCancellationRequested)
            {
                byte[] header = new byte[5];
                await ReadExactlyAsync(stream, header, 5, token);
                int length = IPAddress.NetworkToHostOrder(BitConverter.ToInt32(header, 1));
                if (length <= 0 || length > 8 * 1024 * 1024) throw new IOException("Invalid screen/audio packet.");
                byte[] bytes = new byte[length];
                await ReadExactlyAsync(stream, bytes, length, token);
                if (header[0] == (byte)'A')
                {
                    _audioBuffer?.AddSamples(bytes, 0, bytes.Length);
                    continue;
                }
                if (header[0] != (byte)'V') continue;
                var bitmap = new BitmapImage();
                using (var ms = new MemoryStream(bytes))
                {
                    bitmap.BeginInit();
                    bitmap.CacheOption = BitmapCacheOption.OnLoad;
                    bitmap.StreamSource = ms;
                    bitmap.EndInit();
                    bitmap.Freeze();
                }
                await Dispatcher.InvokeAsync(() => ScreenImage.Source = bitmap);
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            if (!token.IsCancellationRequested)
                await Dispatcher.InvokeAsync(() => ActivityText.Text = "Screen stream ended: " + ex.Message);
        }
    }

    private async void StopScreen_Click(object sender, RoutedEventArgs e) => await StopScreenInternalAsync();

    private async Task StopScreenInternalAsync()
    {
        try { _screenCancellation?.Cancel(); } catch { }
        try { _screenClient?.Close(); } catch { }
        if (_screenTask != null)
        {
            try { await _screenTask.WaitAsync(TimeSpan.FromSeconds(2)); } catch { }
        }
        _screenTask = null;
        _screenClient = null;
        _screenCancellation?.Dispose();
        _screenCancellation = null;
        ScreenImage.Source = null;
        try { _audioOutput?.Stop(); } catch { }
        try { _audioOutput?.Dispose(); } catch { }
        _audioOutput = null;
        _audioBuffer = null;
    }

    private static string EncodeBase64Url(string value) =>
        Convert.ToBase64String(Encoding.UTF8.GetBytes(value)).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    private static byte[] DecodeBase64UrlBytes(string value)
    {
        string base64 = value.Replace('-', '+').Replace('_', '/');
        base64 += new string('=', (4 - base64.Length % 4) % 4);
        return Convert.FromBase64String(base64);
    }

    private static string EncodeBase64Url(byte[] value) =>
        Convert.ToBase64String(value).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    private static string DecodeBase64Url(string value) => Encoding.UTF8.GetString(DecodeBase64UrlBytes(value));

    private void Theme_Click(object sender, RoutedEventArgs e)
    {
        _dark = !_dark;
        Background = _dark ? new SolidColorBrush(Color.FromRgb(16, 19, 26)) : Brushes.WhiteSmoke;
        Foreground = _dark ? Brushes.White : Brushes.Black;
    }

    protected override async void OnClosed(EventArgs e)
    {
        await StopScreenInternalAsync();
        base.OnClosed(e);
    }
}

public sealed class PinDialog : Window
{
    private readonly System.Windows.Controls.TextBox _input = new() {
        Width = 180, MaxLength = 6, FontSize = 22, Margin = new Thickness(0, 14, 0, 14), Padding = new Thickness(8)
    };
    public string PinValue => _input.Text;

    public PinDialog(string deviceName = "Android device")
    {
        Title = "Pair with " + deviceName;
        Width = 340;
        Height = 210;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Background = new SolidColorBrush(Color.FromRgb(28, 33, 44));
        Foreground = Brushes.White;
        var panel = new System.Windows.Controls.StackPanel { Margin = new Thickness(22) };
        panel.Children.Add(new System.Windows.Controls.TextBlock { Text = "Enter the six-digit PIN shown on " + deviceName + ".", TextWrapping = TextWrapping.Wrap });
        panel.Children.Add(_input);
        var button = new System.Windows.Controls.Button { Content = "Verify and connect", Padding = new Thickness(12, 8, 12, 8), HorizontalAlignment = HorizontalAlignment.Right };
        button.Click += (_, _) => { if (_input.Text.Length == 6) DialogResult = true; };
        panel.Children.Add(button);
        Content = panel;
    }
}
