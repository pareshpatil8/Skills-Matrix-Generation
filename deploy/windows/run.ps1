# Launched by the WinSW service (or by hand for diagnosis). Loads smg.env, then runs the jar with the prod profile.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $root 'config\smg.env'
if (-not (Test-Path $envFile)) { throw "Missing $envFile" }
foreach ($line in Get-Content $envFile) {
  if ($line -match '^\s*#' -or $line -notmatch '=') { continue }
  $k, $v = $line -split '=', 2
  [Environment]::SetEnvironmentVariable($k.Trim(), $v.Trim(), 'Process')
}
$env:SPRING_PROFILES_ACTIVE = 'prod'
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java.exe' }
$xms = if ($env:SMG_JVM_XMS) { $env:SMG_JVM_XMS } else { '512m' }
$xmx = if ($env:SMG_JVM_XMX) { $env:SMG_JVM_XMX } else { '2g' }
$jvm = @("-Xms$xms", "-Xmx$xmx", '-XX:+ExitOnOutOfMemoryError', "-Djava.io.tmpdir=$(Join-Path $root 'tmp')",
         '-Dfile.encoding=UTF-8')
& $java @jvm -jar (Join-Path $root 'app\smg-app.jar')
exit $LASTEXITCODE
