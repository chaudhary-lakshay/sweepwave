# Short lifecycle and frame-delivery check using the installed benchmark APK.
param([Parameter(Mandatory)][string]$Serial)
Set-Location $PSScriptRoot
$ErrorActionPreference='Stop'
$s=$Serial
$pkg='dev.sweepwave.demo.benchmark'
if((adb -s $s shell getprop ro.product.model).Trim() -ne 'MGQ300'){throw 'Wrong tablet'}
$d='evidence/perf/surface-stress-'+(Get-Date -Format yyyyMMdd-HHmmss)
New-Item -ItemType Directory $d | Out-Null
$d
function Start-SweepStress {
    adb -s $s shell am start -W --activity-single-top -n "$pkg/dev.sweepwave.demo.MainActivity" --es benchmark_mode surface --es trace_style PAIRED_AA --ez stress12 true --ez profile true | Out-Null
}
try {
    adb -s $s shell input keyevent KEYCODE_WAKEUP
    adb -s $s shell am force-stop $pkg
    Start-SweepStress
    $p=(adb -s $s shell pidof $pkg).Trim()
    Start-Sleep 24
    if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'lost focus'}
    adb -s $s shell dumpsys meminfo $pkg | Select-String 'TOTAL PSS:' > "$d/memory.txt"
    adb -s $s shell input keyevent KEYCODE_HOME
    Start-Sleep 3
    if((adb -s $s shell pidof $pkg).Trim() -ne $p){throw 'process changed'}
    $log=adb -s $s logcat --pid=$p -d -s SweepSurface:I SweepConfig:I SweepWorkerProfile:I SweepStress:I AndroidRuntime:E
    $log > "$d/profile.txt"
    $last=$log | Select-String 'SweepStress.*state=RUNNING' | Select-Object -Last 1
    $post=$log | Select-String 'SweepSurface.*posts=' | Select-Object -Last 1
    $stop=$log | Select-String 'SweepSurface.*stopped' | Select-Object -Last 1
    $last.Line
    $post.Line
    $stop.Line
    if(!($log -match 'mode=surface style=PAIRED_AA stress=true')){throw 'wrong config'}
    if("$last" -notmatch 'channels=12 .*attempted=(\d+) committed=\d+ missing=0 late=0 overflow=0 accounted=(\d+)' -or $Matches[1] -ne $Matches[2]){throw 'sample mismatch'}
    if(!$stop -or !$post -or !($log -match 'SweepWorkerProfile.*frames=100 ')){throw 'worker check failed'}
    'STRESS PASS'
}finally{adb -s $s shell am force-stop $pkg}
