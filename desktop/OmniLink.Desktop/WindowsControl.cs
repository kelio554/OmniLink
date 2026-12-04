using System.Diagnostics;
using System.IO;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Text;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace OmniLink.Desktop;

/// <summary>Windows host side of the INFO / CTRL protocol commands (mirrors Android DeviceControl).</summary>
internal static class WindowsControl
{
    [StructLayout(LayoutKind.Sequential)]
    private struct SystemPowerStatus
    {
        public byte AcLineStatus;
        public byte BatteryFlag;
        public byte BatteryLifePercent;
        public byte SystemStatusFlag;
        public int BatteryLifeTime;
        public int BatteryFullLifeTime;
    }

    [DllImport("kernel32.dll")] private static extern bool GetSystemPowerStatus(out SystemPowerStatus status);
    [DllImport("user32.dll")] private static extern bool LockWorkStation();
    [DllImport("powrprof.dll")] private static extern bool SetSuspendState(bool hibernate, bool force, bool disableWakeEvent);

    private static readonly object SoundLock = new();
    private static readonly MMDeviceEnumerator Enumerator = new();
    private static System.Media.SoundPlayer? _loop;
    private static WaveOutEvent? _output;
    private static AudioFileReader? _reader;
    private static int _soundVersion;

    public static string AvatarPath =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "OmniLink", "avatar.png");

    public static byte[] AvatarBytes()
    {
        try
        {
            var file = new FileInfo(AvatarPath);
            return file.Exists && file.Length <= 262144 ? File.ReadAllBytes(file.FullName) : Array.Empty<byte>();
        }
        catch { return Array.Empty<byte>(); }
    }

    private static string B64(string text) =>
        Convert.ToBase64String(Encoding.UTF8.GetBytes(text)).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    private static string Unb64(string text)
    {
        string s = text.Replace('-', '+').Replace('_', '/');
        s = s.PadRight(s.Length + (4 - s.Length % 4) % 4, '=');
        return Encoding.UTF8.GetString(Convert.FromBase64String(s));
    }

    public static string Execute(string command, DirectoryInfo transferDir)
    {
        try { return command == "INFO" ? Info(transferDir) : Control(command.Split('|'), transferDir); }
        catch (Exception ex) { return "ERR|" + ex.Message; }
    }

    private static MMDevice? Speaker()
    {
        try { return Enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia); }
        catch { return null; }
    }

    private static bool WifiUp() =>
        NetworkInterface.GetAllNetworkInterfaces().Any(n =>
            n.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 && n.OperationalStatus == OperationalStatus.Up);

    private static string Info(DirectoryInfo transferDir)
    {
        GetSystemPowerStatus(out var power);
        bool hasBattery = power.BatteryLifePercent <= 100 && (power.BatteryFlag & 128) == 0;
        var drive = DriveInfo.GetDrives().FirstOrDefault(x => x.IsReady && x.DriveType == DriveType.Fixed);
        var speaker = Speaker();
        string volume = "-1", muted = "false";
        try
        {
            if (speaker != null)
            {
                volume = ((int)Math.Round(speaker.AudioEndpointVolume.MasterVolumeLevelScalar * 100)).ToString();
                muted = speaker.AudioEndpointVolume.Mute.ToString().ToLowerInvariant();
            }
        }
        catch { }
        var rows = new List<KeyValuePair<string, string>>
        {
            new("platform", "windows"),
            new("model", Environment.MachineName),
            new("os", RuntimeInformation.OSDescription),
            new("battery", hasBattery ? power.BatteryLifePercent.ToString() : "-1"),
            new("charging", (power.AcLineStatus == 1).ToString().ToLowerInvariant()),
            new("wifi", WifiUp().ToString().ToLowerInvariant()),
            new("internet", NetworkInterface.GetIsNetworkAvailable().ToString().ToLowerInvariant()),
            new("volume_music", volume),
            new("muted", muted),
            new("storage_free_mb", ((drive?.AvailableFreeSpace ?? 0) / 1048576L).ToString()),
            new("storage_total_mb", ((drive?.TotalSize ?? 0) / 1048576L).ToString()),
            new("transfer_dir_files", transferDir.GetFiles().Length.ToString()),
            new("uptime_min", (Environment.TickCount64 / 60000L).ToString()),
        };
        return "OK|INFO|" + B64(string.Join("\n", rows.Select(r => r.Key + "=" + r.Value)));
    }

    private static string Control(string[] p, DirectoryInfo transferDir)
    {
        if (p.Length < 2 || p[0] != "CTRL") return "ERR|Invalid command";
        switch (p[1])
        {
            case "VOLUME":
            {
                if (p.Length < 4 || !int.TryParse(p[3], out int level)) return "ERR|Volume must be 0-100";
                level = Math.Clamp(level, 0, 100);
                var device = Speaker() ?? throw new InvalidOperationException("No audio output device");
                device.AudioEndpointVolume.MasterVolumeLevelScalar = level / 100f;
                return "OK|CTRL|VOLUME|" + level;
            }
            case "MUTE":
            {
                var device = Speaker() ?? throw new InvalidOperationException("No audio output device");
                string mode = p.Length > 2 ? p[2] : "toggle";
                bool want = mode == "toggle" ? !device.AudioEndpointVolume.Mute : mode == "on";
                device.AudioEndpointVolume.Mute = want;
                return "OK|CTRL|MUTE|" + want.ToString().ToLowerInvariant();
            }
            case "WIFI":
            case "NET":
            {
                string mode = p.Length > 2 ? p[2] : "toggle";
                var adapters = NetworkInterface.GetAllNetworkInterfaces()
                    .Where(n => n.NetworkInterfaceType == NetworkInterfaceType.Wireless80211).ToList();
                if (adapters.Count == 0) return "ERR|No Wi-Fi adapter on this PC";
                bool want = mode == "toggle" ? !WifiUp() : mode == "on";
                foreach (var adapter in adapters)
                {
                    var psi = new ProcessStartInfo("netsh", $"interface set interface name=\"{adapter.Name}\" admin={(want ? "enabled" : "disabled")}")
                    { CreateNoWindow = true, UseShellExecute = false };
                    using var proc = Process.Start(psi);
                    proc?.WaitForExit(8000);
                    if (proc is { HasExited: true, ExitCode: not 0 })
                        return "ERR|Changing Wi-Fi needs OmniLink to run as administrator";
                }
                return "OK|CTRL|WIFI|" + want.ToString().ToLowerInvariant();
            }
            case "LOCK":
                LockWorkStation();
                return "OK|CTRL|LOCK";
            case "SLEEP":
                SetSuspendState(false, false, false);
                return "OK|CTRL|SLEEP";
            case "FLASH":
                return "ERR|Windows has no flashlight";
            case "BRIGHTNESS":
                return "ERR|Brightness control is not supported on this PC";
            case "OPEN":
            {
                string page = p.Length > 2 ? p[2] : "settings";
                string uri = page switch
                {
                    "wifi" or "internet" => "ms-settings:network-wifi",
                    "bluetooth" => "ms-settings:bluetooth",
                    "display" => "ms-settings:display",
                    "sound" => "ms-settings:sound",
                    "storage" => "ms-settings:storagesense",
                    "battery" => "ms-settings:batterysaver",
                    "apps" => "ms-settings:appsfeatures",
                    "settings" => "ms-settings:",
                    _ => ""
                };
                if (uri == "") return "ERR|Unknown settings page: " + page;
                Process.Start(new ProcessStartInfo(uri) { UseShellExecute = true });
                return "OK|CTRL|OPEN|" + page;
            }
            case "PLAY":
            {
                string kind = p.Length > 2 ? p[2] : "alarm";
                int seconds = p.Length > 3 && int.TryParse(p[3], out int parsed) ? Math.Clamp(parsed, 1, 120) : 10;
                string wav = kind switch
                {
                    "alarm" => "Alarm01.wav",
                    "ringtone" => "Ring01.wav",
                    "notification" => "Windows Notify System Generic.wav",
                    _ => ""
                };
                if (wav == "") return "ERR|Sound kind must be alarm, ringtone or notification";
                string wavPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "Media", wav);
                if (!File.Exists(wavPath)) return "ERR|System sound not found";
                StopSound();
                var player = new System.Media.SoundPlayer(wavPath);
                player.PlayLooping();
                int version;
                lock (SoundLock) { _loop = player; version = ++_soundVersion; }
                _ = Task.Delay(seconds * 1000).ContinueWith(_ =>
                {
                    lock (SoundLock) { if (version == _soundVersion) StopSoundLocked(); }
                });
                return $"OK|CTRL|PLAY|{kind}|{seconds}";
            }
            case "PLAYFILE":
            {
                string name = Path.GetFileName(Unb64(p.Length > 2 ? p[2] : ""));
                string path = Path.Combine(transferDir.FullName, name);
                if (!File.Exists(path)) return "ERR|Audio file not found in the transfer folder";
                StopSound();
                var reader = new AudioFileReader(path);
                var output = new WaveOutEvent();
                output.Init(reader);
                output.PlaybackStopped += (_, _) => StopSound();
                lock (SoundLock) { _reader = reader; _output = output; }
                output.Play();
                return "OK|CTRL|PLAYFILE|" + B64(name);
            }
            case "STOP":
                StopSound();
                return "OK|CTRL|STOP";
        }
        return "ERR|Unknown control command: " + p[1];
    }

    private static void StopSound()
    {
        lock (SoundLock) { StopSoundLocked(); _soundVersion++; }
    }

    private static void StopSoundLocked()
    {
        try { _loop?.Stop(); } catch { }
        _loop?.Dispose(); _loop = null;
        try { _output?.Stop(); } catch { }
        _output?.Dispose(); _output = null;
        _reader?.Dispose(); _reader = null;
    }
}
