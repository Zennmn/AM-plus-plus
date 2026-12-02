#Requires -Version 7

param(
    [string]$Serial = $env:ANDROID_SERIAL,
    [string]$AdbPath,
    [ValidateRange(10, 120)]
    [int]$Seconds = 35,
    [string]$OutputDirectory = (Join-Path $PSScriptRoot '../build/diagnostics/lyrics-jank')
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

if (-not $AdbPath) {
    $AdbPath = (Get-Command adb -CommandType Application -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty Source)
    if (-not $AdbPath) {
        $sdkRoots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)
        if ($env:LOCALAPPDATA) { $sdkRoots += Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
        foreach ($sdkRoot in $sdkRoots) {
            if (-not $sdkRoot) { continue }
            $candidate = Join-Path $sdkRoot 'platform-tools/adb.exe'
            if (Test-Path -LiteralPath $candidate -PathType Leaf) {
                $AdbPath = $candidate
                break
            }
        }
    }
}
if (-not $AdbPath -or -not (Test-Path -LiteralPath $AdbPath -PathType Leaf)) {
    throw '找不到 adb，请安装 Android SDK Platform-Tools，或用 -AdbPath 指定 adb.exe。'
}
$AdbPath = (Resolve-Path -LiteralPath $AdbPath).ProviderPath

if (-not $Serial) {
    $deviceList = & $AdbPath devices
    if ($LASTEXITCODE -ne 0) { throw 'adb devices 执行失败。' }
    $connected = @(foreach ($line in $deviceList) {
        if ($line -match '^(\S+)\s+device\s*$') { $Matches[1] }
    })
    if ($connected.Count -eq 0) { throw 'ADB 没有已授权的设备，请连接设备并确认 USB 调试已授权。' }
    if ($connected.Count -gt 1) { throw "请用 -Serial 指定要采集的设备。$($connected -join ', ')" }
    $Serial = $connected[0]
}

function Invoke-Adb([string[]]$Arguments) {
    $result = & $AdbPath -s $Serial @Arguments
    if ($LASTEXITCODE -ne 0) { throw "adb $($Arguments -join ' ') 执行失败（退出码 $LASTEXITCODE）。" }
    return $result
}

function Get-DeviceEpoch {
    $timestamp = [string](Invoke-Adb @('shell', '-T', 'date', '+%s.%N'))
    return [decimal]::Parse($timestamp, [Globalization.CultureInfo]::InvariantCulture)
}

$output = [IO.Path]::GetFullPath($OutputDirectory)
[void][IO.Directory]::CreateDirectory($output)
$id = [guid]::NewGuid().ToString('N').Substring(0, 8)
$name = "ampp-lyrics-$(Get-Date -Format 'yyyyMMdd-HHmmss')-$id"
$remotePath = "/data/misc/perfetto-traces/$name.perfetto-trace"
$tracePath = Join-Path $output "$name.perfetto-trace"
$logPath = Join-Path $output "$name.log"
$tag = 'AMPP-LyricsProbe'
$property = "log.tag.$tag"
$durationMs = $Seconds * 1000

$config = @"
duration_ms: $durationMs
buffers { size_kb: 65536 fill_policy: RING_BUFFER }
buffers { size_kb: 8192 fill_policy: RING_BUFFER }
data_sources {
  config {
    name: "linux.ftrace"
    target_buffer: 0
    ftrace_config {
      ftrace_events: "sched/sched_switch"
      ftrace_events: "sched/sched_waking"
      ftrace_events: "sched/sched_wakeup_new"
      ftrace_events: "task/task_newtask"
      ftrace_events: "task/task_rename"
      ftrace_events: "power/cpu_frequency"
      atrace_categories: "gfx"
      atrace_categories: "view"
      atrace_categories: "input"
      atrace_categories: "am"
      atrace_categories: "wm"
      atrace_categories: "dalvik"
      atrace_apps: "com.apple.android.music"
      compact_sched { enabled: true }
    }
  }
}
data_sources {
  config {
    name: "linux.process_stats"
    target_buffer: 1
    process_stats_config { scan_all_processes_on_start: true }
  }
}
data_sources {
  config {
    name: "android.surfaceflinger.frametimeline"
    target_buffer: 1
  }
}
"@

$prior = [string](Invoke-Adb @('shell', '-T', 'getprop', $property))
# One adb argument preserves the remote shell quotes, including two quotes for an empty property.
$quotedPrior = "'" + $prior.Replace("'", "'\''") + "'"
$start = Get-DeviceEpoch
$changedProperty = $prior -cne 'DEBUG'
$traceAttempted = $false
$traceFinished = $false
$tracePulled = $false

try {
    if ($changedProperty) { Invoke-Adb @('shell', '-T', 'setprop', $property, 'DEBUG') | Out-Null }
    Write-Host "正在启动 $Seconds 秒的 Perfetto 采集（$Serial）。"
    Write-Host '看到 Perfetto 的配置完成提示后，点一次普通歌词和一次带辉光的歌词，中间间隔几秒。'
    Write-Host '若要一并记录首次打开，先手动打开 Apple Music、播放器和歌词，再点句。'
    $traceAttempted = $true
    $config | & $AdbPath -s $Serial shell -T perfetto --txt -c - -o $remotePath
    if ($LASTEXITCODE -ne 0) { throw "设备上的 Perfetto 采集失败（退出码 $LASTEXITCODE）。" }
    $traceFinished = $true

    try {
        $end = Get-DeviceEpoch
        $lines = @(Invoke-Adb @('logcat', '-b', 'main', '-d', '-v', 'epoch', '-v', 'usec', '*:S', "$($tag):D"))
        $entries = @(foreach ($line in $lines) {
            if ($line -match '^\s*(\d+\.\d+)\s') {
                $at = [decimal]::Parse($Matches[1], [Globalization.CultureInfo]::InvariantCulture)
                if ($at -ge $start -and $at -le $end) { $line }
            }
        })
        [IO.File]::WriteAllLines($logPath, [string[]]$entries)
        Write-Host "探针日志（$($entries.Count) 条） $logPath"
    } catch {
        Write-Warning "探针日志导出失败，继续取回系统轨迹。$_"
    }

    Invoke-Adb @('pull', $remotePath, $tracePath) | Out-Host
    $tracePulled = $true
    Write-Host "系统轨迹 $tracePath"
} finally {
    if ($changedProperty) {
        try {
            Invoke-Adb @('shell', '-T', "setprop $property $quotedPrior") | Out-Null
        } catch {
            Write-Warning "无法还原设备上的 $property。$_"
        }
    }
    if ($traceAttempted -and ($tracePulled -or -not $traceFinished)) {
        try {
            Invoke-Adb @('shell', '-T', 'rm', '-f', $remotePath) | Out-Null
        } catch {
            Write-Warning "无法清理设备上的临时轨迹 $remotePath。"
        }
    } elseif ($traceFinished) {
        Write-Warning "系统轨迹仍在设备的 $remotePath，可重新连接后手动取回。"
    }
}
