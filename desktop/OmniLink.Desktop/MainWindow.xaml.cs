using System.Windows;
using System.Windows.Media;

namespace OmniLink.Desktop;
public partial class MainWindow : Window
{
    private bool _dark = true;
    public MainWindow() => InitializeComponent();
    private void Theme_Click(object sender, RoutedEventArgs e)
    {
        _dark = !_dark;
        Background = _dark ? new SolidColorBrush(Color.FromRgb(17, 19, 24)) : Brushes.White;
        Foreground = _dark ? Brushes.White : Brushes.Black;
    }
}
