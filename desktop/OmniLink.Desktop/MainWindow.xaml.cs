using Microsoft.Win32;
using NAudio.Wave;
using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Collections.ObjectModel;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace OmniLink.Desktop;

public sealed class DeviceProfile
{
    public string Name { get; set; } = "อุปกรณ์ Android";
    public string Ip { get; set; } = "";
    public string DeviceId { get; set; } = "";
    public string AvatarPath { get; set; } = "";
    public string Alias { get; set; } = "";
    public string ProtectedPin { get; set; } = "";
    [JsonIgnore] public string Pin { get; set; } = "";
    public string LastStatus { get; set; } = "รอตรวจสอบ";
    public string DisplayName => (string.IsNullOrWhiteSpace(Alias) ? Name : Alias) + "  •  " + Ip + (string.IsNullOrWhiteSpace(LastStatus) ? "" : "  •  " + LastStatus);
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
    private bool _discoveryRunning;
    private DispatcherTimer? _discoveryTimer;
    private PeerHost? _peerHost;
    private const int TcpPort = 43821;
    private const int DiscoveryPort = 43822;
    private string _pin = "";
    private readonly ObservableCollection<DeviceProfile> _devices = new();
    private readonly string _profilePath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Pegasus", "devices.json");
    private string? _pendingFile;
    private TcpClient? _screenClient;
    private CancellationTokenSource? _screenCancellation;
    private Task? _screenTask;
    private WaveOutEvent? _audioOutput;
    private BufferedWaveProvider? _audioBuffer;
    private TcpClient? _pcAudioClient;
    private WasapiLoopbackCapture? _pcAudioCapture;
    private CancellationTokenSource? _pcAudioCancellation;
    private Task? _pcAudioTask;
    private readonly ConcurrentQueue<byte[]> _pcAudioPackets = new();
    private readonly SemaphoreSlim _pcAudioSignal = new(0);

    public MainWindow()
    {
        InitializeComponent();
        DevicesBox.ItemsSource = _devices;
        GroupDevicesBox.ItemsSource = _devices;
        try
        {
            string appDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Pegasus");
            string persistentPin = SecretStore.LoadOrCreatePin(Path.Combine(appDir, "host-pin.dat"));
            string persistentDeviceId = SecretStore.LoadOrCreateDeviceId(Path.Combine(appDir, "host-device-id.dat"));
            _peerHost = new PeerHost(Environment.MachineName, Dispatcher, persistentPin, persistentDeviceId);
            _peerHost.Start();
            HostPinText.Text = "รหัสจับคู่คอมพิวเตอร์เครื่องนี้: " + _peerHost.Pin + " (คงเดิมหลังเปิดแอปใหม่)";
        }
        catch (Exception ex)
        {
            HostPinText.Text = "เปิดรับการเชื่อมต่อไม่ได้: " + ex.Message;
        }
        LoadProfiles();
        Loaded += async (_, _) =>
        {
            await DiscoverAndConnectAsync(true);
            _discoveryTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(30) };
            _discoveryTimer.Tick += async (_, _) => await DiscoverAndConnectAsync(true);
            _discoveryTimer.Start();
        };
        _pendingFile = Environment.GetCommandLineArgs().Skip(1).FirstOrDefault(File.Exists);
        if (_pendingFile != null)
            ActivityText.Text = "เลือกไฟล์จาก Explorer: " + Path.GetFileName(_pendingFile) + " เชื่อมต่ออุปกรณ์เพื่อส่งไฟล์";
    }

    private static async Task WriteLineAsync(Stream stream, string value, CancellationToken cancellationToken = default)
    {
        byte[] data = Encoding.UTF8.GetBytes(value + "\n");
        await stream.WriteAsync(data, cancellationToken);
        await stream.FlushAsync(cancellationToken);
    }

    private static async Task<string> ReadLineAsync(Stream stream, CancellationToken cancellationToken = default)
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
            if (read == 0) throw new EndOfStreamException("อุปกรณ์ตัดการเชื่อมต่อระหว่างรับส่งข้อมูล");
            offset += read;
        }
    }

    private async Task<(TcpClient Client, Stream Stream)> OpenAuthenticatedAsync(CancellationToken cancellationToken = default)
    {
        return await OpenAuthenticatedAsync(IpBox.Text.Trim(), _pin, cancellationToken);
    }

    private async Task<(TcpClient Client, Stream Stream)> OpenAuthenticatedAsync(string ip, string pin, CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(ip)) throw new InvalidOperationException("กรุณาค้นหาหรือกรอก IP ของอุปกรณ์ก่อน");
        if (!IPAddress.TryParse(ip, out _)) throw new InvalidOperationException("รูปแบบ IP ไม่ถูกต้อง");
        if (string.IsNullOrWhiteSpace(pin)) throw new InvalidOperationException("อุปกรณ์นี้ยังไม่ได้จับคู่ กรุณาใส่ PIN 6 หลัก");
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
            byte[] proof = HMACSHA256.HashData(Encoding.UTF8.GetBytes(pin), nonce);
            await WriteLineAsync(stream, "AUTH|" + EncodeBase64Url(proof), cancellationToken);
            string auth = await ReadLineAsync(stream, cancellationToken);
            if (auth != "OK|AUTH") throw new UnauthorizedAccessException(auth);
            byte[] sendKey = SecureRecordKeys.Derive(pin, nonce, "client-to-server");
            byte[] receiveKey = SecureRecordKeys.Derive(pin, nonce, "server-to-client");
            return (client, new SecureRecordStream(stream, receiveKey, sendKey));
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
            {
                try { item.Pin = string.IsNullOrWhiteSpace(item.ProtectedPin) ? "" : SecretStore.Unprotect(item.ProtectedPin); }
                catch { item.Pin = ""; item.LastStatus = "ต้องจับคู่ใหม่"; }
                _devices.Add(item);
            }
            if (_devices.Count > 0) DevicesBox.SelectedIndex = 0;
        }
        catch { ActivityText.Text = "อ่านรายการอุปกรณ์ที่บันทึกไว้ไม่ได้ แต่ยังเชื่อมต่ออุปกรณ์ใหม่ได้"; }
    }

    private void SaveProfiles()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_profilePath)!);
            foreach (var item in _devices)
                item.ProtectedPin = string.IsNullOrWhiteSpace(item.Pin) ? "" : SecretStore.Protect(item.Pin);
            File.WriteAllText(_profilePath, JsonSerializer.Serialize(_devices, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch (Exception ex) { ActivityText.Text = "บันทึกโปรไฟล์อุปกรณ์ไม่ได้: " + ex.Message; }
    }

    private void RememberDevice(string name, string ip, string deviceId, string pin = "")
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
        if (!string.IsNullOrWhiteSpace(pin)) existing.Pin = pin;
        DevicesBox.SelectedItem = existing;
        LoadSelectedAvatar(existing);
        SaveProfiles();
    }

    private async void Discover_Click(object sender, RoutedEventArgs e) => await DiscoverAndConnectAsync(false);

    private async Task DiscoverAndConnectAsync(bool startup)
    {
        if (_discoveryRunning) return;
        _discoveryRunning = true;
        DiscoverButtonBusy(true);
        try
        {
            using var udp = new UdpClient();
            udp.EnableBroadcast = true;
            byte[] request = Encoding.UTF8.GetBytes("OMNILINK_DISCOVER");
            await udp.SendAsync(request, new IPEndPoint(IPAddress.Broadcast, DiscoveryPort));
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(3));
            int found = 0;
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            while (!timeout.IsCancellationRequested)
            {
                UdpReceiveResult packet;
                try { packet = await udp.ReceiveAsync(timeout.Token); }
                catch (OperationCanceledException) { break; }
                string[] parts = Encoding.UTF8.GetString(packet.Buffer).Split('|');
                if (parts.Length != 5 || parts[0] != "OMNILINK" || parts[1] != "1") continue;
                if (_peerHost != null && parts[3] == _peerHost.DeviceId) continue;
                string ip = packet.RemoteEndPoint.Address.ToString();
                string name;
                try { name = DecodeBase64Url(parts[4]); } catch { name = "Pegasus device"; }
                if (!seen.Add(parts[3])) continue;
                RememberDevice(name, ip, parts[3]);
                found++;
            }

            int online = 0;
            int needsPairing = 0;
            var lines = new List<string>();
            foreach (var profile in _devices.ToList())
            {
                if (string.IsNullOrWhiteSpace(profile.Pin))
                {
                    profile.LastStatus = "ต้องใส่ PIN ครั้งแรก";
                    needsPairing++;
                    continue;
                }
                try
                {
                    using var timeoutConnect = new CancellationTokenSource(TimeSpan.FromSeconds(6));
                    var (client, stream) = await OpenAuthenticatedAsync(profile.Ip, profile.Pin, timeoutConnect.Token);
                    using (client)
                    {
                        await WriteLineAsync(stream, "STATUS", timeoutConnect.Token);
                        string response = await ReadLineAsync(stream, timeoutConnect.Token);
                        var fields = response.Split('|');
                        if (fields.Length < 9 || fields[0] != "OK" || fields[1] != "STATUS") throw new IOException(response);
                        profile.Name = DecodeBase64Url(fields[2]);
                        bool hasBattery = int.TryParse(fields[3], out int battery) && battery >= 0;
                        bool charging = bool.TryParse(fields[6], out var isCharging) && isCharging;
                        profile.LastStatus = "ออนไลน์" + (hasBattery ? $" • {battery}%" : "") + (charging ? " • กำลังชาร์จ" : "");
                        online++;
                        lines.Add(profile.Name + " • " + profile.Ip + " • " + profile.LastStatus);
                        if (DevicesBox.SelectedItem == profile) UpdateDeviceStatus(fields);
                    }
                }
                catch (Exception ex)
                {
                    profile.LastStatus = "ออฟไลน์";
                    lines.Add(profile.Name + " • " + profile.Ip + " • ออฟไลน์ (" + ex.Message + ")");
                }
            }
            SaveProfiles();
            GroupStatusText.Text = string.Join(Environment.NewLine, lines);
            DevicesBox.Items.Refresh();
            ActivityText.Text = $"ค้นพบ {found} เครื่อง • เชื่อมต่ออัตโนมัติได้ {online} เครื่อง • ต้องจับคู่ครั้งแรก {needsPairing} เครื่อง";
            if (found > 0 && IpBox.Text.Length == 0 && DevicesBox.SelectedItem is DeviceProfile selected) IpBox.Text = selected.Ip;
        }
        catch (Exception ex) { ActivityText.Text = "ค้นหาอุปกรณ์ไม่สำเร็จ: " + ex.Message; }
        finally { _discoveryRunning = false; DiscoverButtonBusy(false); }
    }

    private void UpdateDeviceStatus(string[] parts)
    {
        string name = DecodeBase64Url(parts[2]);
        int.TryParse(parts[3], out int battery);
        BatteryValue.Text = battery >= 0 ? battery + "%" : "ไม่มีข้อมูล";
        StorageValue.Text = parts[4] + " / " + parts[5] + " MB";
        ChargingValue.Text = battery < 0 ? "ไม่มีข้อมูล" : (bool.TryParse(parts[6], out bool charging) && charging ? "กำลังชาร์จ" : "ไม่ได้เสียบชาร์จ");
        PhoneNameValue.Text = name;
        ConnectionValue.Text = "ออนไลน์";
        StatusText.Text = "เชื่อมต่อกับ " + name;
        StatusDot.Fill = new SolidColorBrush(Color.FromRgb(75, 205, 145));
    }

    private void DiscoverButtonBusy(bool busy)
    {
        if (FindName("DiscoverButton") is System.Windows.Controls.Button button)
            button.IsEnabled = !busy;
    }

    private void DevicesBox_SelectionChanged(object sender, System.Windows.Controls.SelectionChangedEventArgs e)
    {
        if (DevicesBox.SelectedItem is DeviceProfile profile)
        {
            IpBox.Text = profile.Ip;
            LoadSelectedAvatar(profile);
        }
    }

    private void LoadSelectedAvatar(DeviceProfile profile)
    {
        SelectedDeviceName.Text = string.IsNullOrWhiteSpace(profile.Alias) ? profile.Name : profile.Alias;
        if (DeviceAliasBox != null) DeviceAliasBox.Text = profile.Alias;
        try
        {
            if (File.Exists(profile.AvatarPath))
            {
                var image = new BitmapImage();
                image.BeginInit();
                image.CacheOption = BitmapCacheOption.OnLoad;
                image.UriSource = new Uri(profile.AvatarPath);
                image.EndInit();
                image.Freeze();
                DeviceAvatar.Source = image;
            }
            else DeviceAvatar.Source = null;
        }
        catch { DeviceAvatar.Source = null; }
    }

    private void SaveProfileName_Click(object sender, RoutedEventArgs e)
    {
        if (DevicesBox.SelectedItem is not DeviceProfile profile)
        {
            MessageBox.Show("กรุณาเลือกอุปกรณ์ก่อน", "Pegasus");
            return;
        }
        string alias = DeviceAliasBox.Text.Trim();
        profile.Alias = alias.Length > 40 ? alias[..40] : alias;
        SaveProfiles();
        LoadSelectedAvatar(profile);
        DevicesBox.Items.Refresh();
        ActivityText.Text = "บันทึกชื่อเรียกอุปกรณ์แล้ว";
    }

    private void SetProfileImage_Click(object sender, RoutedEventArgs e)
    {
        if (DevicesBox.SelectedItem is not DeviceProfile profile)
        {
            MessageBox.Show("กรุณาค้นหาหรือเลือกอุปกรณ์ที่บันทึกไว้ก่อน", "Pegasus");
            return;
        }
        var dialog = new OpenFileDialog
        {
            Title = "เลือกรูปโปรไฟล์อุปกรณ์",
            Filter = "Images|*.png;*.jpg;*.jpeg;*.bmp;*.gif|All files|*.*"
        };
        if (dialog.ShowDialog() != true) return;
        try
        {
            string profileDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Pegasus", "profiles");
            Directory.CreateDirectory(profileDir);
            string extension = Path.GetExtension(dialog.FileName).ToLowerInvariant();
            if (extension is not (".png" or ".jpg" or ".jpeg" or ".bmp" or ".gif"))
                throw new IOException("กรุณาเลือกไฟล์ภาพ PNG, JPG, BMP หรือ GIF");
            string safeId = string.IsNullOrWhiteSpace(profile.DeviceId) ? profile.Ip.Replace('.', '_') : profile.DeviceId;
            string target = Path.Combine(profileDir, safeId + extension);
            File.Copy(dialog.FileName, target, true);
            profile.AvatarPath = target;
            SaveProfiles();
            LoadSelectedAvatar(profile);
        }
        catch (Exception ex) { MessageBox.Show(ex.Message, "รูปโปรไฟล์", MessageBoxButton.OK, MessageBoxImage.Error); }
    }

    private async void Connect_Click(object sender, RoutedEventArgs e)
    {
        var selectedProfile = DevicesBox.SelectedItem as DeviceProfile;
        string selectedIp = IpBox.Text.Trim();
        var dialog = selectedProfile != null && selectedProfile.Ip == selectedIp && !string.IsNullOrWhiteSpace(selectedProfile.Pin)
            ? null
            : new PinDialog(selectedProfile?.Name ?? selectedIp) { Owner = this };
        if (dialog != null && dialog.ShowDialog() != true) return;
        _pin = selectedProfile != null && selectedProfile.Ip == selectedIp && !string.IsNullOrWhiteSpace(selectedProfile.Pin)
            ? selectedProfile.Pin : dialog!.PinValue;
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
                BatteryValue.Text = int.TryParse(parts[3], out int battery) && battery >= 0 ? battery + "%" : "ไม่มีข้อมูล";
                StorageValue.Text = parts[4] + " / " + parts[5] + " MB ว่าง";
                ChargingValue.Text = battery < 0 ? "ไม่มีข้อมูล" : (bool.TryParse(parts[6], out bool charging) && charging ? "กำลังชาร์จ" : "ไม่ได้เสียบชาร์จ");
                PhoneNameValue.Text = name;
                ConnectionValue.Text = "เชื่อมต่อแล้ว";
                StatusText.Text = "เชื่อมต่อกับ " + name + " (" + IpBox.Text.Trim() + ")";
                StatusDot.Fill = new SolidColorBrush(Color.FromRgb(75, 205, 145));
                ActivityText.Text = "ยืนยันตัวตนกับอุปกรณ์แล้ว เวอร์ชันระบบ " + parts[7] + " ได้รับสถานะอุปกรณ์แล้ว";
                RememberDevice(name, IpBox.Text.Trim(), selectedProfile?.DeviceId ?? "", _pin);
                SaveProfiles();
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
            StatusText.Text = "เชื่อมต่อไม่สำเร็จ";
            ConnectionValue.Text = "ออฟไลน์";
            StatusDot.Fill = Brushes.OrangeRed;
            MessageBox.Show(ex.Message, "การเชื่อมต่อ Pegasus", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private async Task SendRemoteControlAsync(string command)
    {
        try
        {
            var (client, stream) = await OpenAuthenticatedAsync();
            using (client)
            {
                await WriteLineAsync(stream, command);
                string response = await ReadLineAsync(stream);
                if (!response.StartsWith("OK|", StringComparison.Ordinal))
                    throw new IOException(response);
                ControlStatusText.Text = "สำเร็จ: " + response;
                if (command == "INFO") DisplayRemoteInfo(response);
                if (command == "A11Y|SIZE")
                {
                    var size = response.Split('|');
                    if (size.Length == 5 && size[0] == "OK" && size[1] == "A11Y" && size[2] == "SIZE")
                        ControlInfoText.Text = "ขนาดหน้าจอ Android: " + size[3] + " × " + size[4] + " พิกเซล";
                }
            }
        }
        catch (Exception ex)
        {
            ControlStatusText.Text = "คำสั่งไม่สำเร็จ: " + ex.Message;
        }
    }

    private void DisplayRemoteInfo(string response)
    {
        try
        {
            var parts = response.Split('|');
            if (parts.Length != 3 || parts[1] != "INFO") throw new FormatException("รูปแบบข้อมูล INFO ไม่ถูกต้อง");
            string decoded = Encoding.UTF8.GetString(DecodeBase64UrlBytes(parts[2]));
            ControlInfoText.Text = string.Join(Environment.NewLine, decoded.Split('\n').Select(line =>
            {
                int split = line.IndexOf('=');
                return split > 0 ? line[..split] + ": " + line[(split + 1)..] : line;
            }));
        }
        catch (Exception ex) { ControlInfoText.Text = "อ่านสถานะไม่สำเร็จ: " + ex.Message; }
    }

    private async void TapScreen_Click(object sender, RoutedEventArgs e)
    {
        if (!int.TryParse(TapXBox.Text, out int x) || !int.TryParse(TapYBox.Text, out int y))
        {
            ControlStatusText.Text = "กรุณากรอกพิกัด X/Y เป็นตัวเลข";
            return;
        }
        await SendRemoteControlAsync("A11Y|TAP|" + x + "|" + y);
    }

    private async void SwipeScreen_Click(object sender, RoutedEventArgs e)
    {
        if (!int.TryParse(SwipeX1Box.Text, out int x1) || !int.TryParse(SwipeY1Box.Text, out int y1) ||
            !int.TryParse(SwipeX2Box.Text, out int x2) || !int.TryParse(SwipeY2Box.Text, out int y2))
        {
            ControlStatusText.Text = "กรุณากรอกพิกัดปัดหน้าจอเป็นตัวเลข";
            return;
        }
        await SendRemoteControlAsync("A11Y|SWIPE|" + x1 + "|" + y1 + "|" + x2 + "|" + y2 + "|350");
    }

    private async void TypeScreen_Click(object sender, RoutedEventArgs e)
    {
        if (RemoteTextBox.Text.Length == 0) return;
        await SendRemoteControlAsync("A11Y|TEXT|" + EncodeBase64Url(RemoteTextBox.Text));
    }

    private async void OpenScreenTarget_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrWhiteSpace(RemoteTargetBox.Text)) return;
        await SendRemoteControlAsync("A11Y|OPEN|" + EncodeBase64Url(RemoteTargetBox.Text.Trim()));
    }

    private async void ControlButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is System.Windows.Controls.Button button && button.Tag is string command)
            await SendRemoteControlAsync(command);
    }

    private async void ControlGroupButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not System.Windows.Controls.Button button || button.Tag is not string command) return;
        var targets = SelectedGroupTargets();
        if (targets.Count == 0)
        {
            ControlStatusText.Text = "ยังไม่มีอุปกรณ์ในกลุ่ม";
            return;
        }

        int succeeded = 0;
        var failures = new List<string>();
        foreach (var profile in targets)
        {
            try
            {
                string? profilePin = ResolveProfilePin(profile);
                if (profilePin == null) { failures.Add(profile.Name + ": ยกเลิกการจับคู่"); continue; }
                var (client, stream) = await OpenAuthenticatedAsync(profile.Ip, profilePin);
                using (client)
                {
                    await WriteLineAsync(stream, command);
                    string response = await ReadLineAsync(stream);
                    if (!response.StartsWith("OK|", StringComparison.Ordinal)) throw new IOException(response);
                    succeeded++;
                }
            }
            catch (Exception ex) { failures.Add(profile.Name + ": " + ex.Message); }
        }

        ControlStatusText.Text = "คำสั่งกลุ่มสำเร็จ " + succeeded + "/" + targets.Count + " เครื่อง";
        if (failures.Count > 0)
            MessageBox.Show(string.Join(Environment.NewLine, failures), "ผลคำสั่งกลุ่ม", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private async void SetVolume_Click(object sender, RoutedEventArgs e) =>
        await SendRemoteControlAsync("CTRL|VOLUME|music|" + ((int)RemoteVolumeSlider.Value).ToString());

    private async void SetBrightness_Click(object sender, RoutedEventArgs e) =>
        await SendRemoteControlAsync("CTRL|BRIGHTNESS|" + ((int)RemoteBrightnessSlider.Value).ToString());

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
            ActivityText.Text = "ส่งข้อความไปยังคลิปบอร์ดแล้ว";
        }
        catch (Exception ex) { MessageBox.Show(ex.Message, "ส่งคลิปบอร์ด", MessageBoxButton.OK, MessageBoxImage.Error); }
    }

    private async void RefreshAllDevices_Click(object sender, RoutedEventArgs e)
    {
        if (_devices.Count == 0)
        {
            GroupStatusText.Text = "กรุณาค้นหาและบันทึกอุปกรณ์ก่อน";
            return;
        }
        string originalIp = IpBox.Text;
        string originalPin = _pin;
        var lines = new List<string>();
        foreach (var profile in _devices.ToList())
        {
            string? profilePin = ResolveProfilePin(profile);
            if (profilePin == null) { profile.LastStatus = "รอจับคู่"; lines.Add(profile.Name + ": รอจับคู่"); continue; }
            try
            {
                IpBox.Text = profile.Ip;
                _pin = profilePin;
                var (client, stream) = await OpenAuthenticatedAsync();
                using (client)
                {
                    await WriteLineAsync(stream, "STATUS");
                    string response = await ReadLineAsync(stream);
                    var fields = response.Split('|');
                    if (fields.Length < 9 || fields[0] != "OK" || fields[1] != "STATUS") throw new IOException(response);
                    string name = DecodeBase64Url(fields[2]);
                    profile.Name = name;
                    profile.LastStatus = fields[3] + "% battery, " + (bool.TryParse(fields[6], out bool charging) && charging ? "charging" : "not charging");
                    lines.Add(name + " (" + profile.Ip + "): " + profile.LastStatus);
                }
            }
            catch (Exception ex)
            {
                profile.LastStatus = "Unavailable";
                lines.Add(profile.Name + " (" + profile.Ip + "): " + ex.Message);
            }
        }
        IpBox.Text = originalIp;
        _pin = originalPin;
        SaveProfiles();
        GroupStatusText.Text = string.Join(Environment.NewLine, lines);
    }

    private async void SendClipboardToAll_Click(object sender, RoutedEventArgs e)
    {
        var targets = SelectedGroupTargets();
        if (targets.Count == 0) { MessageBox.Show("กรุณาค้นหาและบันทึกอุปกรณ์อย่างน้อยหนึ่งเครื่องก่อน", "Pegasus"); return; }
        byte[] payload = Encoding.UTF8.GetBytes(ClipboardBox.Text);
        if (payload.Length > 1000000) { MessageBox.Show("ข้อความคลิปบอร์ดจำกัดที่ 1 MB", "Pegasus"); return; }
        string originalIp = IpBox.Text;
        string originalPin = _pin;
        int sent = 0;
        var failures = new List<string>();
        foreach (var profile in targets)
        {
            string? profilePin = ResolveProfilePin(profile);
            if (profilePin == null) { failures.Add(profile.Name + ": ยังไม่ได้จับคู่"); continue; }
            try
            {
                IpBox.Text = profile.Ip;
                _pin = profilePin;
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
        ActivityText.Text = "ส่งคลิปบอร์ดสำเร็จ " + sent + " จาก " + targets.Count + " เครื่องที่เลือก";
        if (failures.Count > 0) MessageBox.Show(string.Join(Environment.NewLine, failures), "ผลการส่งคลิปบอร์ดไปยังกลุ่ม", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private List<DeviceProfile> SelectedGroupTargets()
    {
        var selected = GroupDevicesBox.SelectedItems.Cast<DeviceProfile>().ToList();
        return selected.Count > 0 ? selected : _devices.ToList();
    }

    private string? ResolveProfilePin(DeviceProfile profile)
    {
        if (!string.IsNullOrWhiteSpace(profile.Pin)) return profile.Pin;
        var dialog = new PinDialog(profile.Name) { Owner = this };
        if (dialog.ShowDialog() != true) return null;
        profile.Pin = dialog.PinValue;
        SaveProfiles();
        return profile.Pin;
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
            ActivityText.Text = "รับข้อความคลิปบอร์ดจากอุปกรณ์แล้ว";
        }
        catch (Exception ex) { MessageBox.Show(ex.Message, "รับคลิปบอร์ด", MessageBoxButton.OK, MessageBoxImage.Warning); }
    }

    private async void SendFile_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog { Title = "เลือกไฟล์ที่ต้องการส่ง" };
        if (dialog.ShowDialog() == true) await SendFilePathAsync(dialog.FileName);
    }

    private async Task SendFilePathAsync(string path)
    {
        try
        {
            var info = new FileInfo(path);
            if (info.Length > 1024L * 1024L * 1024L) throw new IOException("ขนาดไฟล์สูงสุดที่รองรับคือ 1 GB");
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
            FileStatus.Text = "ส่งแล้ว " + info.Name + " (" + info.Length.ToString("N0") + " ไบต์)";
            ActivityText.Text = "รับส่งไฟล์เสร็จแล้ว";
        }
        catch (Exception ex) { FileStatus.Text = "ส่งไฟล์ไม่สำเร็จ: " + ex.Message; }
    }

    private async void SendFileToAll_Click(object sender, RoutedEventArgs e)
    {
        var targets = SelectedGroupTargets();
        if (targets.Count == 0) { MessageBox.Show("กรุณาค้นหาและบันทึกอุปกรณ์อย่างน้อยหนึ่งเครื่องก่อน", "Pegasus"); return; }
        var picker = new OpenFileDialog { Title = "เลือกไฟล์เพื่อส่งไปยังอุปกรณ์ที่บันทึกไว้" };
        if (picker.ShowDialog() != true) return;
        string originalIp = IpBox.Text;
        string originalPin = _pin;
        int sent = 0;
        var failures = new List<string>();
        foreach (var profile in targets)
        {
            string? profilePin = ResolveProfilePin(profile);
            if (profilePin == null) { failures.Add(profile.Name + ": ยังไม่ได้จับคู่"); continue; }
            try
            {
                IpBox.Text = profile.Ip;
                _pin = profilePin;
                await SendFilePathAsync(picker.FileName);
                if (FileStatus.Text.StartsWith("ส่งไฟล์ไม่สำเร็จ:")) throw new IOException(FileStatus.Text);
                sent++;
            }
            catch (Exception ex) { failures.Add(profile.Name + ": " + ex.Message); }
        }
        IpBox.Text = originalIp;
        _pin = originalPin;
        ActivityText.Text = "ส่งไฟล์สำเร็จ " + sent + " จาก " + targets.Count + " เครื่องที่เลือก";
        if (failures.Count > 0) MessageBox.Show(string.Join(Environment.NewLine, failures), "ผลการส่งไฟล์ไปยังกลุ่ม", MessageBoxButton.OK, MessageBoxImage.Information);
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
                if (count < 0 || count > 1000) throw new IOException("รายการไฟล์จากอุปกรณ์ไม่ถูกต้อง");
                var result = new List<RemoteFileItem>();
                for (int i = 0; i < count; i++)
                {
                    var row = (await ReadLineAsync(stream)).Split('|');
                    if (row.Length < 2) continue;
                    result.Add(new RemoteFileItem { Name = DecodeBase64Url(row[0]), Size = long.Parse(row[1]) });
                }
                RemoteFilesList.ItemsSource = result;
                FileStatus.Text = result.Count + " ไฟล์ในโฟลเดอร์ Pegasus ของอุปกรณ์";
            }
        }
        catch (Exception ex) { FileStatus.Text = "เรียกดูไฟล์ในอุปกรณ์ไม่ได้: " + ex.Message; }
    }

    private async void DownloadFile_Click(object sender, RoutedEventArgs e)
    {
        if (RemoteFilesList.SelectedItem is not RemoteFileItem item)
        {
            MessageBox.Show("กรุณาเลือกไฟล์จากรายการก่อน", "Pegasus");
            return;
        }
        var dialog = new SaveFileDialog { FileName = item.Name, Title = "บันทึกไฟล์จากอุปกรณ์" };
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
                if (size < 0 || size > 1024L * 1024L * 1024L) throw new IOException("ไม่รองรับขนาดไฟล์นี้");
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
                FileStatus.Text = "ดาวน์โหลดแล้ว " + name + " (" + size.ToString("N0") + " ไบต์)";
            }
        }
        catch (Exception ex) { FileStatus.Text = "ดาวน์โหลดไม่สำเร็จ: " + ex.Message; }
    }

    private async void StartPcAudio_Click(object sender, RoutedEventArgs e)
    {
        if (_pcAudioClient != null) return;
        try
        {
            var capture = new WasapiLoopbackCapture();
            var format = capture.WaveFormat;
            int audioBits = format.Encoding == WaveFormatEncoding.IeeeFloat ? 32 : format.BitsPerSample;
            if (format.Channels is < 1 or > 2 || audioBits is not (16 or 32) || (audioBits == 32 && format.Encoding != WaveFormatEncoding.IeeeFloat))
                throw new IOException("This playback device format is not supported. Use mono/stereo PCM16 or float32 audio.");
            var connection = await OpenAuthenticatedAsync();
            await WriteLineAsync(connection.Stream, "AUDIO_IN|" + format.SampleRate + "|" + format.Channels + "|" + audioBits);
            string response = await ReadLineAsync(connection.Stream);
            if (response != "OK|AUDIO_IN")
            {
                connection.Client.Dispose();
                capture.Dispose();
                throw new IOException(response);
            }
            _pcAudioClient = connection.Client;
            _pcAudioCapture = capture;
            _pcAudioCancellation = new CancellationTokenSource();
            while (_pcAudioSignal.Wait(0)) { }
            while (_pcAudioPackets.TryDequeue(out _)) { }
            capture.DataAvailable += (_, args) =>
            {
                if (args.BytesRecorded <= 0 || _pcAudioCancellation?.IsCancellationRequested == true) return;
                var packet = new byte[args.BytesRecorded];
                Buffer.BlockCopy(args.Buffer, 0, packet, 0, args.BytesRecorded);
                if (_pcAudioPackets.Count < 100)
                {
                    _pcAudioPackets.Enqueue(packet);
                    try { _pcAudioSignal.Release(); } catch (SemaphoreFullException) { }
                }
            };
            capture.RecordingStopped += (_, args) =>
            {
                if (args.Exception != null)
                    Dispatcher.Invoke(() => ActivityText.Text = "หยุดจับเสียงคอมพิวเตอร์: " + args.Exception.Message);
            };
            _pcAudioTask = Task.Run(() => PcAudioSendLoopAsync(connection.Stream, _pcAudioCancellation.Token));
            capture.StartRecording();
            ActivityText.Text = "กำลังส่งเสียงจากคอมพิวเตอร์ไปยังโทรศัพท์ Android";
        }
        catch (Exception ex)
        {
            await StopPcAudioInternalAsync();
            MessageBox.Show(ex.Message, "ส่งเสียงจากคอมพิวเตอร์", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private async Task PcAudioSendLoopAsync(Stream stream, CancellationToken token)
    {
        try
        {
            while (!token.IsCancellationRequested)
            {
                await _pcAudioSignal.WaitAsync(token);
                if (!_pcAudioPackets.TryDequeue(out var packet)) continue;
                byte[] header = new byte[4];
                BinaryPrimitives.WriteInt32BigEndian(header, packet.Length);
                await stream.WriteAsync(header, token);
                await stream.WriteAsync(packet, token);
                await stream.FlushAsync(token);
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            if (!token.IsCancellationRequested)
                await Dispatcher.InvokeAsync(() => ActivityText.Text = "การส่งเสียงสิ้นสุด: " + ex.Message);
        }
    }

    private async void StopPcAudio_Click(object sender, RoutedEventArgs e) => await StopPcAudioInternalAsync();

    private async Task StopPcAudioInternalAsync()
    {
        try { _pcAudioCancellation?.Cancel(); } catch { }
        try { _pcAudioCapture?.StopRecording(); } catch { }
        try { _pcAudioClient?.Close(); } catch { }
        try { _pcAudioCapture?.Dispose(); } catch { }
        if (_pcAudioTask != null)
        {
            try { await _pcAudioTask.WaitAsync(TimeSpan.FromSeconds(2)); } catch { }
        }
        _pcAudioTask = null;
        _pcAudioClient = null;
        _pcAudioCapture = null;
        _pcAudioCancellation?.Dispose();
        _pcAudioCancellation = null;
        while (_pcAudioPackets.TryDequeue(out _)) { }
        while (_pcAudioSignal.Wait(0)) { }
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
                ActivityText.Text = "เชื่อมต่อหน้าจอแล้ว แต่ไม่สามารถเปิดเสียงบน PC ได้: " + audioError.Message;
            }
            var token = _screenCancellation.Token;
            _screenTask = Task.Run(() => ScreenLoopAsync(connection.Stream, token), token);
            ActivityText.Text = "กำลังรับภาพหน้าจอและเสียงที่ Android อนุญาต";
        }
        catch (Exception ex)
        {
            await StopScreenInternalAsync();
            MessageBox.Show(ex.Message, "แชร์หน้าจอ", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private async Task ScreenLoopAsync(Stream stream, CancellationToken token)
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
                await Dispatcher.InvokeAsync(() => ActivityText.Text = "การแชร์หน้าจอสิ้นสุด: " + ex.Message);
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
        await StopPcAudioInternalAsync();
        _discoveryTimer?.Stop();
        _peerHost?.Dispose();
        base.OnClosed(e);
    }
}

public sealed class PinDialog : Window
{
    private readonly System.Windows.Controls.TextBox _input = new() {
        Width = 180, MaxLength = 6, FontSize = 22, Margin = new Thickness(0, 14, 0, 14), Padding = new Thickness(8)
    };
    public string PinValue => _input.Text;

    public PinDialog(string deviceName = "อุปกรณ์ Android")
    {
        Title = "จับคู่กับ " + deviceName;
        Width = 340;
        Height = 210;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Background = new SolidColorBrush(Color.FromRgb(28, 33, 44));
        Foreground = Brushes.White;
        var panel = new System.Windows.Controls.StackPanel { Margin = new Thickness(22) };
        panel.Children.Add(new System.Windows.Controls.TextBlock { Text = "กรอก PIN 6 หลักที่แสดงบน " + deviceName + ".", TextWrapping = TextWrapping.Wrap });
        panel.Children.Add(_input);
        var button = new System.Windows.Controls.Button { Content = "ยืนยันและเชื่อมต่อ", Padding = new Thickness(12, 8, 12, 8), HorizontalAlignment = HorizontalAlignment.Right };
        button.Click += (_, _) => { if (_input.Text.Length == 6 && _input.Text.All(char.IsDigit)) DialogResult = true; };
        panel.Children.Add(button);
        Content = panel;
    }
}
