# 把当前构建出来的 APK 塞进「平板特权」Magisk 模块并打包。
#
# 与红魔那个音频模块的区别：那边要的是 CAPTURE_AUDIO_OUTPUT（通话音频采集），
# 这边要的是 MODIFY_PHONE_STATE（注册"可选 SIM"电话账号）。两边都用 priv-app
# 这一种办法，因为这几个权限都是 signature|privileged，pm grant 给不了。

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $root 'app\home\build\outputs\apk\debug\home-debug.apk'
$mod = Join-Path $root 'magisk\androidshare-pad'
$privDir = Join-Path $mod 'system\priv-app\AndroidShare'

if (-not (Test-Path $apk)) { throw "先构建 APK：$apk 不存在" }

New-Item -ItemType Directory -Force -Path $privDir | Out-Null
Copy-Item $apk (Join-Path $privDir 'AndroidShare.apk') -Force

$outDir = Join-Path $root 'build\magisk'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$zip = Join-Path $outDir 'androidshare-pad.zip'
if (Test-Path $zip) { Remove-Item $zip -Force }

Add-Type -AssemblyName System.IO.Compression.FileSystem
# entryNameRoot 留空：模块压缩包里不能有顶层目录，否则 Magisk 装不进 /data/adb/modules
[System.IO.Compression.ZipFile]::CreateFromDirectory($mod, $zip, 'Optimal', $false)

$size = (Get-Item $zip).Length
"打包完成：$zip（$size 字节）"
