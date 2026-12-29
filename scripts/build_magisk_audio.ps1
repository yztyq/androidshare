# 把编译出来的 home-debug.apk 塞进 Magisk 模块，打成可直接刷的 zip。
#
#   pwsh -File scripts\build_magisk_audio.ps1
#
# 产物：build\magisk\androidshare-audio.zip
# 模块做的事：把 APK 放到 /system/priv-app，并放行通话音频采集的三个 signature 权限。

$ErrorActionPreference = 'Stop'

$root = Resolve-Path (Join-Path $PSScriptRoot '..')
$apk = Join-Path $root 'app\home\build\outputs\apk\debug\home-debug.apk'
if (-not (Test-Path $apk)) {
    throw "先编译 APK：$apk 不存在"
}

$module = Join-Path $root 'magisk\androidshare-audio'
$privApp = Join-Path $module 'system\priv-app\AndroidShare'
New-Item -ItemType Directory -Force -Path $privApp | Out-Null
Copy-Item $apk (Join-Path $privApp 'AndroidShare.apk') -Force

$outDir = Join-Path $root 'build\magisk'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$zip = Join-Path $outDir 'androidshare-audio.zip'
if (Test-Path $zip) { Remove-Item $zip -Force }

# 模块 zip 里不能有顶层目录，Magisk 期望 module.prop 直接在根部
Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::CreateFromDirectory($module, $zip, 'Optimal', $false)

$size = [math]::Round((Get-Item $zip).Length / 1MB, 2)
Write-Output "模块已生成：$zip （$size MB）"
