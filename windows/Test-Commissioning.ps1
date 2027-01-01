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
# Load only the two pure commissioning function definitions, without running the probe.
$tokens=$null; $parseErrors=$null
$ast=[System.Management.Automation.Language.Parser]::ParseFile($probe,[ref]$tokens,[ref]$parseErrors)
if ($parseErrors.Count) { throw 'Probe syntax is invalid.' }
foreach ($name in @('Get-InstanceVolume','Test-RuntimeFiles','Assert-EncryptionOperator','Invoke-EncryptionCheck')) {
    $definition=$ast.Find({param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name},$true)
    if (-not $definition) { throw "Missing function $name" }
    . ([scriptblock]::Create($definition.Extent.Text))
}
function Assert-Throws([scriptblock]$Action,[string]$Expected) {
    $message=''
    try { & $Action | Out-Null } catch { $message=$_.Exception.Message }
    if ($message -notmatch $Expected) { throw "Expected $Expected; got $message" }
}
$parent=Join-Path ([IO.Path]::GetTempPath()) ([Guid]::NewGuid().ToString())
$root=Join-Path $parent 'HouseholdFinance'
$file=Join-Path $root 'synthetic.txt'
try {
    [IO.Directory]::CreateDirectory($root) | Out-Null
    [IO.File]::WriteAllText($file,'synthetic')
    $volume=Get-InstanceVolume $root
    if ($volume.Root -ne $root -or $volume.Volume -ne [IO.Path]::GetPathRoot($root)) { throw 'Incorrect volume binding.' }
    Assert-Throws { Get-InstanceVolume '\\server\share\HouseholdFinance' } 'absolute local'
    Assert-Throws { Get-InstanceVolume (Join-Path $parent 'missing') } 'canonical HouseholdFinance'
    function Test-LinkedPath {
        function Get-Item { [PSCustomObject]@{PSIsContainer=$true;Attributes=[IO.FileAttributes]::ReparsePoint;Parent=$null} }
        Assert-Throws { Get-InstanceVolume $root } 'Mounted or linked'
    }
    Test-LinkedPath
    function Test-AclSimulation {
        function Assert-StandardRuntimeIdentity { 'S-1-5-21-1-2-3-4' }
        function Assert-PrivatePath {
            param($Path)
            if ($script:denyAcl -and $Path -eq $file) { throw 'Synthetic ACL failure' }
        }
        $script:denyAcl=$false
        if ((Test-RuntimeFiles $root 'S-1-5-21-1-2-3-4') -ne 1) { throw 'Incorrect private object count.' }
        Assert-Throws { Test-RuntimeFiles $root 'S-1-5-21-1-2-3-5' } 'Wrong runtime identity'
        $script:denyAcl=$true
        Assert-Throws { Test-RuntimeFiles $root 'S-1-5-21-1-2-3-4' } 'Synthetic ACL failure'
    }
    Test-AclSimulation
    function Test-EncryptionSimulation {
        function Assert-EncryptionOperator { }
        function Test-EncryptedDevice {
            param($Path)
            if ($script:encryptionDenied) { throw 'Synthetic encryption failure' }
            if ($Path -ne $root) { throw 'Wrong instance volume' }
        }
        $script:encryptionDenied=$false
        $result=Invoke-EncryptionCheck $root
        if (-not $result.DeviceEncryptionVerified -or $result.RuntimePermissionsChecked -or
            $result.InstanceRoot -ne $root -or $result.Volume -ne [IO.Path]::GetPathRoot($root)) {
            throw 'Incorrect separate encryption evidence.'
        }
        $script:encryptionDenied=$true
        Assert-Throws { Invoke-EncryptionCheck $root } 'Synthetic encryption failure'
    }
    Test-EncryptionSimulation
} finally {
    if ([IO.File]::Exists($file)) { [IO.File]::Delete($file) }
    if ([IO.Directory]::Exists($root)) { [IO.Directory]::Delete($root) }
    if ([IO.Directory]::Exists($parent)) { [IO.Directory]::Delete($parent) }
}
Write-Host 'Commissioning probes passed.'

# Expected rejected child processes must not leak their exit code to CI.
exit 0
