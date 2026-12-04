# Adds Send to OmniLink to the Windows file context menu for the current user.
$ErrorActionPreference = "Stop"
$exe = Join-Path $PSScriptRoot "OmniLink.exe"
if (-not (Test-Path $exe)) {
    throw "OmniLink.exe was not found beside this script. Extract the Windows release first."
}
$menu = "HKCU:\Software\Classes\*\shell\Send to OmniLink"
$command = Join-Path $menu "command"
New-Item -Path $command -Force | Out-Null
Set-Item -Path $menu -Value "Send to OmniLink"
Set-ItemProperty -Path $menu -Name "Icon" -Value ('"' + $exe + '",0')
Set-Item -Path $command -Value ('"' + $exe + '" "%1"')
Write-Host "Added Send to OmniLink to the Windows file context menu."
Write-Host "Right-click a file, choose Send to OmniLink, then connect to your phone."
