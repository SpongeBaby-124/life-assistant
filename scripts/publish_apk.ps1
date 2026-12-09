<#
.SYNOPSIS
    Life Assistant Android 客户端一键打包并发布至自建服务器（支持应用内一键更新）。

.DESCRIPTION
    1. 从根目录 .env.publish（gitignored）或环境变量读取服务器地址，严禁硬编码服务器 IP；
    2. 可选自动递增版本号（-BumpVersion）；
    3. 构建开启 R8 压缩与固定签名的 Release APK（约 5 MB，免卸载无缝覆盖）；
    4. 计算 APK 的 SHA-256 与文件大小，生成 latest.json；
    5. 通过 SSH 原子上传 APK 与 latest.json 至服务端 releases 目录，仅保留最新 2 个历史包。

.EXAMPLE
    .\scripts\publish_apk.ps1 -Notes "1. 修复外卖事件秒级唤醒`n2. 新增应用内一键更新"
    .\scripts\publish_apk.ps1 -BumpVersion -VersionName "1.3" -Notes "优化配对体验"
#>
param(
    [string]$Notes = "常规优化与问题修复",
    [switch]$Force,
    [switch]$BumpVersion,
    [string]$VersionName = "",
    [switch]$SkipBuild,
    [string]$ServerHost = "",
    [string]$RemoteReleasesDir = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$ScriptsDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectRoot = Split-Path -Parent $ScriptsDir
$EnvFile = Join-Path $ProjectRoot ".env.publish"

# 从 .env.publish 加载私有发布目标（若存在）
if (Test-Path $EnvFile) {
    Get-Content -Encoding UTF8 $EnvFile | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
            $kv = $line.Split("=", 2)
            $k = $kv[0].Trim()
            $v = $kv[1].Trim().Trim('"').Trim("'")
            if (-not [Environment]::GetEnvironmentVariable($k)) {
                [Environment]::SetEnvironmentVariable($k, $v)
            }
        }
    }
}

if ([string]::IsNullOrWhiteSpace($ServerHost)) {
    $ServerHost = $env:LA_PUBLISH_HOST
}
if ([string]::IsNullOrWhiteSpace($RemoteReleasesDir)) {
    $RemoteReleasesDir = if ($env:LA_PUBLISH_RELEASES_DIR) { $env:LA_PUBLISH_RELEASES_DIR } else { "/data/life-assistant/releases" }
}
if ([string]::IsNullOrWhiteSpace($ServerHost)) {
    throw "未指定发布目标服务器。请复制 .env.publish.example 为 .env.publish 并填写 LA_PUBLISH_HOST，或通过 -ServerHost 传入。"
}

$AndroidDir = Join-Path $ProjectRoot "android-collector"
$GradleFile = Join-Path $AndroidDir "app\build.gradle.kts"
$ReleaseApk = Join-Path $AndroidDir "app\build\outputs\apk\release\app-release.apk"

if (-not (Test-Path $GradleFile)) {
    throw "未找到 Android 构建配置：$GradleFile"
}

$gradleText = Get-Content -Raw -Encoding UTF8 $GradleFile
$codeMatch = [regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)')
$nameMatch = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"')
if (-not $codeMatch.Success -or -not $nameMatch.Success) {
    throw "无法从 build.gradle.kts 解析 versionCode 或 versionName"
}

$curCode = [int]$codeMatch.Groups[1].Value
$curName = $nameMatch.Groups[1].Value

if ($BumpVersion) {
    $newCode = $curCode + 100
    if ([string]::IsNullOrWhiteSpace($VersionName)) {
        $parts = $curName.Split('.')
        if ($parts.Length -ge 2 -and ($parts[-1] -match '^\d+$')) {
            $parts[-1] = ([int]$parts[-1] + 1).ToString()
            $newName = $parts -join '.'
        } else {
            $newName = "$curName.1"
        }
    } else {
        $newName = $VersionName.Trim()
    }
    $gradleText = [regex]::Replace($gradleText, 'versionCode\s*=\s*\d+', "versionCode = $newCode", 1)
    $gradleText = [regex]::Replace($gradleText, 'versionName\s*=\s*"[^"]+"', "versionName = `"$newName`"", 1)
    [System.IO.File]::WriteAllText($GradleFile, $gradleText, [System.Text.UTF8Encoding]::new($false))
    Write-Host "[版本递增] $curName ($curCode) -> $newName ($newCode)" -ForegroundColor Cyan
    $curCode = $newCode
    $curName = $newName
}

Write-Host "[准备发布] Life Assistant v$curName (versionCode=$curCode)" -ForegroundColor Green

if (-not $SkipBuild) {
    Write-Host "[步骤 1/3] 正在执行 Gradle :app:assembleRelease..." -ForegroundColor Cyan
    Push-Location $AndroidDir
    try {
        & .\gradlew.bat :app:assembleRelease --console=plain
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle Release 构建失败（退出码 $LASTEXITCODE）"
        }
    } finally {
        Pop-Location
    }
}

if (-not (Test-Path $ReleaseApk)) {
    throw "未找到已签名的 Release APK：$ReleaseApk（请检查签名配置 android-collector/keystore.properties）"
}

$apkItem = Get-Item $ReleaseApk
$sizeBytes = [int64]$apkItem.Length
$sizeMb = [Math]::Round($sizeBytes / 1MB, 2)
$sha256 = (Get-FileHash -Algorithm SHA256 -Path $ReleaseApk).Hash.ToLowerInvariant()
$apkFileName = "life-assistant-v$curName-$curCode.apk"
$publishedAt = (Get-Date).ToString("yyyy-MM-ddTHH:mm:sszzz")

$manifestObj = [ordered]@{
    version_code       = $curCode
    version_name       = $curName
    filename           = $apkFileName
    size_bytes         = $sizeBytes
    sha256             = $sha256
    changelog          = $Notes.Trim()
    published_at       = $publishedAt
    force              = [bool]$Force
    min_supported_code = 0
}
$manifestJson = $manifestObj | ConvertTo-Json -Depth 4
$tmpManifest = Join-Path $env:TEMP "life-assistant-latest-$curCode.json"
[System.IO.File]::WriteAllText($tmpManifest, $manifestJson, [System.Text.UTF8Encoding]::new($false))

Write-Host "[步骤 2/3] 构建产物就绪：$apkFileName ($sizeMb MB, SHA256=$($sha256.Substring(0,12))...)" -ForegroundColor Cyan

Write-Host "[步骤 3/3] 正在上传至 $ServerHost`:$RemoteReleasesDir ..." -ForegroundColor Cyan
ssh -o BatchMode=yes -o ConnectTimeout=15 $ServerHost "mkdir -p '$RemoteReleasesDir' && chmod 755 '$RemoteReleasesDir'"
if ($LASTEXITCODE -ne 0) { throw "无法创建远端发布目录" }

scp -o BatchMode=yes -o ConnectTimeout=15 "$ReleaseApk" "${ServerHost}:${RemoteReleasesDir}/${apkFileName}.tmp"
if ($LASTEXITCODE -ne 0) { throw "上传 APK 失败" }

scp -o BatchMode=yes -o ConnectTimeout=15 "$tmpManifest" "${ServerHost}:${RemoteReleasesDir}/latest.json.tmp"
if ($LASTEXITCODE -ne 0) { throw "上传 latest.json 失败" }

$finalizeScript = @"
set -euo pipefail
cd '$RemoteReleasesDir'
mv -f '${apkFileName}.tmp' '${apkFileName}'
chmod 644 '${apkFileName}'
mv -f 'latest.json.tmp' 'latest.json'
chmod 644 'latest.json'
ls -t life-assistant-*.apk 2>/dev/null | tail -n +3 | xargs -r rm -f
ls -lh '$RemoteReleasesDir'
"@
$b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($finalizeScript))
ssh -o BatchMode=yes -o ConnectTimeout=15 $ServerHost "echo $b64 | base64 -d | bash"
if ($LASTEXITCODE -ne 0) { throw "远端原子发布失败" }

Remove-Item -Force -ErrorAction SilentlyContinue $tmpManifest
Write-Host "[发布成功] v$curName ($curCode, $sizeMb MB) 已上线，手机端打开 App 即可一键更新！" -ForegroundColor Green
