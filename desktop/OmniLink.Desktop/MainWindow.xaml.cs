using Microsoft.Win32;
using System.IO;
using System.Net.Sockets;
using System.Text;
using System.Windows;
using System.Windows.Media;

namespace OmniLink.Desktop;

public partial class MainWindow : Window
{
    private bool _dark = true;
    private string? _ip;
    private const int Port = 43821;
    private string _pin = "";

    public MainWindow() => InitializeComponent();

    private async Task<string> SendCommandAsync(string command, byte[]? payload = null)
    {
        if (string.IsNullOrWhiteSpace(_ip)) throw new InvalidOperationException("Connect to your phone first.");
        using var client = new TcpClient();
        await client.ConnectAsync(_ip, Port);
        await using var stream = client.GetStream();
        async Task WriteLine(string value)
        {
            await stream.WriteAsync(Encoding.UTF8.GetBytes(value + "\n"));
            await stream.FlushAsync();
        }
        async Task<string> ReadLine()
        {
            var result = new List<byte>();
            var one = new byte[1];
            while (result.Count < 8192)
            {
                int count = await stream.ReadAsync(one);
                if (count == 0) throw new IOException("Phone closed the connection.");
                if (one[0] == 10) break;
                if (one[0] != 13) result.Add(one[0]);
            }
            return Encoding.UTF8.GetString(result.ToArray());
        }
        await WriteLine("AUTH|" + _pin);
        var auth = await ReadLine();
        if (!auth.StartsWith("OK|")) throw new UnauthorizedAccessException(auth);
        if (payload is not null && command.StartsWith("CLIP|", StringComparison.Ordinal))
        {
            var parts = command.Split('|', 2);
            await WriteLine(parts[0]);
            await WriteLine(parts[1]);
            await stream.WriteAsync(payload);
            await stream.FlushAsync();
        }
        else
        {
            await WriteLine(command);
            if (payload is not null) await stream.WriteAsync(payload);
        }
        return await ReadLine();
    }

    private async void Connect_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new PinDialog { Owner = this };
        if (dialog.ShowDialog() != true) return;
        _pin = dialog.PinValue;
        _ip = IpBox.Text.Trim();
        try
        {
            var response = await SendCommandAsync("STATUS");
            var parts = response.Split('|');
            if (parts.Length < 4 || parts[0] != "OK") throw new IOException(response);
            BatteryValue.Text = parts[2] + "%";
            StorageValue.Text = parts[3] + " MB";
            ConnectionValue.Text = "Connected";
            StatusText.Text = "Connected to " + _ip;
            StatusDot.Fill = new SolidColorBrush(Color.FromRgb(75, 205, 145));
            ActivityText.Text = "Phone status received successfully.";
            FileStatus.Text = "Ready to transfer files.";
        }
        catch (Exception ex)
        {
            _ip = null;
            StatusText.Text = "Connection failed";
            StatusDot.Fill = Brushes.OrangeRed;
            MessageBox.Show(ex.Message, "OmniLink connection", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private async void SendClipboard_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var data = Encoding.UTF8.GetBytes(ClipboardBox.Text);
            var response = await SendCommandAsync("CLIP|" + data.Length, data);
            if (!response.StartsWith("OK|")) throw new IOException(response);
            ActivityText.Text = "Clipboard text sent to Android.";
            MessageBox.Show("Text copied on the Android device.", "OmniLink");
        }
        catch (Exception ex) { MessageBox.Show(ex.Message, "Clipboard transfer", MessageBoxButton.OK, MessageBoxImage.Error); }
    }

    private async void SendFile_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog { Title = "Choose a file to send" };
        if (dialog.ShowDialog() != true) return;
        try
        {
            var info = new FileInfo(dialog.FileName);
            if (info.Length > 1024L * 1024L * 1024L) throw new IOException("Maximum supported file size is 1 GB.");
            var bytes = await File.ReadAllBytesAsync(dialog.FileName);
            using var client = new TcpClient();
            await client.ConnectAsync(_ip ?? throw new InvalidOperationException("Connect to your phone first."), Port);
            await using var stream = client.GetStream();
            async Task WriteLine(string value) { await stream.WriteAsync(Encoding.UTF8.GetBytes(value + "\n")); await stream.FlushAsync(); }
            async Task<string> ReadLine()
            {
                var b = new List<byte>(); var one = new byte[1];
                while (true) { int n = await stream.ReadAsync(one); if (n == 0) throw new IOException("Connection closed."); if (one[0] == 10) break; if (one[0] != 13) b.Add(one[0]); }
                return Encoding.UTF8.GetString(b.ToArray());
            }
            await WriteLine("AUTH|" + _pin);
            if (!(await ReadLine()).StartsWith("OK|")) throw new UnauthorizedAccessException("PIN rejected.");
            await WriteLine("FILE");
            await WriteLine($"{Path.GetFileName(info.Name)}|{info.Length}");
            await stream.WriteAsync(bytes);
            await stream.FlushAsync();
            var response = await ReadLine();
            if (!response.StartsWith("OK|")) throw new IOException(response);
            FileStatus.Text = $"Sent {info.Name} ({info.Length:N0} bytes). Saved in OmniLink app downloads on Android.";
            ActivityText.Text = "File transfer completed.";
        }
        catch (Exception ex) { FileStatus.Text = "Transfer failed: " + ex.Message; }
    }

    private void Theme_Click(object sender, RoutedEventArgs e)
    {
        _dark = !_dark;
        Background = _dark ? new SolidColorBrush(Color.FromRgb(16, 19, 26)) : Brushes.WhiteSmoke;
        Foreground = _dark ? Brushes.White : Brushes.Black;
    }
}

public sealed class PinDialog : Window
{
    private readonly System.Windows.Controls.TextBox _input = new() { Width = 180, MaxLength = 6, FontSize = 22, Margin = new Thickness(0, 14, 0, 14), Padding = new Thickness(8) };
    public string PinValue => _input.Text;
    public PinDialog()
    {
        Title = "Pair with Android"; Width = 340; Height = 210; WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Background = new SolidColorBrush(Color.FromRgb(28, 33, 44)); Foreground = Brushes.White;
        var panel = new System.Windows.Controls.StackPanel { Margin = new Thickness(22) };
        panel.Children.Add(new System.Windows.Controls.TextBlock { Text = "Enter the six-digit PIN shown on your phone.", TextWrapping = TextWrapping.Wrap });
        panel.Children.Add(_input);
        var button = new System.Windows.Controls.Button { Content = "Verify and connect", Padding = new Thickness(12, 8, 12, 8), HorizontalAlignment = HorizontalAlignment.Right };
        button.Click += (_, _) => { if (_input.Text.Length == 6) DialogResult = true; };
        panel.Children.Add(button);
        Content = panel;
    }
}
