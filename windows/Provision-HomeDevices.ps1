param(
    [Parameter(Mandatory=$true)][string]$Address,
    [Parameter(Mandatory=$true)][string]$Subnet,
    [ValidateRange(1024,65535)][int]$Port=8443
)
$ErrorActionPreference='Stop'
. "$PSScriptRoot\Common.ps1"
$root=Get-InstanceRoot
Assert-PrivatePath $root
$base=Join-Path $root 'home-devices'
if(!(Test-Path -LiteralPath $base)){ New-Item -ItemType Directory -Path $base | Out-Null; Set-PrivatePath $base $true }
Assert-PrivatePath $base
# The backend repeats these checks, including the directly attached interface prefix.
$ip=$null
if(![Net.IPAddress]::TryParse($Address,[ref]$ip) -or $ip.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or $ip.ToString() -ne $Address){throw 'Use a canonical IPv4 address.'}
$parts=$Subnet.Split('/')
$adapter=@(Get-NetIPAddress -AddressFamily IPv4 -IPAddress $Address -ErrorAction Stop | Where-Object {$_.AddressState -eq 'Preferred'})
if($parts.Count -ne 2 -or $adapter.Count -ne 1 -or [string]$adapter[0].PrefixLength -ne $parts[1]){throw 'Use the directly attached interface subnet and prefix.'}
$dir=Join-Path $base ([Guid]::NewGuid().ToString())
New-Item -ItemType Directory -Path $dir | Out-Null
Set-PrivatePath $dir $true
$runtime=Join-Path $PSScriptRoot 'runtime\bin\keytool.exe'
if(!(Test-Path -LiteralPath $runtime)){throw 'Run this script from the installed release.'}
$bytes=New-Object byte[] 32
$rng=[Security.Cryptography.RandomNumberGenerator]::Create()
try{$rng.GetBytes($bytes)}finally{$rng.Dispose()}
$plain=[Convert]::ToBase64String($bytes)
[Array]::Clear($bytes,0,$bytes.Length)
$ca=Join-Path $dir 'authority.p12'
$server=Join-Path $dir 'server.p12'
$public=Join-Path $dir 'home-ca.cer'
$csr=Join-Path $dir 'server.csr'
$signed=Join-Path $dir 'server.cer'
function Invoke-HomeKeytool([string[]]$Arguments){
    & $runtime @Arguments
    if($LASTEXITCODE -ne 0){throw 'Certificate provisioning failed. Keep the existing configuration and inspect the new private directory.'}
}
$env:HF_KEYTOOL_PASSWORD=$plain
try {
    Invoke-HomeKeytool @('-genkeypair','-alias','authority','-keyalg','RSA','-keysize','3072','-sigalg','SHA256withRSA','-validity','3650','-dname','CN=Household Finance Home CA','-ext','BC=ca:true','-ext','KU=keyCertSign,cRLSign','-storetype','PKCS12','-keystore',$ca,'-storepass:env','HF_KEYTOOL_PASSWORD')
    Invoke-HomeKeytool @('-exportcert','-alias','authority','-keystore',$ca,'-storepass:env','HF_KEYTOOL_PASSWORD','-file',$public)
    Invoke-HomeKeytool @('-genkeypair','-alias','server','-keyalg','RSA','-keysize','3072','-sigalg','SHA256withRSA','-validity','365','-dname','CN=Household Finance Home','-storetype','PKCS12','-keystore',$server,'-storepass:env','HF_KEYTOOL_PASSWORD')
    Invoke-HomeKeytool @('-certreq','-alias','server','-keystore',$server,'-storepass:env','HF_KEYTOOL_PASSWORD','-file',$csr)
    Invoke-HomeKeytool @('-gencert','-alias','authority','-keystore',$ca,'-storepass:env','HF_KEYTOOL_PASSWORD','-infile',$csr,'-outfile',$signed,'-validity','365','-ext',"SAN=ip:$Address",'-ext','KU=digitalSignature,keyEncipherment','-ext','EKU=serverAuth')
    Invoke-HomeKeytool @('-importcert','-noprompt','-alias','authority','-keystore',$server,'-storepass:env','HF_KEYTOOL_PASSWORD','-file',$public)
    Invoke-HomeKeytool @('-importcert','-noprompt','-alias','server','-keystore',$server,'-storepass:env','HF_KEYTOOL_PASSWORD','-file',$signed)
    $config=Join-Path $dir 'home.xml'
    [pscustomobject]@{Version=1;Address=$Address;Subnet=$Subnet;Port=$Port;KeyStore=$server;Password=(ConvertTo-SecureString $plain -AsPlainText -Force)} | Export-Clixml -LiteralPath $config
    Set-PrivatePath $config $false
    Write-Host "Configuration: $config"
    Write-Host "Public CA certificate: $public"
    Write-Host "Verify SHA256 on this computer before trusting the CA:"
    Get-FileHash -LiteralPath $public -Algorithm SHA256 | Format-List
} finally {
    Remove-Item Env:HF_KEYTOOL_PASSWORD -ErrorAction SilentlyContinue
    $plain=$null
}
