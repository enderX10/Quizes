@echo off
rem Starts and stops the game on this computer and on the Raspberry Pi.
rem Double-click it for a menu, or run: Quizes.bat start / Quizes.bat stop / Quizes.bat status
title Quizes
set "QUIZES_FILE=%~f0"
set "QUIZES_ACTION=%~1"
powershell -NoProfile -ExecutionPolicy Bypass -Command "& ([scriptblock]::Create(((Get-Content -Raw -LiteralPath $env:QUIZES_FILE) -split '#POWERSHELL#\r?\n')[-1]))"
exit /b
#POWERSHELL#
$PI = 'pi@192.168.1.20'      # change this if the Pi gets another address

$folder = Split-Path $env:QUIZES_FILE
$python = Join-Path $folder 'venv-win\Scripts\python.exe'
$port = if ($env:PORT) { [int]$env:PORT } else { 5000 }
$piAddress = $PI.Split('@')[1]

function Test-Game($address) {
    try { (Invoke-RestMethod "http://${address}/ping" -TimeoutSec 3).app -eq 'quizes' } catch { $false }
}

# Answers "game wifi", for example "active inactive", or nothing if the Pi can't be reached.
function Get-PiState {
    $lines = @(ssh -n -o BatchMode=yes -o ConnectTimeout=6 $PI 'systemctl is-active quizes quizes-hotspot' 2>$null)
    if ($lines.Count -eq 2) { $lines -join ' ' }
}

function Show-Status {
    Write-Host ''
    if (Test-Game "127.0.0.1:$port") { Write-Host "  Computer:      ON    http://localhost:$port/setup" -ForegroundColor Green }
    else { Write-Host '  Computer:      OFF' -ForegroundColor DarkGray }
    $state = Get-PiState
    if (-not $state) { Write-Host "  Raspberry Pi:  not reachable at $piAddress" -ForegroundColor Yellow; return }
    $game, $wifi = $state.Split(' ')
    if ($game -eq 'active') { Write-Host "  Raspberry Pi:  ON    http://${piAddress}:5000/setup" -ForegroundColor Green }
    else { Write-Host '  Raspberry Pi:  OFF' -ForegroundColor DarkGray }
    if ($wifi -eq 'active') { Write-Host '  Wi-Fi "Quiz":  ON' -ForegroundColor Green }
    else { Write-Host '  Wi-Fi "Quiz":  OFF' -ForegroundColor DarkGray }
}

function Start-Computer {
    if (Test-Game "127.0.0.1:$port") { Write-Host 'Computer: already running.'; return }
    if (-not (Test-Path $python)) { Write-Host 'Computer: venv-win is missing, see README.txt.' -ForegroundColor Red; return }
    if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
        Write-Host "Computer: another program already uses port $port." -ForegroundColor Red; return
    }
    Write-Host 'Computer: starting...'
    Start-Process $python -ArgumentList '-W', 'ignore', 'app.py' -WorkingDirectory $folder -WindowStyle Minimized
    foreach ($i in 1..20) {
        if (Test-Game "127.0.0.1:$port") { Write-Host 'Computer: started.' -ForegroundColor Green; return }
        Start-Sleep 1
    }
    Write-Host 'Computer: the game did not start. Run app.py by hand to see the error (README.txt).' -ForegroundColor Red
}

function Stop-Computer {
    $owner = (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1).OwningProcess
    if (-not $owner) { Write-Host 'Computer: already off.'; return }
    # Only ever stop this game, not some other program on the same port.
    $process = Get-CimInstance Win32_Process -Filter "ProcessId=$owner"
    if ($process.CommandLine -notmatch 'app\.py' -or -not (Test-Game "127.0.0.1:$port")) {
        Write-Host "Computer: port $port belongs to another program, leaving it alone." -ForegroundColor Red; return
    }
    # In a venv, python.exe is a small launcher that runs the real Python as its child.
    $parent = Get-CimInstance Win32_Process -Filter "ProcessId=$($process.ParentProcessId)"
    Stop-Process -Id $owner -Force
    if ($parent.Name -eq 'python.exe' -and $parent.CommandLine -match 'app\.py') {
        Stop-Process -Id $parent.ProcessId -Force -ErrorAction SilentlyContinue
    }
    Write-Host 'Computer: stopped.' -ForegroundColor Green
}

function Set-Pi($action) {
    $state = Get-PiState
    if (-not $state) { Write-Host "Raspberry Pi: not reachable at $piAddress. Is it switched on?" -ForegroundColor Yellow; return }
    $starting = $action -eq 'start'
    if ($starting -and $state -eq 'active active') { Write-Host 'Raspberry Pi: already running.'; return }
    if (-not $starting -and $state -notmatch '\bactive|activating') { Write-Host 'Raspberry Pi: already off.'; return }
    Write-Host "Raspberry Pi: $action. Type the Pi's password if it asks (it stays invisible)."
    ssh -t -o ConnectTimeout=6 $PI "sudo systemctl $action quizes quizes-hotspot"
    if ($LASTEXITCODE -ne 0) { Write-Host "Raspberry Pi: $action failed." -ForegroundColor Red; return }
    if (-not $starting) { Write-Host 'Raspberry Pi: stopped, with its Wi-Fi.' -ForegroundColor Green; return }
    Write-Host 'Raspberry Pi: waiting for its Wi-Fi, up to a minute...'
    ssh -n -o BatchMode=yes $PI 'for i in $(seq 60); do ip -4 addr show ap0 2>/dev/null | grep -q 10.42.0.1 && exit 0; sleep 1; done; exit 1'
    if ($LASTEXITCODE -eq 0) { Write-Host 'Raspberry Pi: started, with its Wi-Fi.' -ForegroundColor Green }
    else { Write-Host 'Raspberry Pi: the game Wi-Fi did not start.' -ForegroundColor Red }
}

function Invoke-Action($action) {
    if ($action -eq 'start') { Start-Computer; Set-Pi start }
    if ($action -eq 'stop') { Stop-Computer; Set-Pi stop }
    Show-Status
}

if ($env:QUIZES_ACTION) {
    if ($env:QUIZES_ACTION -notin 'start', 'stop', 'status') { Write-Host 'Use: Quizes.bat start, stop or status'; return }
    Invoke-Action $env:QUIZES_ACTION
    return
}
Write-Host 'QUIZES' -ForegroundColor Cyan
Show-Status
while ($true) {
    Write-Host "`n  1 - Start both    2 - Stop both    3 - Refresh    0 - Exit`n"
    $choice = Read-Host 'Choose'
    if ($null -eq $choice -or ($choice -eq "" -and [Console]::IsInputRedirected)) { exit }
    switch ($choice) {
        '1' { Invoke-Action start }
        '2' { Invoke-Action stop }
        '3' { Show-Status }
        '0' { exit }
    }
}
