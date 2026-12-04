$ErrorActionPreference = "Stop"
$menu = "HKCU:\Software\Classes\*\shell\Send to OmniLink"
if (Test-Path -LiteralPath $menu) {
    Remove-Item -LiteralPath $menu -Recurse -Force
    Write-Host "Removed Send to OmniLink from the Windows file context menu."
} else {
    Write-Host "The OmniLink context menu entry is not installed."
}
