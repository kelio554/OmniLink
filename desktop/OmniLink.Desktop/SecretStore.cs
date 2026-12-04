using System.IO;
using System.Security.Cryptography;
using System.Text;

namespace OmniLink.Desktop;

internal static class SecretStore
{
    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("OmniLink.LocalDeviceSecrets.v1");

    public static string Protect(string value)
    {
        byte[] plain = Encoding.UTF8.GetBytes(value);
        return Convert.ToBase64String(ProtectedData.Protect(plain, Entropy, DataProtectionScope.CurrentUser));
    }

    public static string Unprotect(string protectedValue)
    {
        byte[] cipher = Convert.FromBase64String(protectedValue);
        byte[] plain = ProtectedData.Unprotect(cipher, Entropy, DataProtectionScope.CurrentUser);
        return Encoding.UTF8.GetString(plain);
    }

    public static string LoadOrCreateDeviceId(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                string value = Unprotect(File.ReadAllText(path).Trim());
                if (Guid.TryParse(value, out var id)) return id.ToString();
            }
        }
        catch { }

        string deviceId = Guid.NewGuid().ToString();
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        File.WriteAllText(path, Protect(deviceId));
        return deviceId;
    }

    public static string LoadOrCreatePin(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                string value = Unprotect(File.ReadAllText(path).Trim());
                if (value.Length == 6 && value.All(char.IsDigit)) return value;
            }
        }
        catch { }

        string pin = RandomNumberGenerator.GetInt32(100000, 1000000).ToString();
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        File.WriteAllText(path, Protect(pin));
        return pin;
    }
}
