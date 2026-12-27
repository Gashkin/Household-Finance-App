param([ValidateRange(1024,65535)][int]$Port=8080, [string]$HomeDeviceConfig)
. "$PSScriptRoot\Common.ps1"
$root = Get-InstanceRoot
$manifest = Get-PackageManifest $PSScriptRoot
$mutex = New-Object Threading.Mutex($false, 'Local\HouseholdFinance-Instance')
if (-not $mutex.WaitOne(0)) { throw 'Household Finance is already running.' }
try {
    # Read after the lock: readiness/disable must not race the launch decision.
    $config = Read-PrivateConfig $root
    if ($config.Production) {
        Assert-ProductionReleaseCleared $manifest
        if ($Port -ne 8080) { throw 'Production callback requires port 8080.' }
        Assert-StandardRuntimeIdentity | Out-Null
        Test-EncryptedDevice $root
    }
    if ($HomeDeviceConfig) {
        if ($config.Production) { throw 'Home device access cannot run with production banking enabled.' }
        $homeFile=(Get-Item -LiteralPath $HomeDeviceConfig -ErrorAction Stop).FullName
        $homeBase=(Join-Path $root 'home-devices')+[IO.Path]::DirectorySeparatorChar
        if (!$homeFile.StartsWith($homeBase,[StringComparison]::OrdinalIgnoreCase)) { throw 'Use a provisioned configuration inside home-devices.' }
        Assert-PrivatePath $homeFile
        $homeConfig=Import-Clixml -LiteralPath $homeFile
        if ($homeConfig.Version -ne 1) { throw 'Unsupported home device configuration.' }
        $keyPath=(Get-Item -LiteralPath $homeConfig.KeyStore).FullName
        if (!$keyPath.StartsWith($homeBase,[StringComparison]::OrdinalIgnoreCase)) { throw 'Invalid home device keystore path.' }
        Assert-PrivatePath $keyPath
        $env:WORKSPACE_HOME_ENABLED='true'; $env:WORKSPACE_HOME_ADDRESS=$homeConfig.Address
        $env:WORKSPACE_HOME_SUBNET=$homeConfig.Subnet; $env:WORKSPACE_HOME_PORT=[string]$homeConfig.Port
        $env:WORKSPACE_HOME_KEYSTORE=$keyPath; $env:WORKSPACE_HOME_PASSWORD=Get-PlainSecret $homeConfig.Password
    } else {
        $env:WORKSPACE_HOME_ENABLED='false'
    }
    $data = Join-Path $root 'data'
    if (-not (Test-Path -LiteralPath $data)) { New-Item -ItemType Directory -Path $data | Out-Null; Set-PrivatePath $data $true }
    Assert-PrivatePath $data
    # Override inherited development settings; no sandbox or model/network exposure in the release.
    $env:BANK_SANDBOX_ENABLED='false'; $env:BANK_PRODUCTION_ENABLED='false'; $env:BANK_PRODUCTION_READINESS='false'; $env:EVIDENCE_AI_ENABLED='false'
    $env:WORKSPACE_OPERATIONS_DIR=Join-Path $data 'operations'
    $env:WORKSPACE_RELEASE=$manifest.commit
    $env:SERVER_ADDRESS='127.0.0.1'; $env:SERVER_PORT=[string]$Port; $env:WORKSPACE_ORIGINS="http://127.0.0.1:$Port"
    $env:WORKSPACE_PASSWORD=Get-PlainSecret $config.Password
    $env:SPRING_DATASOURCE_URL='jdbc:h2:file:' + (Join-Path $data 'household-finance').Replace('\','/') + ';WRITE_DELAY=0'
    $env:SPRING_DATASOURCE_USERNAME='sa'; $env:SPRING_DATASOURCE_PASSWORD=''
    $env:SPRING_JPA_HIBERNATE_DDL_AUTO='validate'
    $env:SPRING_FLYWAY_ENABLED='true'; $env:SPRING_FLYWAY_BASELINE_ON_MIGRATE='false'
    $env:SPRING_FLYWAY_CLEAN_DISABLED='true'; $env:SPRING_FLYWAY_VALIDATE_ON_MIGRATE='true'
    if ($config.Production) {
        if ($config.ReadinessCommit -ne $manifest.commit -or [DateTimeOffset]::Parse($config.ReadinessAt).AddDays(7) -lt [DateTimeOffset]::UtcNow) { throw 'Production readiness is missing, expired, or belongs to a different release. Run Readiness.ps1 before using bank data.' }
        Assert-PrivatePath $config.KeyPath
        $env:BANK_PRODUCTION_APP_ID=$config.AppId; $env:BANK_PRODUCTION_KEY_PATH=$config.KeyPath
        $env:BANK_PRODUCTION_STORAGE_KEY=Get-PlainSecret $config.StorageKey
        $env:BANK_PRODUCTION_STORE_PATH=Join-Path $data 'bank-connection.bin'
        $env:BANK_PRODUCTION_CALLBACK='http://127.0.0.1:8080/bank/callback'
        $env:BANK_PRODUCTION_READINESS='true'; $env:BANK_PRODUCTION_ENABLED='true'
    }
    Set-Location $root
    # Foreground process: closing this window stops the local instance. No background sync/service.
    Write-Host "Open http://127.0.0.1:$Port in your browser. Keep this window open; Ctrl+C stops the instance."
    # A marker survives a failure before Spring can initialize its diagnostics.
    $launchMarker=Join-Path $data 'launch-pending'
    if(Test-Path -LiteralPath $launchMarker) { Assert-PrivatePath $launchMarker; $env:WORKSPACE_PREVIOUS_START_FAILED='true' }
    [IO.File]::WriteAllText($launchMarker,'pending')
    & (Join-Path $PSScriptRoot 'runtime\bin\java.exe') -jar (Join-Path $PSScriptRoot 'app.jar') '--spring.flyway.ignore-migration-patterns=' '--workbook.import.enabled=false'
    if ($LASTEXITCODE -ne 0) { throw 'Application stopped with an error. Keep the data directory; follow the recovery guide.' }
} finally {
    foreach ($name in @('WORKSPACE_HOME_ENABLED','WORKSPACE_HOME_ADDRESS','WORKSPACE_HOME_SUBNET','WORKSPACE_HOME_PORT','WORKSPACE_HOME_KEYSTORE','WORKSPACE_HOME_PASSWORD','WORKSPACE_PASSWORD','BANK_PRODUCTION_APP_ID','BANK_PRODUCTION_KEY_PATH','BANK_PRODUCTION_CALLBACK','BANK_PRODUCTION_STORE_PATH','BANK_PRODUCTION_STORAGE_KEY','BANK_PRODUCTION_ENABLED','BANK_PRODUCTION_READINESS','SPRING_DATASOURCE_URL','WORKSPACE_OPERATIONS_DIR','WORKSPACE_RELEASE','WORKSPACE_PREVIOUS_START_FAILED')) { [Environment]::SetEnvironmentVariable($name,$null,'Process') }
    $mutex.ReleaseMutex(); $mutex.Dispose()
}
