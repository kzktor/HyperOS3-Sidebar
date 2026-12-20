$ErrorActionPreference = 'Continue'
$root = $PSScriptRoot
$sdk = 'D:\Android\Sdk'
$androidJar = Join-Path $sdk 'platforms\android-37.0\android.jar'
$buildTools = Join-Path $sdk 'build-tools\37.0.0'
$jdk = 'C:\Program Files\Java\jdk-21.0.12'
$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;$env:Path"

$lib = Join-Path $root 'libs\libxposed-api-101.jar'
New-Item -ItemType Directory -Force -Path (Split-Path $lib) | Out-Null
if (-not (Test-Path $lib)) {
    $aar = 'C:\Users\hyw\.gradle\caches\modules-2\files-2.1\io.github.libxposed\api\101.0.1\39297ae498149ca45ee6ed12f7b6129172939a8e\api-101.0.1.aar'
    $tmp = Join-Path $root 'build\api-aar'
    & 'C:\Users\hyw\scoop\shims\7z.exe' x -y "-o$tmp" $aar *> $null
    Copy-Item (Join-Path $tmp 'classes.jar') $lib -Force
}

$build = Join-Path $root 'build'
$classes = Join-Path $build 'classes'
$dexDir = Join-Path $build 'dex'
$apkDir = Join-Path $build 'apk'
Remove-Item $classes, $dexDir, $apkDir -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $classes, $dexDir, $apkDir | Out-Null

$sources = Get-ChildItem (Join-Path $root 'src') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
& (Join-Path $jdk 'bin\javac.exe') --release 17 -encoding UTF-8 -cp "$androidJar;$lib" -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw "javac failed: $LASTEXITCODE" }

$classFiles = Get-ChildItem $classes -Recurse -Filter '*.class' | ForEach-Object { $_.FullName }
& (Join-Path $buildTools 'd8.bat') --release --min-api 35 --lib $androidJar --classpath $lib --output $dexDir @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed: $LASTEXITCODE" }

$resZip = Join-Path $build 'compiled-res.zip'
Remove-Item $resZip -Force -ErrorAction SilentlyContinue
& (Join-Path $buildTools 'aapt2.exe') compile --dir (Join-Path $root 'res') -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed: $LASTEXITCODE" }

$baseApk = Join-Path $apkDir 'base.apk'
& (Join-Path $buildTools 'aapt2.exe') link -o $baseApk --manifest (Join-Path $root 'AndroidManifest.xml') -I $androidJar --min-sdk-version 35 --target-sdk-version 36 --version-code 1 --version-name '0.1' $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed: $LASTEXITCODE" }

$merged = Join-Path $apkDir 'merged.apk'
@'
import sys, zipfile, os
base, dex, meta, out = sys.argv[1:5]
with zipfile.ZipFile(base, 'r') as zin, zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        if item.filename == 'classes.dex' or item.filename.startswith('META-INF/xposed/'):
            continue
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, 'classes.dex')
    for name in sorted(os.listdir(meta)):
        p = os.path.join(meta, name)
        if os.path.isfile(p):
            zout.write(p, 'META-INF/xposed/' + name)
'@ | Set-Content -Encoding utf8 (Join-Path $root 'merge_apk.py')
& python (Join-Path $root 'merge_apk.py') $baseApk (Join-Path $dexDir 'classes.dex') (Join-Path $root 'META-INF\xposed') $merged
if ($LASTEXITCODE -ne 0) { throw "merge failed: $LASTEXITCODE" }

$aligned = Join-Path $apkDir 'aligned.apk'
& (Join-Path $buildTools 'zipalign.exe') -p -f 4 $merged $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed: $LASTEXITCODE" }

$ks = Join-Path $root 'keystore.jks'
if (-not (Test-Path $ks)) {
    & (Join-Path $jdk 'bin\keytool.exe') -genkeypair -keystore $ks -storepass android -keypass android -alias os4sidebar -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=YG, OU=Local, O=Local, L=Local, ST=Local, C=CN' 2>$null | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "keytool failed: $LASTEXITCODE" }
}

$final = Join-Path $build 'os4-sidebar-gesture.apk'
& (Join-Path $buildTools 'apksigner.bat') sign --ks $ks --ks-pass pass:android --key-pass pass:android --out $final $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner failed: $LASTEXITCODE" }

& (Join-Path $buildTools 'apksigner.bat') verify --verbose $final
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed: $LASTEXITCODE" }
Write-Output "BUILT: $final"
