using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Windows;
using System.Windows.Threading;

namespace OmniLink.Desktop;

internal sealed class PeerHost : IDisposable
{
    private const int TcpPort = 43821;
    private const int DiscoveryPort = 43822;
    private readonly string _pin;
    private readonly string _deviceId = Guid.NewGuid().ToString();
    private readonly string _name;
    private readonly Dispatcher _dispatcher;
    private readonly CancellationTokenSource _stop = new();
    private TcpListener? _listener;
    private UdpClient? _discovery;

    public string Pin => _pin;
    public string DeviceId => _deviceId;

    public PeerHost(string name, Dispatcher dispatcher)
    {
        _name = name;
        _dispatcher = dispatcher;
        _pin = RandomNumberGenerator.GetInt32(100000, 1000000).ToString();
    }

    public void Start()
    {
        _listener = new TcpListener(IPAddress.Any, TcpPort);
        _listener.Start();
        _ = AcceptLoopAsync(_stop.Token);
        _ = DiscoveryLoopAsync(_stop.Token);
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        try
        {
            while (!token.IsCancellationRequested)
            {
                var client = await _listener!.AcceptTcpClientAsync(token);
                _ = Task.Run(() => HandleClientAsync(client, token), token);
            }
        }
        catch (OperationCanceledException) { }
        catch (ObjectDisposedException) { }
    }

    private async Task DiscoveryLoopAsync(CancellationToken token)
    {
        try
        {
            _discovery = new UdpClient(new IPEndPoint(IPAddress.Any, DiscoveryPort));
            while (!token.IsCancellationRequested)
            {
                var packet = await _discovery.ReceiveAsync(token);
                if (Encoding.UTF8.GetString(packet.Buffer).Trim() != "OMNILINK_DISCOVER") continue;
                string response = $"OMNILINK|1|{TcpPort}|{_deviceId}|{Encode(_name)}";
                byte[] bytes = Encoding.UTF8.GetBytes(response);
                await _discovery.SendAsync(bytes, packet.RemoteEndPoint, token);
            }
        }
        catch (OperationCanceledException) { }
        catch (ObjectDisposedException) { }
        catch (SocketException) { }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken token)
    {
        using (client)
        {
            client.ReceiveTimeout = 15000;
            NetworkStream stream = client.GetStream();
            try
            {
                byte[] nonce = RandomNumberGenerator.GetBytes(24);
                await WriteLineAsync(stream, "CHALLENGE|" + Encode(nonce), token);
                string[] auth = (await ReadLineAsync(stream, token)).Split('|', 2);
                byte[] expected = HMACSHA256.HashData(Encoding.UTF8.GetBytes(_pin), nonce);
                byte[] supplied;
                try { supplied = auth.Length == 2 && auth[0] == "AUTH" ? DecodeBytes(auth[1]) : Array.Empty<byte>(); }
                catch { supplied = Array.Empty<byte>(); }
                if (!CryptographicOperations.FixedTimeEquals(expected, supplied))
                {
                    await WriteLineAsync(stream, "ERR|Authentication failed", token);
                    return;
                }
                await WriteLineAsync(stream, "OK|AUTH", token);
                string command = await ReadLineAsync(stream, token);
                switch (command)
                {
                    case "PING":
                        await WriteLineAsync(stream, "OK|PONG", token);
                        break;
                    case "STATUS":
                        var drive = DriveInfo.GetDrives().FirstOrDefault(x => x.IsReady && x.DriveType == DriveType.Fixed);
                        string ip = GetLocalIp();
                        string[] fields = {
                            Encode(_name), "-1",
                            (drive?.AvailableFreeSpace / 1048576L ?? 0).ToString(),
                            (drive?.TotalSize / 1048576L ?? 0).ToString(),
                            "false", Environment.OSVersion.Version.ToString(), ip
                        };
                        await WriteLineAsync(stream, "OK|STATUS|" + string.Join("|", fields), token);
                        break;
                    case "CLIP":
                    case "SETCLIP":
                        int clipLength = await ReadLengthAsync(stream, 1_000_000, token);
                        byte[] clip = await ReadBytesAsync(stream, clipLength, token);
                        string clipText = Encoding.UTF8.GetString(clip);
                        await _dispatcher.InvokeAsync(() => Clipboard.SetText(clipText));
                        await WriteLineAsync(stream, "OK|CLIP", token);
                        break;
                    case "GETCLIP":
                        string current = await _dispatcher.InvokeAsync(() => Clipboard.ContainsText() ? Clipboard.GetText() : "");
                        byte[] currentBytes = Encoding.UTF8.GetBytes(current);
                        await WriteLineAsync(stream, "OK|CLIP|" + currentBytes.Length, token);
                        await stream.WriteAsync(currentBytes, token);
                        await stream.FlushAsync(token);
                        break;
                    case "LISTFILES":
                        var files = GetTransferDirectory().GetFiles();
                        await WriteLineAsync(stream, "OK|LIST|" + files.Length, token);
                        foreach (var file in files.OrderByDescending(x => x.LastWriteTimeUtc))
                            await WriteLineAsync(stream, Encode(file.Name) + "|" + file.Length + "|" + new DateTimeOffset(file.LastWriteTimeUtc).ToUnixTimeMilliseconds(), token);
                        break;
                    case var _ when command.StartsWith("GETFILE|", StringComparison.Ordinal):
                        string requestedName = Path.GetFileName(Encoding.UTF8.GetString(DecodeBytes(command[8..])));
                        string requestedPath = Path.Combine(GetTransferDirectory().FullName, requestedName);
                        if (!File.Exists(requestedPath))
                        {
                            await WriteLineAsync(stream, "ERR|File not found", token);
                            break;
                        }
                        var requestedFile = new FileInfo(requestedPath);
                        await WriteLineAsync(stream, "OK|FILE|" + requestedFile.Length + "|" + Encode(requestedFile.Name), token);
                        await using (var inputFile = File.OpenRead(requestedPath))
                            await inputFile.CopyToAsync(stream, 65536, token);
                        await stream.FlushAsync(token);
                        break;
                    case "FILE":
                        string[] meta = (await ReadLineAsync(stream, token)).Split('|', 2);
                        if (meta.Length != 2 || !long.TryParse(meta[1], out long size) || size < 0 || size > 1024L * 1024 * 1024)
                        {
                            await WriteLineAsync(stream, "ERR|Invalid file metadata", token);
                            break;
                        }
                        string safeName = Path.GetFileName(meta[0]);
                        string target = Path.Combine(GetTransferDirectory().FullName, safeName);
                        await using (var output = File.Create(target))
                        {
                            byte[] buffer = new byte[65536];
                            long remaining = size;
                            while (remaining > 0)
                            {
                                int count = await stream.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, remaining)), token);
                                if (count == 0) throw new EndOfStreamException();
                                await output.WriteAsync(buffer.AsMemory(0, count), token);
                                remaining -= count;
                            }
                        }
                        await WriteLineAsync(stream, "OK|FILE|" + Encode(safeName), token);
                        break;
                    default:
                        await WriteLineAsync(stream, "ERR|Unsupported command on this Windows device", token);
                        break;
                }
            }
            catch (Exception ex) when (ex is IOException or SocketException or OperationCanceledException)
            {
                try { await WriteLineAsync(stream, "ERR|" + ex.Message, CancellationToken.None); } catch { }
            }
        }
    }

    private static DirectoryInfo GetTransferDirectory()
    {
        string path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments), "OmniLink");
        return Directory.CreateDirectory(path);
    }

    private static string GetLocalIp()
    {
        try
        {
            using var socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            socket.Connect("8.8.8.8", 53);
            return ((IPEndPoint)socket.LocalEndPoint!).Address.ToString();
        }
        catch { return "127.0.0.1"; }
    }

    private static async Task<string> ReadLineAsync(Stream stream, CancellationToken token)
    {
        using var memory = new MemoryStream();
        byte[] one = new byte[1];
        while (memory.Length < 8192)
        {
            int count = await stream.ReadAsync(one, token);
            if (count == 0) throw new EndOfStreamException();
            if (one[0] == 10) break;
            if (one[0] != 13) memory.WriteByte(one[0]);
        }
        return Encoding.UTF8.GetString(memory.ToArray());
    }

    private static async Task<int> ReadLengthAsync(Stream stream, int max, CancellationToken token)
    {
        string value = await ReadLineAsync(stream, token);
        if (!int.TryParse(value, out int length) || length < 0 || length > max) throw new InvalidDataException("Invalid payload size");
        return length;
    }

    private static async Task<byte[]> ReadBytesAsync(Stream stream, int length, CancellationToken token)
    {
        byte[] bytes = new byte[length];
        int offset = 0;
        while (offset < length)
        {
            int count = await stream.ReadAsync(bytes.AsMemory(offset), token);
            if (count == 0) throw new EndOfStreamException();
            offset += count;
        }
        return bytes;
    }

    private static Task WriteLineAsync(Stream stream, string value, CancellationToken token) =>
        stream.WriteAsync(Encoding.UTF8.GetBytes(value + "\n"), token).AsTask();

    private static string Encode(string value) => Encode(Encoding.UTF8.GetBytes(value));
    private static string Encode(byte[] value) => Convert.ToBase64String(value).TrimEnd('=').Replace('+', '-').Replace('/', '_');
    private static byte[] DecodeBytes(string value)
    {
        value = value.Replace('-', '+').Replace('_', '/');
        value += new string('=', (4 - value.Length % 4) % 4);
        return Convert.FromBase64String(value);
    }

    public void Dispose()
    {
        _stop.Cancel();
        try { _listener?.Stop(); } catch { }
        try { _discovery?.Dispose(); } catch { }
        _stop.Dispose();
    }
}
