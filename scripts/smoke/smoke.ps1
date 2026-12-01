# Read-only smoke check (PR-F045). Usage: smoke.ps1 -BaseUrl https://smg.example.internal
# Optional: -Session <SESSION cookie value> also checks /api/v1/system/info = 200. The server certificate must be trusted.
param([Parameter(Mandatory)][string]$BaseUrl, [string]$Session = $env:SMG_SMOKE_SESSION)
$ErrorActionPreference = 'Stop'
$base = $BaseUrl.TrimEnd('/')
$script:fail = 0

function Invoke-Status([string]$Url, [string]$Method = 'GET', [hashtable]$Headers = @{}) {
  try {
    $p = @{ Uri = $Url; Method = $Method; Headers = $Headers; UseBasicParsing = $true; TimeoutSec = 15; MaximumRedirection = 0 }
    if ($Method -eq 'POST') { $p.Body = '{}'; $p.ContentType = 'application/json' }
    $r = Invoke-WebRequest @p
    return @{ Code = [int]$r.StatusCode; Body = [string]$r.Content }
  } catch {
    $resp = $_.Exception.Response
    if ($resp) { return @{ Code = [int]$resp.StatusCode; Body = '' } }
    return @{ Code = 0; Body = '' }   # no listener
  }
}
function Check([string]$Name, [bool]$Ok, $Code) {
  if ($Ok) { Write-Host "PASS $Name" } else { Write-Host "FAIL $Name (status $Code)"; $script:fail = 1 }
}

$r = Invoke-Status "$base/actuator/health";           Check 'health' ($r.Code -eq 200 -and $r.Body -match '"UP"') $r.Code
$r = Invoke-Status "$base/actuator/health/readiness"; Check 'readiness' ($r.Code -eq 200) $r.Code
$r = Invoke-Status "$base/login";                     Check 'login page (SPA shell)' ($r.Code -eq 200 -and $r.Body -match '<app-root') $r.Code
if ($Session) {
  $r = Invoke-Status "$base/api/v1/system/info" 'GET' @{ Cookie = "SESSION=$Session" }
  Check 'system info (session)' ($r.Code -eq 200 -and $r.Body -match '"version"') $r.Code
} else {
  $r = Invoke-Status "$base/api/v1/system/info";      Check 'system info is protected (401 without session)' ($r.Code -eq 401) $r.Code
}
# Webhook over plain http must be refused (403, a redirect, or no http listener at all).
$hook = ($base -replace '^https:', 'http:') + '/api/v1/webhooks/gitlab/1'
$r = Invoke-Status $hook 'POST'
Check 'webhook refused over http' (@(0, 301, 302, 307, 308, 403) -contains $r.Code) $r.Code
exit $script:fail
