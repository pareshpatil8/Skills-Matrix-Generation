<#
.SYNOPSIS  Installs or upgrades SMG as a Windows service (WinSW). Run in an elevated PowerShell.
.PARAMETER JarPath    Built smg-app jar (mvn -Pwith-frontend package).
.PARAMETER WinSwPath  WinSW v2 x64 executable that you downloaded and checked against the published SHA-256.
.PARAMETER Root       Install root (default C:\SMG).
.PARAMETER Upgrade    Stop the service, replace the jar (previous kept as smg-app.jar.prev), start again. Flyway migrates on start.
#>
param(
  [Parameter(Mandatory)][string]$JarPath,
  [Parameter(Mandatory)][string]$WinSwPath,
  [string]$Root = 'C:\SMG',
  [switch]$Upgrade
)
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$id = [Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
if (-not $id.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw 'Run as Administrator.' }

# Java 21 check (JAVA_HOME first, then PATH).
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java.exe' }
$ver = (& cmd /c "`"$java`" -version 2>&1" | Select-Object -First 1)
if ($ver -notmatch '"(\d+)') { throw "Java not found ($ver). Install a JRE/JDK 21 and set JAVA_HOME." }
if ([int]$Matches[1] -lt 21) { throw "Java 21 or newer required, found: $ver" }

$svc = Join-Path $Root 'bin\smg-service.exe'
if ($Upgrade) {
  if (-not (Test-Path $svc)) { throw 'Not installed; run without -Upgrade.' }
  & $svc stop | Out-Null
  Copy-Item (Join-Path $Root 'app\smg-app.jar') (Join-Path $Root 'app\smg-app.jar.prev') -Force
  Copy-Item $JarPath (Join-Path $Root 'app\smg-app.jar') -Force
  & $svc start
  Write-Host 'Upgraded. Check logs\ for the Flyway migration and run scripts\smoke\smoke.ps1.'
  return
}

foreach ($d in 'app', 'bin', 'config', 'logs', 'tmp') { New-Item -ItemType Directory -Force (Join-Path $Root $d) | Out-Null }
Copy-Item $JarPath (Join-Path $Root 'app\smg-app.jar') -Force
Copy-Item $WinSwPath $svc -Force
Copy-Item (Join-Path $here 'smg-service.xml') (Join-Path $Root 'bin\smg-service.xml') -Force   # WinSW pairs exe and xml by name
Copy-Item (Join-Path $here 'run.ps1') (Join-Path $Root 'bin\run.ps1') -Force
foreach ($s in 'start.ps1', 'stop.ps1', 'uninstall.ps1') { Copy-Item (Join-Path $here $s) (Join-Path $Root "bin\$s") -Force }

$envFile = Join-Path $Root 'config\smg.env'
if (-not (Test-Path $envFile)) { Copy-Item (Join-Path $here 'smg.env.example') $envFile }
# Secrets file: SYSTEM and Administrators only.
& icacls $envFile /inheritance:r /grant:r 'SYSTEM:(F)' 'BUILTIN\Administrators:(F)' | Out-Null

& $svc install
Write-Host "Installed. Edit $envFile (replace every CHANGE_ME), then run $Root\bin\start.ps1."
