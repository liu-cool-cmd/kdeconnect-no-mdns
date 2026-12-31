param(
    [string]$SdkDir = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }),
    [string]$Version = "1.0.0"
)

$ErrorActionPreference = "Stop"
$Root = $PSScriptRoot
$BuildDir = Join-Path $Root "build"

$BuildToolsDir = Get-ChildItem (Join-Path $SdkDir "build-tools") -Directory | Sort-Object Name -Descending | Select-Object -First 1
$PlatformDir = Get-ChildItem (Join-Path $SdkDir "platforms") -Directory | Where-Object { Test-Path (Join-Path $_.FullName "android.jar") } | Sort-Object Name -Descending | Select-Object -First 1
if (-not $BuildToolsDir -or -not $PlatformDir) {
    throw "Android SDK build-tools or platform android.jar not found under $SdkDir"
}

$Aapt2 = Join-Path $BuildToolsDir.FullName "aapt2.exe"
$D8 = Join-Path $BuildToolsDir.FullName "d8.bat"
$ZipAlign = Join-Path $BuildToolsDir.FullName "zipalign.exe"
$ApkSigner = Join-Path $BuildToolsDir.FullName "apksigner.bat"
$AndroidJar = Join-Path $PlatformDir.FullName "android.jar"

$Javac = (Get-Command javac -ErrorAction SilentlyContinue).Source
$Keytool = (Get-Command keytool -ErrorAction SilentlyContinue).Source
if (-not $Javac) {
    $JbrBin = "C:\Program Files\Android\Android Studio\jbr\bin"
    $Javac = Join-Path $JbrBin "javac.exe"
    $Keytool = Join-Path $JbrBin "keytool.exe"
}

Write-Host "Using SDK: $($BuildToolsDir.Name), $($PlatformDir.Name)"
Write-Host "Using javac: $Javac"

$StubClasses = Join-Path $BuildDir "stubs-classes"
$AppClasses = Join-Path $BuildDir "app-classes"
$GenDir = Join-Path $BuildDir "gen"
$DexDir = Join-Path $BuildDir "dex"

foreach ($d in @($StubClasses, $AppClasses, $GenDir, $DexDir)) {
    if (Test-Path $d) { Remove-Item -Recurse -Force $d }
    New-Item -ItemType Directory -Force $d | Out-Null
}

# 1. Compile resources and link base APK (includes assets/xposed_init)
$ResZip = Join-Path $BuildDir "res.zip"
$UnsignedApk = Join-Path $BuildDir "unsigned.apk"
& $Aapt2 compile --dir (Join-Path $Root "src\main\res") -o $ResZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& $Aapt2 link `
    -I $AndroidJar `
    --manifest (Join-Path $Root "src\main\AndroidManifest.xml") `
    -A (Join-Path $Root "src\main\assets") `
    --java $GenDir `
    -o $UnsignedApk `
    $ResZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# 2. Compile Xposed API stubs (compile-only, NOT included in DEX)
$StubSources = @(Get-ChildItem (Join-Path $Root "stubs") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
& $Javac --release 11 -d $StubClasses $StubSources
if ($LASTEXITCODE -ne 0) { throw "javac stubs failed" }

# 3. Compile module hook sources
$AppSources = @(Get-ChildItem (Join-Path $Root "src\main\java") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
$Cp = "$AndroidJar;$StubClasses"
& $Javac --release 11 -classpath $Cp -d $AppClasses $AppSources
if ($LASTEXITCODE -ne 0) { throw "javac app failed" }

# 4. Dex only module classes (never Xposed stubs)
$ClassFiles = @(Get-ChildItem $AppClasses -Recurse -Filter "*.class" | ForEach-Object { $_.FullName })
& $D8 --release --min-api 23 --lib $AndroidJar --classpath $StubClasses --output $DexDir $ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# 5. Pack classes.dex into unsigned.apk
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$Zip = [System.IO.Compression.ZipFile]::Open($UnsignedApk, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $Existing = $Zip.GetEntry("classes.dex")
    if ($Existing) { $Existing.Delete() }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($Zip, (Join-Path $DexDir "classes.dex"), "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $Zip.Dispose()
}

# 6. Align APK
$AlignedApk = Join-Path $BuildDir "aligned.apk"
& $ZipAlign -f -p 4 $UnsignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# 7. Sign APK (reuse local keystore or generate one outside git)
$Keystore = if ($env:KEYSTORE_PATH) { $env:KEYSTORE_PATH } else { Join-Path $BuildDir "release-local.keystore" }
$KsPass = if ($env:KEYSTORE_PASS) { $env:KEYSTORE_PASS } else { "kdeconnectnomdns" }
$KeyAlias = if ($env:KEY_ALIAS) { $env:KEY_ALIAS } else { "kdeconnectnomdns" }
$KeyPass = if ($env:KEY_PASS) { $env:KEY_PASS } else { $KsPass }

if (-not (Test-Path $Keystore)) {
    & $Keytool -genkeypair -v `
        -keystore $Keystore `
        -storetype PKCS12 `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -alias $KeyAlias `
        -storepass $KsPass -keypass $KeyPass `
        -dname "CN=KDE Connect No-mDNS, O=liu-cool-cmd, C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

$OutApk = Join-Path $BuildDir "kdeconnect-no-mdns-v$Version.apk"
& $ApkSigner sign `
    --ks $Keystore `
    --ks-pass "pass:$KsPass" `
    --ks-key-alias $KeyAlias `
    --key-pass "pass:$KeyPass" `
    --v1-signing-enabled true `
    --v2-signing-enabled true `
    --v3-signing-enabled true `
    --out $OutApk `
    $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& $ApkSigner verify --print-certs $OutApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$Hash = (Get-FileHash -Algorithm SHA256 $OutApk).Hash.ToLowerInvariant()
$ShaLine = "$Hash  kdeconnect-no-mdns-v$Version.apk"
Set-Content -Path (Join-Path $BuildDir "kdeconnect-no-mdns-v$Version.sha256") -Value $ShaLine -NoNewline -Encoding Ascii
Write-Host "Built: $OutApk ($((Get-Item $OutApk).Length) bytes)"
Write-Host "SHA-256: $ShaLine"
