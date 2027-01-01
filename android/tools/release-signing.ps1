# The release identity lives outside the repository. On Windows the password is
# encrypted for the current user using DPAPI. Never print it or pass it on argv.
function Invoke-AjaReleaseSigning {
    param([scriptblock]$Action, [string]$Keytool, [switch]$Initialize)
    $dir = Join-Path $env:LOCALAPPDATA 'AJA/signing'
    $keystore = Join-Path $dir 'aja-release.p12'
    $secret = Join-Path $dir 'aja-release.dpapi'
    if ($env:AJA_RELEASE_PASS) { throw "AJA_RELEASE_PASS already exists in this process" }
    try {
        if ($Initialize) {
            if ((Test-Path $keystore) -or (Test-Path $secret)) { throw "A release identity already exists" }
            New-Item -ItemType Directory -Path $dir -Force | Out-Null
            $random = [Security.Cryptography.RandomNumberGenerator]::Create()
            $bytes = New-Object byte[] 36
            try { $random.GetBytes($bytes) } finally { $random.Dispose() }
            $env:AJA_RELEASE_PASS = [Convert]::ToBase64String($bytes)
            ConvertTo-SecureString $env:AJA_RELEASE_PASS -AsPlainText -Force | ConvertFrom-SecureString |
                Set-Content -LiteralPath $secret -Encoding ascii
            & $Keytool -genkeypair -keystore $keystore -storetype PKCS12 -alias aja-release -storepass:env AJA_RELEASE_PASS -keyalg RSA -keysize 3072 -validity 15000 -dname "CN=AJA Android Release,O=AJA" -noprompt
            if ($LASTEXITCODE) { throw 'Failed to create the signing key' }
        } else {
            if (!(Test-Path $keystore) -or !(Test-Path $secret)) { throw 'Missing release identity. Restore the original key for updates.' }
            $secure = Get-Content -LiteralPath $secret | ConvertTo-SecureString
            $env:AJA_RELEASE_PASS = [Net.NetworkCredential]::new('', $secure).Password
        }
        & $Action $keystore
    } finally {
        Remove-Item -LiteralPath Env:AJA_RELEASE_PASS -ErrorAction SilentlyContinue
    }
}
