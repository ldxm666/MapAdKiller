param(
    [switch]$BuildOnly,
    [switch]$OrderOnly,
    [switch]$CardsOnly,
    [string]$AndroidSdk,
    [string]$Adb,
    [string]$Serial
)
$ErrorActionPreference = 'Stop'
if ($OrderOnly -and $CardsOnly) { throw 'Choose either -OrderOnly or -CardsOnly' }
$repo = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$candidates = if ($AndroidSdk) { $AndroidSdk } else {
    @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME, 'C:\AndroidSDK', "$env:LOCALAPPDATA\Android\Sdk")
}
$sdk = $candidates | Where-Object {
    $_ -and (Test-Path -LiteralPath "$_\build-tools\35.0.0\d8.bat") -and
        (Test-Path -LiteralPath "$_\platforms\android-34\android.jar")
} | Select-Object -First 1
if (-not $sdk) { throw 'Pass -AndroidSdk with build-tools 35.0.0 and platform android-34' }
$bt = Join-Path $sdk 'build-tools\35.0.0'
$android = Join-Path $sdk 'platforms\android-34\android.jar'
$jdk = 'D:\JDK\bin'
$taskBuild = Join-Path $env:TEMP 'nk-ui-regression'
New-Item -ItemType Directory -Force -Path "$taskBuild\classes","$taskBuild\dex" | Out-Null
& "$jdk\javac.exe" -encoding UTF-8 --release 8 -cp $android -d "$taskBuild\classes" (Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.java' | ForEach-Object FullName)
if ($LASTEXITCODE) { throw 'UI test compile failed' }
& "$jdk\jar.exe" -cf "$taskBuild\tests.jar" -C "$taskBuild\classes" .
if ($LASTEXITCODE) { throw 'UI test jar failed' }
& "$bt\d8.bat" --min-api 26 --lib $android --output "$taskBuild\dex" "$taskBuild\tests.jar"
if ($LASTEXITCODE) { throw 'UI test dex failed' }
& "$bt\aapt2.exe" link -I $android --manifest "$PSScriptRoot\AndroidManifest.xml" -o "$taskBuild\unsigned.apk"
if ($LASTEXITCODE) { throw 'UI test manifest failed' }
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$taskBuild\unsigned.apk",[System.IO.Compression.ZipArchiveMode]::Update)
try { [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,"$taskBuild\dex\classes.dex",'classes.dex') | Out-Null } finally { $zip.Dispose() }
& "$bt\zipalign.exe" -f -P 16 4 "$taskBuild\unsigned.apk" "$taskBuild\aligned.apk"
if (-not $env:NAVKIT_MOD_KS_PASS) {
    $envFile = Join-Path $repo ".keys\local.env"
    if (Test-Path $envFile) {
        foreach ($line in [System.IO.File]::ReadAllLines($envFile)) {
            if ($line -match '^NAVKIT_MOD_KS_PASS=(.+)$') { $env:NAVKIT_MOD_KS_PASS = $Matches[1] }
        }
    }
}
if (-not $env:NAVKIT_MOD_KS_PASS) { throw 'NAVKIT_MOD_KS_PASS not set' }
& "$bt\apksigner.bat" sign --ks "$repo\.keys\module-release.jks" --ks-pass env:NAVKIT_MOD_KS_PASS --key-pass env:NAVKIT_MOD_KS_PASS --out "$taskBuild\ui-tests.apk" "$taskBuild\aligned.apk"
if ($LASTEXITCODE) { throw 'UI test signing failed' }
if ($BuildOnly) { Write-Output "Built $taskBuild\ui-tests.apk"; exit 0 }
if (-not $Adb) {
    $Adb = if (Test-Path -LiteralPath "$sdk\platform-tools\adb.exe") { "$sdk\platform-tools\adb.exe" }
           elseif (Test-Path -LiteralPath 'D:\Tools\platform-tools\adb.exe') { 'D:\Tools\platform-tools\adb.exe' }
           else { (Get-Command adb.exe -CommandType Application -ErrorAction Stop).Source }
}
$adbArgs = @()
if ($Serial) { $adbArgs = @('-s', $Serial) }
function Invoke-UiAdb([string[]]$CommandArgs) {
    $output = & $Adb @adbArgs @CommandArgs
    if ($LASTEXITCODE) { throw "ADB failed ($LASTEXITCODE): $output" }
    return ($output -join [Environment]::NewLine)
}
Invoke-UiAdb @('push', "$taskBuild\ui-tests.apk", '/data/local/tmp/nk-ui-tests.apk')
$size = (Get-Item "$taskBuild\ui-tests.apk").Length
$created = Invoke-UiAdb @('shell', "su -c 'cmd package install-create -r -t -g -S $size'")
if ($created -notmatch '\[(\d+)\]') { throw "Test install failed: $created" }
$session = $Matches[1]
$written = Invoke-UiAdb @('shell', "su -c 'cmd package install-write -S $size $session base.apk /data/local/tmp/nk-ui-tests.apk'")
if ($written -notmatch 'Success') { throw "Test install-write failed: $written" }
$committed = Invoke-UiAdb @('shell', "su -c 'cmd package install-commit $session'")
if ($committed -notmatch 'Success') { throw "Test install-commit failed: $committed" }
$runner = if ($CardsOnly) { 'CardSwitchUiRegression' } elseif ($OrderOnly) { 'OrderUiRegression' } else { 'UiRegression' }
$instrument = $adbArgs + @('shell','am','instrument','-w',"org.navkit.core.tests/org.navkit.core.tests.$runner")
$run = Start-Process -FilePath $Adb -ArgumentList $instrument -WindowStyle Hidden -PassThru -RedirectStandardOutput "$taskBuild\run.txt" -RedirectStandardError "$taskBuild\run.err"
# MIUI can defer an instrumentation-owned background launch; a shell launch grants
# the activity a visible foreground start without changing any device policy.
Start-Sleep -Milliseconds 1500
if (-not $run.HasExited) {
    Invoke-UiAdb @('shell','am','start','--activity-single-top','--activity-reorder-to-front','-n','org.navkit.geoassist/org.navkit.core.MainActivity') | Out-Null
}
if (-not $run.WaitForExit(90000)) { $run.Kill(); throw 'UI regression timed out' }
$run.WaitForExit()
$result = [string](Get-Content "$taskBuild\run.txt" -Raw -Encoding UTF8)
Write-Output $result
if ($run.ExitCode -or $result -notmatch 'OK checks=[1-9]\d*' -or $result -match 'FAIL |INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED') {
    throw "UI regression failed ($runner): $(Get-Content "$taskBuild\run.err" -Raw -Encoding UTF8)"
}
