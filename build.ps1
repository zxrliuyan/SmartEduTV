param(
    [string]$Sdk = 'F:\AndroidSdk',
    [string]$Jdk = 'D:\Program Files\Java\jdk-17.0.1'
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$build = Join-Path $root 'build'
$androidJar = Join-Path $Sdk 'platforms\android-33\android.jar'
$buildTools = Join-Path $Sdk 'build-tools\34.0.0'
$aapt2 = Join-Path $buildTools 'aapt2.exe'
$d8 = Join-Path $buildTools 'd8.bat'
$zipalign = Join-Path $buildTools 'zipalign.exe'
$apksigner = Join-Path $buildTools 'apksigner.bat'
$manifest = Join-Path $root 'app\AndroidManifest.xml'
$resDir = Join-Path $root 'app\res'
$srcDir = Join-Path $root 'app\src'
$keystoreDir = Join-Path $root 'keystore'
$keystore = Join-Path $keystoreDir 'smartedutv-debug.jks'
$outApk = Join-Path $root 'SmartEduTV.apk'
$javac = Join-Path $Jdk 'bin\javac.exe'
$jar = Join-Path $Jdk 'bin\jar.exe'
$keytool = Join-Path $Jdk 'bin\keytool.exe'
$java = Join-Path $Jdk 'bin\java.exe'
$env:JAVA_HOME = $Jdk
$env:Path = (Join-Path $Jdk 'bin') + ';' + $env:Path

foreach ($tool in @($androidJar, $aapt2, $d8, $zipalign, $apksigner, $javac, $jar, $keytool, $java)) {
    if (-not (Test-Path -LiteralPath $tool)) { throw "Missing build tool: $tool" }
}

if (Test-Path -LiteralPath $build) { Remove-Item -LiteralPath $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $build, (Join-Path $build 'gen'), (Join-Path $build 'classes'), (Join-Path $build 'dex') | Out-Null

Write-Host '[1/6] Compiling resources...'
$resZip = Join-Path $build 'compiled_res.zip'
& $aapt2 compile --dir $resDir -o $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

Write-Host '[2/6] Linking resources and manifest...'
$resourcesApk = Join-Path $build 'resources.apk'
& $aapt2 link -o $resourcesApk -I $androidJar --manifest $manifest --java (Join-Path $build 'gen') $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

Write-Host '[3/6] Compiling Java...'
$javaFiles = @()
$javaFiles += Get-ChildItem -LiteralPath (Join-Path $root 'app\src') -Recurse -Filter *.java | ForEach-Object FullName
$javaFiles += Get-ChildItem -LiteralPath (Join-Path $build 'gen') -Recurse -Filter *.java | ForEach-Object FullName
& $javac -encoding UTF-8 -source 8 -target 8 -classpath $androidJar -d (Join-Path $build 'classes') $javaFiles
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

Write-Host '[4/6] Building DEX...'
$classFiles = Get-ChildItem -LiteralPath (Join-Path $build 'classes') -Recurse -Filter *.class | ForEach-Object FullName
$dexDir = Join-Path $build 'dex'
& $d8 --release --min-api 21 --lib $androidJar --output $dexDir $classFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host '[5/6] Packaging...'
$unsigned = Join-Path $build 'app-unsigned.apk'
Copy-Item -LiteralPath $resourcesApk -Destination $unsigned -Force
Push-Location $dexDir
try {
    & $jar uf $unsigned classes.dex
    if ($LASTEXITCODE -ne 0) { throw 'jar update failed' }
} finally {
    Pop-Location
}
$aligned = Join-Path $build 'app-aligned.apk'
& $zipalign -f -p 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

Write-Host '[6/6] Signing...'
New-Item -ItemType Directory -Force -Path $keystoreDir | Out-Null
if (-not (Test-Path -LiteralPath $keystore)) {
    & $keytool -genkeypair -keystore $keystore -storepass android -keypass android `
        -alias smartedutv -keyalg RSA -keysize 2048 -validity 10000 `
        -dname 'CN=SmartEduTV Debug, OU=Local, O=Local, L=Local, ST=Local, C=CN'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
}
& $apksigner sign --ks $keystore --ks-key-alias smartedutv `
    --ks-pass pass:android --key-pass pass:android `
    --v1-signing-enabled true --v2-signing-enabled true --out $outApk $aligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }

Get-Item -LiteralPath $outApk | Select-Object FullName, Length, LastWriteTime
Get-FileHash -LiteralPath $outApk -Algorithm SHA256 | Format-List
