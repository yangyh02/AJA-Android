# Local debug or release build. Never mix signing identities.
[CmdletBinding()]
param(
    [string]$SdkRoot,
    [switch]$Release,
    [switch]$InitializeReleaseKey,
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$AssetsDir,
    [string]$NdkRoot = $env:ANDROID_NDK_HOME,
    [string]$BuildTools = '36.0.0',
    [int]$CompileSdk = 36
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Invoke-AndroidTool([string]$Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Executable exited with code $LASTEXITCODE"
    }
}

function Resolve-AndroidInput([string]$Directory, [string]$Name) {
    $path = Join-Path $Directory $Name
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Missing file: $path"
    }
    return (Get-Item -LiteralPath $path).FullName
}

$root = Split-Path -Parent $PSScriptRoot
$main = Join-Path $PSScriptRoot 'app/src/main'
$build = Join-Path $root 'build'
if (-not $SdkRoot) {
    $localSdk = Join-Path $build 'android-sdk'
    $SdkRoot = @($localSdk, $env:ANDROID_HOME, $env:ANDROID_SDK_ROOT,
        (Join-Path $env:LOCALAPPDATA 'Android/Sdk')) |
        Where-Object { $_ -and (Test-Path -LiteralPath (Join-Path $_ "platforms/android-$CompileSdk/android.jar")) } |
        Select-Object -First 1
    if (-not $SdkRoot) { throw "Install Android SDK Platform $CompileSdk and Build Tools $BuildTools, then specify -SdkRoot." }
}
if (-not $JdkHome) {
    $JdkHome = Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe).Source)
}
if (-not $AssetsDir) { $AssetsDir = Join-Path $build 'android-assets' }

$platform = Resolve-AndroidInput $SdkRoot "platforms/android-$CompileSdk/android.jar"
$tools = Join-Path $SdkRoot "build-tools/$BuildTools"
$aapt = Resolve-AndroidInput $tools 'aapt2.exe'
$align = Resolve-AndroidInput $tools 'zipalign.exe'
$d8 = Resolve-AndroidInput $tools 'lib/d8.jar'
$signer = Resolve-AndroidInput $tools 'lib/apksigner.jar'
$stubs = Resolve-AndroidInput $tools 'core-lambda-stubs.jar'
$java = Resolve-AndroidInput $JdkHome 'bin/java.exe'
$javac = Resolve-AndroidInput $JdkHome 'bin/javac.exe'
$jar = Resolve-AndroidInput $JdkHome 'bin/jar.exe'
$keytool = Resolve-AndroidInput $JdkHome 'bin/keytool.exe'
$manifest = Resolve-AndroidInput $main 'AndroidManifest.xml'
$runtime = Join-Path $build 'mobile-runtime'
$ort = Resolve-AndroidInput $runtime 'ort.jar'
$pythonJar = Resolve-AndroidInput $runtime 'chaquopy.jar'
$shizuku = @('api-13.1.5','provider-13.1.5','shared-13.1.5','aidl-13.1.5','annotation-1.3.0') | ForEach-Object {
    Resolve-AndroidInput (Join-Path $build 'shizuku') "$_.jar"
}
$engine = Resolve-AndroidInput $runtime 'assets/engine.zip'
if ($NdkRoot) {
    $cc = Resolve-AndroidInput $NdkRoot 'toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe'
    $source = Resolve-AndroidInput $main 'cpp/frame.c'
    foreach ($abi in @('arm64-v8a','x86_64')) {
        $arch = if ($abi -eq 'arm64-v8a') { 'aarch64' } else { 'x86_64' }
        $dll = Join-Path $runtime "lib/$abi/libajaframe.so"
        Invoke-AndroidTool $cc @("--target=$arch-linux-android26", '-shared', '-fPIC', '-O2',
            '-Wl,-z,max-page-size=16384', '-Wl,-z,relro,-z,now', '-Wl,--no-undefined', '-o', $dll, $source, '-landroid')
    }
} elseif (-not (Test-Path (Join-Path $runtime 'lib/arm64-v8a/libajaframe.so'))) {
    Write-Warning 'Without -NdkRoot, external display screenshots rely on Bitmap readback.'
}

# A new directory per build keeps deleted classes and assets out of the APK.
$out = [IO.Directory]::CreateDirectory((Join-Path $build 'android-out')).FullName
$stageName = 'obj-' + [Guid]::NewGuid().ToString('N')
$stage = [IO.Directory]::CreateDirectory((Join-Path $out $stageName)).FullName
$apkName = if ($Release) { 'AJA-release.apk' } else { 'AJA-debug.apk' }
$apk = Join-Path $out $apkName
$dexMode = if ($Release) { '--release' } else { '--debug' }
$key = Join-Path $out 'debug.keystore'
try {
    $assets = [IO.Directory]::CreateDirectory((Join-Path $stage 'assets')).FullName
    $generated = [IO.Directory]::CreateDirectory((Join-Path $stage 'generated')).FullName
    $classes = [IO.Directory]::CreateDirectory((Join-Path $stage 'classes')).FullName
    $dex = [IO.Directory]::CreateDirectory((Join-Path $stage 'dex')).FullName
    $res = Join-Path $main 'res'
    $compiled = Join-Path $stage 'compiled.zip'
    $unsigned = Join-Path $stage 'resources.apk'
    $aligned = Join-Path $stage 'aligned.apk'
    $signed = Join-Path $stage 'signed.apk'
    $classJar = Join-Path $stage 'classes.jar'
    $bundledAssets = Join-Path $main 'assets'
    if (Test-Path -LiteralPath $bundledAssets -PathType Container) {
        Get-ChildItem -LiteralPath $bundledAssets | Copy-Item -Destination $assets -Recurse
    }
    # Only public, generated recognition data. Never include source captures.
    foreach ($name in @('scenes.bin', 'navigation.json')) {
        $source = Resolve-AndroidInput $AssetsDir $name
        if ((Get-Item -LiteralPath $source).Length -eq 0) { throw "Empty asset: $name" }
        Copy-Item -LiteralPath $source -Destination $assets -Force
    }

    $linkArgs = @('link', '--manifest', $manifest, '-I', $platform, '-0', 'imy', '-0', 'zip',
        '-A', $assets, '--java', $generated, '-o', $unsigned)
    if ((Test-Path -LiteralPath $res) -and (Get-ChildItem -LiteralPath $res -Recurse -File)) {
        Invoke-AndroidTool $aapt @('compile', '--dir', $res, '-o', $compiled)
        $linkArgs += $compiled
    }
    Invoke-AndroidTool $aapt $linkArgs

    $sourceFiles = @(Get-ChildItem -LiteralPath @((Join-Path $main 'java'), $generated) -Recurse -Filter '*.java' -File |
        Sort-Object FullName | Select-Object -ExpandProperty FullName)
    $compileArgs = @('-encoding', 'UTF-8', '-source', '8', '-target', '8',
        '-bootclasspath', "$platform;$stubs", '-cp', "$ort;$pythonJar;$($shizuku -join ';')", '-g:source,lines', '-d', $classes)
    Invoke-AndroidTool $javac ($compileArgs + $sourceFiles)
    Invoke-AndroidTool $jar @('cfM', $classJar, '-C', $classes, '.')
    Invoke-AndroidTool $java (@('-cp', $d8, 'com.android.tools.r8.D8', $dexMode,
        '--min-api', '26', '--lib', $platform, '--output', $dex, $classJar, $pythonJar, $ort) + $shizuku)

    # Avoid adding the JDK's default META-INF/MANIFEST.MF. Fix DEX timestamps
    # for reproducible builds on the same toolchain with the same debug key.
    $archive = [IO.Compression.ZipFile]::Open($unsigned, [IO.Compression.ZipArchiveMode]::Update)
    try {
        $assetsBase = (Get-Item -LiteralPath (Join-Path $runtime 'assets')).FullName
        foreach ($f in (Get-ChildItem -LiteralPath $assetsBase -File -Recurse)) {
            $path = 'assets/' + $f.FullName.Substring($assetsBase.Length + 1).Replace('\','/')
            $compression = [IO.Compression.CompressionLevel]::Optimal
            if ($f.Extension -in @('.imy','.zip')) { $compression = [IO.Compression.CompressionLevel]::NoCompression }
            $item = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive,$f.FullName,$path,$compression)
            $item.LastWriteTime = [DateTimeOffset]::new(2000,1,1,0,0,0,[TimeSpan]::Zero)
        }
        foreach ($name in @('AndroidManifest.xml', 'assets/scenes.bin', 'assets/navigation.json', 'assets/engine.zip', 'assets/baseline.zip', 'assets/version.txt', 'assets/task-version.txt', 'assets/chaquopy/build.json', 'assets/heroes.json')) {
            if (-not $archive.GetEntry($name)) { throw "Missing APK entry: $name" }
        }
        foreach ($file in (Get-ChildItem -LiteralPath $dex -Filter 'classes*.dex' -File | Sort-Object Name)) {
            $entry = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $file.FullName, $file.Name)
            $entry.LastWriteTime = [DateTimeOffset]::new(2000,1,1,0,0,0,[TimeSpan]::Zero)
        }
        foreach ($lib in (Get-ChildItem -LiteralPath (Join-Path $runtime 'lib') -Recurse -Filter '*.so' -File)) {
            $name = 'lib/' + $lib.Directory.Name + '/' + $lib.Name
            $entry = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $lib.FullName, $name)
            $entry.LastWriteTime = [DateTimeOffset]::new(2000,1,1,0,0,0,[TimeSpan]::Zero)
        }
        if (-not $archive.GetEntry('classes.dex')) { throw 'D8 generated no classes.dex' }
    } finally { $archive.Dispose() }
    Invoke-AndroidTool $align @('4', $unsigned, $aligned)

    if ($Release) {
        . (Join-Path $PSScriptRoot 'tools/release-signing.ps1')
        Invoke-AjaReleaseSigning -Keytool $keytool -Initialize:$InitializeReleaseKey -Action {
            param($identity)
            Invoke-AndroidTool $java @('-jar', $signer, 'sign', '--ks', $identity, '--ks-key-alias', 'aja-release',
                '--ks-pass', 'env:AJA_RELEASE_PASS', '--v4-signing-enabled', 'false', '--out', $signed, $aligned)
        }
    } else {

    if (-not (Test-Path -LiteralPath $key)) {
        Invoke-AndroidTool $keytool @('-genkeypair', '-keystore', $key, '-storetype', 'PKCS12',
            '-alias', 'androiddebugkey', '-storepass', 'android', '-keypass', 'android',
            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
            '-dname', 'CN=Android Debug,O=Android,C=US', '-noprompt')
    }
    Invoke-AndroidTool $java @('-jar', $signer, 'sign', '--ks', $key, '--ks-key-alias', 'androiddebugkey',
        '--ks-pass', 'pass:android', '--v4-signing-enabled', 'false', '--out', $signed, $aligned)
    }
    Invoke-AndroidTool $java @('-jar', $signer, 'verify', '--verbose', $signed)
    Invoke-AndroidTool $align @('-c', '4', $signed)
    Invoke-AndroidTool $aapt @('dump', 'badging', $signed) |
        Select-String -Pattern '^(package:|(?:min)?sdkVersion:|targetSdkVersion:|launchable-activity:|uses-permission:)'
    Copy-Item -LiteralPath $signed -Destination $apk -Force
    $hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
    [IO.File]::WriteAllText("$apk.sha256", "$hash  $apkName`n", [Text.Encoding]::ASCII)
    Write-Output $apk
    Write-Output "SHA256 $hash"
} finally {
    # Remove only the exact, freshly created staging directory.
    $folder = Get-Item -LiteralPath $stage
    if ($folder.Parent.FullName -eq $out -and $folder.Name -eq $stageName -and
        -not ($folder.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        Remove-Item -LiteralPath $folder.FullName -Recurse -Force
    }
}
