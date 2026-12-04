using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Buffers.Binary;
using NAudio.Wave;
using System.Drawing;
using System.Drawing.Imaging;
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

    public PeerHost(string name, Dispatcher dispatcher, string? persistentPin = null)
    {
        _name = name;
        _dispatcher = dispatcher;
        _pin = persistentPin is { Length: 6 } && persistentPin.All(char.IsDigit)
            ? persistentPin
            : RandomNumberGenerator.GetInt32(100000, 1000000).ToString();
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
                    case "SCREEN":
                        await WriteLineAsync(stream, "OK|SCREEN", token);
                        while (!token.IsCancellationRequested && client.Connected)
                        {
                            byte[] frame = CaptureDesktopFrame();
                            if (frame.Length > 0)
                            {
                                byte[] header = new byte[5];
                                header[0] = (byte)'V';
                                BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(1), frame.Length);
                                await stream.WriteAsync(header, token);
                                await stream.WriteAsync(frame, token);
                                await stream.FlushAsync(token);
                            }
                            await Task.Delay(100, token);
                        }
                        break;
                    case var _ when command.StartsWith("AUDIO_IN|", StringComparison.Ordinal):
                        string[] audioParts = command.Split('|');
                        if (audioParts.Length != 4 || !int.TryParse(audioParts[1], out int sampleRate) || !int.TryParse(audioParts[2], out int channels) || !int.TryParse(audioParts[3], out int bits))
                            throw new InvalidDataException("Invalid audio format");
                        if (sampleRate is < 8000 or > 96000 || channels is < 1 or > 2 || bits is not (16 or 32))
                            throw new InvalidDataException("Unsupported audio format");
                        var waveFormat = bits == 32
                            ? WaveFormat.CreateIeeeFloatWaveFormat(sampleRate, channels)
                            : new WaveFormat(sampleRate, 16, channels);
                        var audioBuffer = new BufferedWaveProvider(waveFormat) { DiscardOnBufferOverflow = true, BufferDuration = TimeSpan.FromSeconds(3) };
                        using (var audioOut = new WaveOutEvent())
                        {
                            audioOut.Init(audioBuffer);
                            audioOut.Play();
                            await WriteLineAsync(stream, "OK|AUDIO_IN", token);
                            while (!token.IsCancellationRequested && client.Connected)
                            {
                                byte[] packetLength = new byte[4];
                                await ReadExactlyAsync(stream, packetLength, 4, token);
                                int length = BinaryPrimitives.ReadInt32BigEndian(packetLength);
                                if (length == 0) break;
                                if (length is < 1 or > 262144 || length % (channels * (bits / 8)) != 0)
                                    throw new InvalidDataException("Invalid audio packet length");
                                byte[] audio = new byte[length];
                                await ReadExactlyAsync(stream, audio, length, token);
                                audioBuffer.AddSamples(audio, 0, audio.Length);
                            }
                            audioOut.Stop();
                        }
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
            catch (Exception ex)
            {
                try { await WriteLineAsync(stream, "ERR|" + ex.Message, CancellationToken.None); } catch { }
            }
        }
    }

    private static byte[] CaptureDesktopFrame()
    {
        try
        {
            int sourceWidth = Math.Max(1, (int)System.Windows.SystemParameters.PrimaryScreenWidth);
            int sourceHeight = Math.Max(1, (int)System.Windows.SystemParameters.PrimaryScreenHeight);
            int width = Math.Min(sourceWidth, 1280);
            int height = Math.Max(1, sourceHeight * width / sourceWidth);
            using var captured = new Bitmap(sourceWidth, sourceHeight, PixelFormat.Format24bppRgb);
            using (var graphics = Graphics.FromImage(captured))
                graphics.CopyFromScreen(0, 0, 0, 0, new System.Drawing.Size(sourceWidth, sourceHeight));
            using var bitmap = new Bitmap(width, height, PixelFormat.Format24bppRgb);
            using (var graphics = Graphics.FromImage(bitmap))
                graphics.DrawImage(captured, 0, 0, width, height);
            using var output = new MemoryStream();
            var codec = ImageCodecInfo.GetImageEncoders().First(x => x.MimeType == "image/jpeg");
            using var parameters = new EncoderParameters(1);
            parameters.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 55L);
            bitmap.Save(output, codec, parameters);
            return output.ToArray();
        }
        catch { return Array.Empty<byte>(); }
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

    private static async Task ReadExactlyAsync(Stream stream, byte[] buffer, int count, CancellationToken token)
    {
        int offset = 0;
        while (offset < count)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, count - offset), token);
            if (read == 0) throw new EndOfStreamException("อุปกรณ์ตัดการเชื่อมต่อระหว่างรับส่งข้อมูล");
            offset += read;
        }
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
