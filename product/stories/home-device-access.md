# GBD-29 — Home device access

The installed workspace stays on loopback by default. An owner may explicitly start a second, direct HTTPS listener for a private, directly attached IPv4 subnet. Windows Edge/Chrome and Android Chrome are the intended browsers. Device trust must be installed manually. This feature does not configure routers, public hosting, bank connectivity or proxies.

## Provision on Windows

Use the installed release under the same Windows account that installed the workspace. In PowerShell, obtain the active release path with the following commands.

```powershell
$root = Join-Path $env:LOCALAPPDATA 'HouseholdFinance'
$version = Get-Content (Join-Path $root 'active.txt')
$release = Join-Path $root "versions\$version"
Get-NetIPAddress -AddressFamily IPv4 | Select-Object IPAddress,PrefixLength,InterfaceAlias
```

Choose the trusted home adapter and its directly attached private subnet. The example assumes address 192.168.1.20 and subnet 192.168.1.0/24. Replace both with your actual values.

```powershell
& (Join-Path $release 'Provision-HomeDevices.ps1') -Address 192.168.1.20 -Subnet 192.168.1.0/24
```

The script creates a new private CA and a one-year IP-address certificate in a protected directory under the instance. It prints a configuration path, public CA path and SHA-256 fingerprint. The private keys and DPAPI-protected password stay on the owner’s Windows account. Never copy the private PKCS12 files or configuration to another device. The owner controls the CA, so compromise of its key can affect any device that trusts it.

Verify the public certificate fingerprint on the host and through a separate trusted channel before installing it on each device. On Windows, import the public certificate into the current user's Trusted Root Certification Authorities store. On Android, use Settings → Security → Encryption and credentials → Install a certificate → CA certificate. Android versions and managed-device policies may differ. Chrome must trust the user-installed CA; if policy forbids it, do not bypass certificate warnings. Only install a CA you control. Keep the public certificate and fingerprint available for removal.

## Start and use

Stop the normal workspace first. Start with the exact configuration path printed by provisioning.

```powershell
& (Join-Path $release 'Start.ps1') -HomeDeviceConfig 'C:\Users\OWNER\AppData\Local\HouseholdFinance\home-devices\CONFIG-ID\home.xml'
```

Use the normal loopback address on the host for local recovery. On the home device, open `https://192.168.1.20:8443` using the provisioned address and port. Sign in with a named household account. In Household access, confirm your password to revoke other sessions. Role changes also revoke affected sessions. Leaving the HTTPS page locks its UI and attempts to revoke the session. The browser retries on resume and before sign-in. A home session expires within 30 seconds without a foreground presence renewal, including when a device is offline. The privacy-lock flag is shared between tabs without storing financial data. Reconnect and sign in again after returning.

Windows Firewall must permit the chosen TCP port only on the Private profile, for the chosen local address and subnet. Have the Windows administrator configure that narrowly scoped inbound rule if needed. Do not enable router port forwarding, UPnP, public firewall rules or a reverse proxy. Use a trusted home network. The application rejects other peers, forwarded headers, mismatched hosts and origins, and insecure remote requests. Banking, MCP, whole-workspace backup and local operations remain local-only.

## Renewal and recovery

Before expiry or after changing the host address, stop the app and provision a new configuration. Verify and install the new public CA on each device, then start with the new configuration. Remove the old CA from every device once no longer needed. Each provisioning creates a new CA and certificate without overwriting existing files.

If a key is lost, the certificate expires, or trust fails, stop the app. Start without `-HomeDeviceConfig` to regain loopback access. Verify the interface and system clocks, provision a new configuration and re-establish trust. Never accept a browser certificate warning. Remove obsolete trusted CAs and securely retire their protected key directories after confirming they are no longer in use.

## Verification

On each supported Windows and Android browser, verify the certificate fingerprint and successful sign-in, disconnect/reconnect, expiry or wrong-certificate rejection, logout, role withdrawal and background/lock behaviour. Test using synthetic records. Check that the normal loopback launch still works without the opt-in. Actual hardware verification is required before treating the device journey as verified. Automated TLS and browser tests cannot establish device trust or firewall configuration.
