# Turns the Windows mobile hotspot on and off for guests. Used by quizes_desktop.py.
# QUIZES_HOTSPOT = status, on or off; for "on" also QUIZES_WIFI_NAME and QUIZES_WIFI_PASSWORD.
# Prints one line of JSON.
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$answer = @{ state = 'Off'; clients = 0; max = 0; address = ''; error = '' }
try {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    [void][Windows.Networking.Connectivity.NetworkInformation, Windows.Networking.Connectivity, ContentType = WindowsRuntime]
    [void][Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager, Windows.Networking.NetworkOperators, ContentType = WindowsRuntime]
    [void][Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult, Windows.Networking.NetworkOperators, ContentType = WindowsRuntime]
    $Manager = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager]
    $Info = [Windows.Networking.Connectivity.NetworkInformation]

    # Waits for a Windows operation; PowerShell 5 has no "await".
    $methods = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 }
    $forResult = ($methods | Where-Object { $_.IsGenericMethod -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
    $forAction = ($methods | Where-Object { -not $_.IsGenericMethod -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction' })[0]
    function Wait-Result($operation, $type) {
        $task = $forResult.MakeGenericMethod($type).Invoke($null, @($operation))
        if (-not $task.Wait(30000)) { throw 'Windows did not answer in time.' }
        $task.Result
    }
    function Wait-Action($operation) {
        if (-not $forAction.Invoke($null, @($operation)).Wait(15000)) { throw 'Windows did not answer in time.' }
    }

    # The hotspot shares a connection, so Windows needs at least one, even without internet.
    $profiles = @($Info::GetInternetConnectionProfile()) + @($Info::GetConnectionProfiles()) | Where-Object { $_ }
    $why = 'NoNetwork'
    $shared = $null
    foreach ($p in $profiles) {
        $why = [string]$Manager::GetTetheringCapabilityFromConnectionProfile($p)
        if ($why -eq 'Enabled') { $shared = $p; break }
    }
    if (-not $shared) { $answer.state = 'Unavailable'; throw $why }
    $m = $Manager::CreateFromConnectionProfile($shared)
    $answer.max = [int]$m.MaxClientCount
    $resultType = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult]

    if ($env:QUIZES_HOTSPOT -eq 'on') {
        $c = $m.GetCurrentAccessPointConfiguration()
        $changed = $c.Ssid -cne $env:QUIZES_WIFI_NAME -or $c.Passphrase -cne $env:QUIZES_WIFI_PASSWORD
        if ($changed) {
            if ([string]$m.TetheringOperationalState -eq 'On') { [void](Wait-Result $m.StopTetheringAsync() $resultType) }
            $c.Ssid = $env:QUIZES_WIFI_NAME
            $c.Passphrase = $env:QUIZES_WIFI_PASSWORD
            Wait-Action $m.ConfigureAccessPointAsync($c)
        }
        if ([string]$m.TetheringOperationalState -ne 'On') {
            $r = Wait-Result $m.StartTetheringAsync() $resultType
            if ([string]$r.Status -ne 'Success') { throw "$($r.Status) $($r.AdditionalErrorMessage)".Trim() }
        }
        # Otherwise Windows turns the hotspot off after a few minutes without guests.
        try { $Manager::DisableNoConnectionsTimeout() } catch { }
    }
    if ($env:QUIZES_HOTSPOT -eq 'off') {
        if ([string]$m.TetheringOperationalState -ne 'Off') {
            $r = Wait-Result $m.StopTetheringAsync() $resultType
            if ([string]$r.Status -ne 'Success') { throw "$($r.Status) $($r.AdditionalErrorMessage)".Trim() }
        }
        try { $Manager::EnableNoConnectionsTimeout() } catch { }
    }

    $answer.state = [string]$m.TetheringOperationalState
    $answer.clients = [int]$m.ClientCount
    if ($answer.state -eq 'On') {
        foreach ($i in 1..16) {
            $adapter = [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces() |
                Where-Object { $_.Description -like '*Wi-Fi Direct*' -and $_.OperationalStatus -eq 'Up' }
            $ip = $adapter | ForEach-Object { $_.GetIPProperties().UnicastAddresses } |
                Where-Object { $_.Address.AddressFamily -eq 'InterNetwork' -and "$($_.Address)" -notlike '169.254.*' } | Select-Object -First 1
            if ($ip) { $answer.address = "$($ip.Address)"; break }
            if ($env:QUIZES_HOTSPOT -ne 'on') { break }
            Start-Sleep -Milliseconds 500
        }
    }
} catch {
    $e = $_.Exception
    while ($e.InnerException) { $e = $e.InnerException }
    $answer.error = $e.Message
}
$answer | ConvertTo-Json -Compress
