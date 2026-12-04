$ErrorActionPreference = "Stop"
$menu = "HKCU:\Software\Classes\*\shell\Send to Pegasus"
if (Test-Path -LiteralPath $menu) {
    Remove-Item -LiteralPath $menu -Recurse -Force
    Write-Host "Removed Send to Pegasus from the Windows file context menu."
} else {
    Write-Host "The Pegasus context menu entry is not installed."
}
