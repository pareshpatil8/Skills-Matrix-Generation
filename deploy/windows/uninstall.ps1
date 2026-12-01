# Removes the service registration. Keeps config\, logs\ and app\ (delete C:\SMG by hand if the data is no longer needed).
$ErrorActionPreference = 'Stop'
$svc = Join-Path $PSScriptRoot 'smg-service.exe'
& $svc stop 2>$null | Out-Null
& $svc uninstall
