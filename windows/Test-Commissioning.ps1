# Negative commissioning probes. No financial files or settings are changed.
$ErrorActionPreference='Stop'
$probe=Join-Path $PSScriptRoot 'Test-IdentityBoundary.ps1'
function Assert-Rejected([string[]]$Arguments,[string]$Expected) {
    $previous = $ErrorActionPreference
    try {
        $ErrorActionPreference='Continue'
        $output = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $probe @Arguments 2>&1 | Out-String
    } finally { $ErrorActionPreference=$previous }
    if ($LASTEXITCODE -eq 0 -or $output -notmatch $Expected) {
        throw "Expected rejection was not observed: $Expected"
    }
}
Assert-Rejected @('-Mode','RuntimeFiles','-RuntimeSid','invalid','-InstanceRoot','C:\HouseholdFinance') 'A local runtime user SID is required'
Assert-Rejected @('-Mode','Encryption','-RuntimeSid','S-1-5-21-1-2-3-4','-InstanceRoot','\\server\share\HouseholdFinance') 'administrator PowerShell|absolute local instance path'
# Exercise the existing fail-closed encryption verifier using synthetic CIM responses.
. (Join-Path $PSScriptRoot 'Common.ps1')
function Get-CimInstance {
    if ($script:queryFails) { throw 'Synthetic query denied' }
    [PSCustomObject]@{ DriveLetter='C:' }
}
function Invoke-CimMethod {
    param($InputObject,$MethodName)
    if ($MethodName -eq 'GetProtectionStatus') {
        return [PSCustomObject]@{ReturnValue=0;ProtectionStatus=$script:protection}
    }
    [PSCustomObject]@{ReturnValue=0;ConversionStatus=$script:conversion}
}
$script:queryFails=$false
$script:protection=1
$script:conversion=1
Test-EncryptedDevice 'C:\HouseholdFinance'
foreach ($case in @('unprotected','partial','query-denied')) {
    $script:protection=if ($case -eq 'unprotected') {0} else {1}
    $script:conversion=if ($case -eq 'partial') {2} else {1}
    $script:queryFails=$case -eq 'query-denied'
    $rejected=$false
    try { Test-EncryptedDevice 'C:\HouseholdFinance' } catch { $rejected=$true }
    if (-not $rejected) { throw "Encryption check incorrectly passed: $case" }
}
Write-Host 'Negative commissioning probes passed.'
