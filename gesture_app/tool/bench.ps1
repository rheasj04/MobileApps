# Runs the on-device benchmark over the videos in the app's bench folder and prints the results.
# Usage:  .\tool\bench.ps1 [-Swap true|false] [-Gpu true|false] [-Video true|false] [-BodyVis true|false] [-Device R5CXB119A3R]
# Per-video dumps (indices, RAW joints, model input) land in .../files/bench/out/<name>.json
# Put videos in /sdcard/Android/data/com.example.gesture_app/files/bench/ first (readable by the app).
param(
    [string]$Swap = "",
    [string]$Gpu = "",
    [string]$Video = "",
    [string]$BodyVis = "",
    [string]$Device = "R5CXB119A3R",
    [int]$TimeoutSec = 300
)
$adb = "$env:LOCALAPPDATA\Android\sdk\platform-tools\adb.exe"
$extra = @("--ez", "bench", "true")
if ($Swap -ne "") { $extra += @("--ez", "swap", $Swap) }
if ($Gpu -ne "") { $extra += @("--ez", "gpu", $Gpu) }
if ($Video -ne "") { $extra += @("--ez", "video", $Video) }
if ($BodyVis -ne "") { $extra += @("--ez", "bodyvis", $BodyVis) }

& $adb -s $Device shell am force-stop com.example.gesture_app
& $adb -s $Device logcat -c
& $adb -s $Device shell am start -n com.example.gesture_app/.MainActivity @extra | Out-Null

$deadline = (Get-Date).AddSeconds($TimeoutSec)
do {
    Start-Sleep 2
    $log = & $adb -s $Device logcat -d -s GesturePipeline:I
    $done = $log | Select-String "BENCH SUMMARY|BENCH failed"
} until ($done -or (Get-Date) -gt $deadline)

$log | Select-String -Pattern "BENCH|Predicted" | ForEach-Object {
    $l = $_.Line; $l.Substring($l.IndexOf("GesturePipeline") + 17)
}
