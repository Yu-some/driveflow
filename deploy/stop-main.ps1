$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
# The historical data directory name is reused; upgrades never reset it.
$homeDir = if ($env:DRIVEFLOW_MAIN_HOME) { $env:DRIVEFLOW_MAIN_HOME } else { 'D:\workspace\DriveFlow-Main-2908b8e' }
$mysqlBin = if ($env:MYSQL_BIN) { $env:MYSQL_BIN } else { 'D:\software engineering\tmp\mysql-s2-runtime\mysql-8.4.13-winx64\bin' }
$dbPort = 23318

foreach ($name in 'ui','server') {
  $pidFile = Join-Path $homeDir "$name.pid"
  if (Test-Path -LiteralPath $pidFile) {
    $processId = (Get-Content -LiteralPath $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    if ($processId -match '^\d+$') { Stop-Process -Id ([int]$processId) -Force -ErrorAction SilentlyContinue }
    Remove-Item -LiteralPath $pidFile -ErrorAction SilentlyContinue
  }
}

$envFile = Join-Path $root '.env'
if (Test-Path -LiteralPath $envFile) {
  foreach ($line in Get-Content -LiteralPath $envFile -Encoding UTF8) {
    if ($line -match '^MYSQL_ROOT_PASSWORD=(.+)$') { $env:MYSQL_PWD = $Matches[1].Trim() }
  }
  if ($env:MYSQL_PWD -and (Test-Path -LiteralPath "$mysqlBin\mysqladmin.exe")) {
    & "$mysqlBin\mysqladmin.exe" --no-defaults --host=127.0.0.1 "-P$dbPort" -uroot --connect-timeout=4 shutdown 2>$null | Out-Null
  }
  Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue
}
Start-Sleep 2
$dbPidFile = Join-Path $homeDir 'db.pid'
if (Test-Path -LiteralPath $dbPidFile) {
  $processId = (Get-Content -LiteralPath $dbPidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
  if ($processId -match '^\d+$') { Stop-Process -Id ([int]$processId) -Force -ErrorAction SilentlyContinue }
  Remove-Item -LiteralPath $dbPidFile -ErrorAction SilentlyContinue
}
Write-Host 'DriveFlow main deployment stopped.'
