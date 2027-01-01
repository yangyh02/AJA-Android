param(
    [switch]$Release,
    [string]$JdkHome = $env:JAVA_HOME,
    [ValidateSet("scenes","full","tasks")][string]$Kind = "scenes"
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$runtime = Join-Path $root 'build/mobile-runtime'
$out = Join-Path $root 'build/android-out'
if (-not $JdkHome) { $JdkHome = Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe).Source) }
$sign = Join-Path $JdkHome 'bin/jarsigner.exe'
$key = Join-Path $out 'debug.keystore'
if (!$Release -and !(Test-Path -LiteralPath $key)) { throw 'First build the test APK to create its local signing identity.' }
$src = if ($Kind -eq 'scenes') { Join-Path $runtime 'scenes.zip' } else { Join-Path $runtime 'assets/baseline.zip' }
$dst = Join-Path $out "$Kind.ajares"
if ($Kind -eq 'tasks') {
    $src = Join-Path $runtime 'tasks.zip'
    $dst = Join-Path $out 'tasks.ajatask'
}
if ($Release) {
    . (Join-Path $PSScriptRoot 'release-signing.ps1')
    $dst = Join-Path $out ("release-" + [IO.Path]::GetFileName($dst))
    Invoke-AjaReleaseSigning -Action {
        param($identity)
        & $sign -keystore $identity -storepass:env AJA_RELEASE_PASS -digestalg SHA-256 -sigalg SHA256withRSA -signedjar $dst $src aja-release
        if ($LASTEXITCODE) { throw 'Failed to sign release pack' }
    }
} else {
& $sign -keystore $key -storepass android -digestalg SHA-256 -sigalg SHA256withRSA -signedjar $dst $src androiddebugkey
if ($LASTEXITCODE) {throw 'Could not sign the data pack'}
}
& $sign -verify $dst
if ($LASTEXITCODE) {throw 'Could not verify the data pack'}
Get-FileHash -LiteralPath $dst
