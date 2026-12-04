using System.Security.Cryptography;
using System.Text;
using OmniLink.Desktop;

static void Assert(bool condition, string message)
{
    if (!condition) throw new Exception(message);
}

byte[] nonce = Enumerable.Range(0, 24).Select(x => (byte)x).ToArray();
byte[] clientToServer = SecureRecordKeys.Derive("123456", nonce, "client-to-server");
byte[] serverToClient = SecureRecordKeys.Derive("123456", nonce, "server-to-client");
Assert(!clientToServer.SequenceEqual(serverToClient), "Directional keys must be different.");
Assert(Convert.ToHexString(clientToServer).ToLowerInvariant() == "554fb4fef83edbf8d9881f0bcaec7f655e2ac2a9f8b688165dbc324ead3850ae", "Key derivation differs from the cross-platform test vector.");
using (var vectorWire = new MemoryStream())
{
    var vectorSender = new SecureRecordStream(vectorWire, clientToServer, clientToServer);
    await vectorSender.WriteAsync(Encoding.UTF8.GetBytes("test"));
    string record = Convert.ToHexString(vectorWire.ToArray()).ToLowerInvariant();
    Assert(record == "0000001458de7b3f58749449e5563d9d6f4b90d2de6b4fb4", "Encrypted record differs from the Android/Node interoperability vector.");
}

byte[] payload = Encoding.UTF8.GetBytes(string.Concat(Enumerable.Repeat("OmniLink secure transport ✓\n", 5000)));
using (var wire = new MemoryStream())
{
    var sender = new SecureRecordStream(wire, serverToClient, clientToServer);
    await sender.WriteAsync(payload);
    await sender.FlushAsync();
    wire.Position = 0;
    var receiver = new SecureRecordStream(wire, clientToServer, serverToClient);
    using var result = new MemoryStream();
    byte[] chunk = new byte[7777];
    int read;
    while ((read = await receiver.ReadAsync(chunk)) > 0) result.Write(chunk, 0, read);
    Assert(payload.SequenceEqual(result.ToArray()), "Encrypted multi-record payload did not round-trip.");
}

using (var wire = new MemoryStream())
{
    var sender = new SecureRecordStream(wire, clientToServer, clientToServer);
    await sender.WriteAsync(Encoding.UTF8.GetBytes("tamper detection"));
    await sender.FlushAsync();
    byte[] bytes = wire.ToArray();
    bytes[^1] ^= 0x40;
    using var altered = new MemoryStream(bytes);
    var receiver = new SecureRecordStream(altered, clientToServer, clientToServer);
    bool rejected = false;
    try { await receiver.ReadAsync(new byte[64]); }
    catch (CryptographicException) { rejected = true; }
    Assert(rejected, "Modified ciphertext was not rejected by AES-GCM.");
}

Console.WriteLine("PASS: directional key separation");
Console.WriteLine("PASS: multi-record encrypted stream round-trip");
Console.WriteLine("PASS: AES-GCM tamper detection");
