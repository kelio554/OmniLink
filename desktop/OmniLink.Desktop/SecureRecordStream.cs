using System.IO;
using System.Buffers.Binary;
using System.Security.Cryptography;

namespace OmniLink.Desktop;

internal static class SecureRecordKeys
{
    public static byte[] Derive(string pin, byte[] nonce, string direction)
    {
        byte[] prefix = System.Text.Encoding.UTF8.GetBytes("OmniLink/1/" + direction + "|");
        byte[] input = new byte[prefix.Length + nonce.Length];
        prefix.CopyTo(input, 0);
        nonce.CopyTo(input, prefix.Length);
        return HMACSHA256.HashData(System.Text.Encoding.UTF8.GetBytes(pin), input);
    }
}

internal sealed class SecureRecordStream : Stream
{
    private const int MaxRecord = 16 * 1024;
    private readonly Stream _inner;
    private readonly byte[] _readKey;
    private readonly byte[] _writeKey;
    private readonly SemaphoreSlim _readLock = new(1, 1);
    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private byte[] _pending = Array.Empty<byte>();
    private int _pendingOffset;
    private ulong _readCounter;
    private ulong _writeCounter;

    public SecureRecordStream(Stream inner, byte[] readKey, byte[] writeKey)
    {
        _inner = inner;
        _readKey = readKey;
        _writeKey = writeKey;
    }

    public override bool CanRead => _inner.CanRead;
    public override bool CanSeek => false;
    public override bool CanWrite => _inner.CanWrite;
    public override long Length => throw new NotSupportedException();
    public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();

    public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
    {
        if (buffer.Length == 0) return 0;
        await _readLock.WaitAsync(cancellationToken);
        try
        {
            if (_pendingOffset >= _pending.Length)
            {
                if (!await ReadFrameAsync(cancellationToken)) return 0;
            }
            int count = Math.Min(buffer.Length, _pending.Length - _pendingOffset);
            _pending.AsMemory(_pendingOffset, count).CopyTo(buffer);
            _pendingOffset += count;
            return count;
        }
        finally { _readLock.Release(); }
    }

    private async Task<bool> ReadFrameAsync(CancellationToken token)
    {
        byte[] header = new byte[4];
        int first = await _inner.ReadAsync(header.AsMemory(0, 1), token);
        if (first == 0) return false;
        await ReadExactlyAsync(_inner, header.AsMemory(1, 3), token);
        int length = BinaryPrimitives.ReadInt32BigEndian(header);
        if (length is < 16 or > MaxRecord + 16) throw new InvalidDataException("Encrypted record length is invalid.");
        byte[] encrypted = new byte[length];
        await ReadExactlyAsync(_inner, encrypted, token);
        byte[] nonce = new byte[12];
        BinaryPrimitives.WriteUInt64BigEndian(nonce.AsSpan(4), _readCounter);
        byte[] aad = new byte[8];
        BinaryPrimitives.WriteUInt64BigEndian(aad, _readCounter);
        int plainLength = length - 16;
        _pending = new byte[plainLength];
        using (var aes = new AesGcm(_readKey, 16))
            aes.Decrypt(nonce, encrypted.AsSpan(0, plainLength), encrypted.AsSpan(plainLength, 16), _pending, aad);
        _pendingOffset = 0;
        _readCounter++;
        return true;
    }

    public override async ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken cancellationToken = default)
    {
        await _writeLock.WaitAsync(cancellationToken);
        try
        {
            int offset = 0;
            while (offset < buffer.Length)
            {
                int count = Math.Min(MaxRecord, buffer.Length - offset);
                byte[] nonce = new byte[12];
                BinaryPrimitives.WriteUInt64BigEndian(nonce.AsSpan(4), _writeCounter);
                byte[] aad = new byte[8];
                BinaryPrimitives.WriteUInt64BigEndian(aad, _writeCounter);
                byte[] cipher = new byte[count];
                byte[] tag = new byte[16];
                using (var aes = new AesGcm(_writeKey, 16))
                    aes.Encrypt(nonce, buffer.Span.Slice(offset, count), cipher, tag, aad);
                byte[] header = new byte[4];
                BinaryPrimitives.WriteInt32BigEndian(header, count + tag.Length);
                await _inner.WriteAsync(header, cancellationToken);
                await _inner.WriteAsync(cipher, cancellationToken);
                await _inner.WriteAsync(tag, cancellationToken);
                _writeCounter++;
                offset += count;
            }
        }
        finally { _writeLock.Release(); }
    }

    private static async Task ReadExactlyAsync(Stream stream, Memory<byte> buffer, CancellationToken token)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int count = await stream.ReadAsync(buffer[offset..], token);
            if (count == 0) throw new EndOfStreamException("Encrypted connection ended mid-record.");
            offset += count;
        }
    }

    public override int Read(byte[] buffer, int offset, int count) => ReadAsync(buffer.AsMemory(offset, count)).AsTask().GetAwaiter().GetResult();
    public override void Write(byte[] buffer, int offset, int count) => WriteAsync(buffer.AsMemory(offset, count)).AsTask().GetAwaiter().GetResult();
    public override void Flush() => _inner.Flush();
    public override Task FlushAsync(CancellationToken cancellationToken) => _inner.FlushAsync(cancellationToken);
    protected override void Dispose(bool disposing)
    {
        if (disposing) _inner.Dispose();
        base.Dispose(disposing);
    }
}
