# Start the SMG service. Run elevated.
$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'smg-service.exe') start
