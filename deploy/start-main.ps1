param([switch]$Verify)
$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$rev = (& git -C $root rev-parse --short HEAD 2>$null | Select-Object -First 1)
if (!$rev) { $rev = 'unknown' }
$envFile = Join-Path $root '.env'
if (!(Test-Path -LiteralPath $envFile)) { throw 'Missing .env. Configure it with deploy/init-env.mjs first.' }

$cfg = @{}
foreach ($line in Get-Content -LiteralPath $envFile -Encoding UTF8) {
  if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)=(.*)$') { $cfg[$Matches[1]] = $Matches[2].Trim() }
}
foreach ($key in 'DB_PASSWORD','MYSQL_ROOT_PASSWORD','JWT_SECRET','DEMO_USER_PASSWORD','DEMO_ADMIN_PASSWORD') {
  if (!$cfg.ContainsKey($key) -or !$cfg[$key]) { throw "Missing $key in .env" }
}

# Reuse the first deployment data directory across upgrades so orders, users and files survive.
$homeDir = if ($env:DRIVEFLOW_MAIN_HOME) { $env:DRIVEFLOW_MAIN_HOME } else { 'D:\workspace\DriveFlow-Main-2908b8e' }
$mysqlBin = if ($env:MYSQL_BIN) { $env:MYSQL_BIN } else { 'D:\software engineering\tmp\mysql-s2-runtime\mysql-8.4.13-winx64\bin' }
if (!$env:JAVA_HOME -and (Test-Path 'E:\download\java\bin\java.exe')) { $env:JAVA_HOME = 'E:\download\java' }
$javaExe = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java.exe' }

$dbPort = 23318
$apiPort = 28182
$uiPort = 15185
$base = "http://127.0.0.1:$uiPort"
$apiHealth = "http://127.0.0.1:$apiPort/api/v1/health"
$dbName = 'driveflow_basic'

function Test-Health([string]$Uri) {
  try {
    $result = Invoke-RestMethod -Uri $Uri -TimeoutSec 4
    return $result.data.status -eq 'UP'
  } catch { return $false }
}

if ($Verify) {
  if (!(Test-Health $apiHealth) -or !(Test-Health "$base/api/v1/health")) { throw 'Deployed instance is not healthy.' }
  Write-Host "Release ready: $base (main@$rev)"
  exit 0
}

if (!(Test-Path -LiteralPath "$mysqlBin\mysqld.exe")) { throw "Set MYSQL_BIN to the MySQL 8.4 bin folder." }
if (!(Test-Path -LiteralPath "web\node_modules\vite\bin\vite.js")) { throw 'Frontend dependencies are missing. Run npm ci in web first.' }
if (!(Test-Path -LiteralPath 'server\target\driveflow.jar')) { throw 'Backend JAR is missing. Build it with .\mvnw.cmd -DskipTests package first.' }
if ($homeDir -notmatch '^[A-Za-z]:[\\/][A-Za-z0-9_\\/.-]+$') { throw 'Use a simple absolute data path without spaces.' }

# The secrets in .env are generated hex strings; refuse values that would need SQL escaping.
foreach ($key in 'DB_PASSWORD','MYSQL_ROOT_PASSWORD') {
  if ($cfg[$key] -notmatch '^[A-Za-z0-9._+=@/-]+$') { throw "$key contains characters unsupported by this local deployment helper." }
}
if ($cfg['DB_USER'] -notmatch '^[A-Za-z0-9_]+$') { throw 'DB_USER must be alphanumeric.' }

$marker = "$homeDir\basic.marker"
New-Item -ItemType Directory -Path $homeDir -Force | Out-Null
if (!(Test-Path -LiteralPath $marker)) {
  if (Get-ChildItem -LiteralPath $homeDir -Force) { throw 'Refusing to initialize a non-empty deployment directory.' }
  Set-Content -LiteralPath $marker -Value 'DriveFlow main 2908b8ef local deployment' -Encoding Ascii
}

$initSql = "$homeDir\boot.sql"
$db = $null
$api = $null
$ui = $null
$completed = $false
try {
  if (!(Test-Path -LiteralPath "$homeDir\db")) {
    Write-Host 'Initializing private MySQL...'
    & "$mysqlBin\mysqld.exe" --no-defaults --initialize-insecure "--datadir=$homeDir\db" "--log-error=$homeDir\init.log"
    if ($LASTEXITCODE -ne 0) { throw "MySQL initialization failed. See $homeDir\init.log" }
  }

  foreach ($port in $dbPort,$apiPort,$uiPort) {
    $probe = New-Object Net.Sockets.TcpListener([Net.IPAddress]::Loopback,$port)
    try { $probe.Start() } catch { throw "Port $port is busy. Run deploy/stop-main.ps1 before starting another instance." } finally { $probe.Stop() }
  }

  @(
    "ALTER USER 'root'@'localhost' IDENTIFIED BY '$($cfg['MYSQL_ROOT_PASSWORD'])';",
    "CREATE DATABASE IF NOT EXISTS ``$dbName`` CHARACTER SET utf8mb4;",
    "CREATE USER IF NOT EXISTS '$($cfg['DB_USER'])'@'localhost' IDENTIFIED BY '$($cfg['DB_PASSWORD'])';",
    "ALTER USER '$($cfg['DB_USER'])'@'localhost' IDENTIFIED BY '$($cfg['DB_PASSWORD'])';",
    "GRANT ALL ON ``$dbName``.* TO '$($cfg['DB_USER'])'@'localhost';",
    'FLUSH PRIVILEGES;'
  ) | Set-Content -LiteralPath $initSql -Encoding Ascii

  Remove-Item -LiteralPath "$homeDir\mysql.log","$homeDir\mysql.out.log" -ErrorAction SilentlyContinue
  $db = Start-Process -FilePath "$mysqlBin\mysqld.exe" -ArgumentList "--no-defaults --datadir=$homeDir\db --bind-address=127.0.0.1 --port=$dbPort --innodb-redo-log-capacity=512M --innodb-buffer-pool-size=384M --mysqlx=OFF --init-file=$initSql --console" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$homeDir\mysql.out.log" -RedirectStandardError "$homeDir\mysql.log"
  Set-Content -LiteralPath "$homeDir\db.pid" -Value $db.Id -Encoding Ascii
  $ready = $false
  for ($i = 0; $i -lt 90; $i++) {
    Start-Sleep 1
    if ($db.HasExited) { throw "MySQL stopped during startup. See $homeDir\mysql.log" }
    if ((Test-Path -LiteralPath "$homeDir\mysql.log") -and (Select-String -LiteralPath "$homeDir\mysql.log" -Pattern 'ready for connections' -Quiet)) { $ready = $true; break }
  }
  if (!$ready) { throw 'Database startup timed out.' }
  Remove-Item -LiteralPath $initSql -ErrorAction SilentlyContinue

  $env:DB_HOST = '127.0.0.1'
  $env:DB_PORT = "$dbPort"
  $env:DB_NAME = $dbName
  $env:DB_USER = $cfg['DB_USER']
  $env:DB_PASSWORD = $cfg['DB_PASSWORD']
  $env:SERVER_ADDRESS = '127.0.0.1'
  $env:SERVER_PORT = "$apiPort"
  $env:JWT_SECRET = $cfg['JWT_SECRET']
  $env:DEMO_ENABLED = 'true'
  $env:DEMO_USER_PASSWORD = $cfg['DEMO_USER_PASSWORD']
  $env:DEMO_ADMIN_PASSWORD = $cfg['DEMO_ADMIN_PASSWORD']
  $env:FILE_STORAGE_DIR = "$homeDir\files"
  $env:DRIVEFLOW_BASIC_ENABLED = 'true'
  $env:API_TARGET = "http://127.0.0.1:$apiPort"

  Write-Host 'Starting backend and importing the 300-order demonstration set on first launch...'
  $api = Start-Process -FilePath $javaExe -ArgumentList "-jar `"$root\server\target\driveflow.jar`"" -WorkingDirectory "$root\server" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$homeDir\server.log" -RedirectStandardError "$homeDir\server.error.log"
  Set-Content -LiteralPath "$homeDir\server.pid" -Value $api.Id -Encoding Ascii
  $apiReady = $false
  for ($i = 0; $i -lt 900; $i++) {
    Start-Sleep 1
    if ($api.HasExited) { throw "Backend exited during startup. See $homeDir\server.log and server.error.log" }
    if ((Test-Path -LiteralPath "$homeDir\server.log") -and (Select-String -LiteralPath "$homeDir\server.log" -Pattern 'Basic ready:' -Quiet) -and (Test-Health $apiHealth)) { $apiReady = $true; break }
    if ($i % 20 -eq 19) {
      $line = Get-Content -LiteralPath "$homeDir\server.log" -Tail 1 -ErrorAction SilentlyContinue
      if ($line) { Write-Host $line }
    }
  }
  if (!$apiReady) { throw "Backend startup timed out. See $homeDir\server.log" }

  # Keep Vite running when the launching terminal or stdin pipe closes.
  $env:CI = 'true'
  # Listen on all interfaces so devices on the same LAN can open the system. API and DB stay loopback-only.
  $ui = Start-Process -FilePath 'node.exe' -ArgumentList 'node_modules/vite/bin/vite.js','--host','0.0.0.0','--port',"$uiPort",'--strictPort' -WorkingDirectory "$root\web" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$homeDir\ui.log" -RedirectStandardError "$homeDir\ui.error.log"
  Remove-Item Env:CI -ErrorAction SilentlyContinue
  Set-Content -LiteralPath "$homeDir\ui.pid" -Value $ui.Id -Encoding Ascii
  $uiReady = $false
  for ($i = 0; $i -lt 60; $i++) {
    Start-Sleep 1
    if ($ui.HasExited) { throw "Frontend exited during startup. See $homeDir\ui.error.log" }
    if (Test-Health "$base/api/v1/health") { $uiReady = $true; break }
  }
  if (!$uiReady) { throw 'Frontend proxy is not ready.' }
  $completed = $true
  Write-Host "Release ready: $base (main@$rev, database port $dbPort, API port $apiPort)"
} finally {
  Remove-Item -LiteralPath $initSql -ErrorAction SilentlyContinue
  if (!$completed) {
    foreach ($process in @($ui,$api)) {
      if ($process -and !$process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
    }
    if ($db -and !$db.HasExited) {
      $env:MYSQL_PWD = $cfg['MYSQL_ROOT_PASSWORD']
      & "$mysqlBin\mysqladmin.exe" --no-defaults --host=127.0.0.1 "-P$dbPort" -uroot --connect-timeout=4 shutdown 2>$null | Out-Null
      Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue
      if (!$db.WaitForExit(15000)) { Stop-Process -Id $db.Id -Force -ErrorAction SilentlyContinue }
    }
  }
}
