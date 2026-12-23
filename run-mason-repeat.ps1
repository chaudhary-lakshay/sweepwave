param([Parameter(Mandatory)][string]$Serial)
$ErrorActionPreference='Stop'
Set-Location $PSScriptRoot
$s=$Serial
$pkg='dev.sweepwave.demo.benchmark'
if((adb -s $s shell getprop ro.product.model).Trim() -ne 'MGQ300'){throw 'wrong tablet'}
if((adb -s $s shell wm user-rotation).Trim() -ne 'lock 0'){throw 'expected portrait lock'}
$d='evidence/perf/replay-repeat-'+(Get-Date -Format yyyyMMdd-HHmmss)
New-Item -ItemType Directory $d | Out-Null
$d
function Assert-SweepFocus {
    if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'lost focus'}
}
function Get-SweepUI {
    Assert-SweepFocus
    $xml=(adb -s $s exec-out uiautomator dump /dev/tty) -join ''
    if(!$xml.Contains($pkg)){throw 'UI unavailable'}
    return $xml
}
function Press-SweepButton($button) {
    $xml=Get-SweepUI
    if($xml -notmatch ('text="'+$button+'"[^>]*package="dev.sweepwave.demo.benchmark"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')){throw "missing $button"}
    $x=[int](([int]$Matches[1]+[int]$Matches[3])/2)
    $y=[int](([int]$Matches[2]+[int]$Matches[4])/2)
    Assert-SweepFocus
    adb -s $s shell input tap $x $y
    Start-Sleep 1
}
try {
    adb -s $s shell input keyevent KEYCODE_WAKEUP
    adb -s $s shell am force-stop $pkg
    adb -s $s shell am start -W -n "$pkg/dev.sweepwave.demo.MainActivity" --ez profile true --es trace_style PAIRED_AA | Out-Null
    $p=(adb -s $s shell pidof $pkg).Trim()
    foreach($cycle in 1,2){
        if($cycle -gt 1){ Press-SweepButton Restart }
        $cutoff=(Get-Date).AddSeconds(155)
        $prev=-1L
        do {
            Start-Sleep 10
            Assert-SweepFocus
            if((adb -s $s shell pidof $pkg).Trim() -ne $p){throw 'process changed'}
            $log=adb -s $s logcat --pid=$p -d -s SweepConfig:I SweepStress:I SweepGCProfile:I AndroidRuntime:E
            $log > "$d/cycle-$cycle.txt"
            $last=$log | Select-String 'SweepStress' | Select-Object -Last 1
            if("$last" -notmatch 'channels=3 state=(RUNNING|ENDED) watermark=(\d+).*attempted=(\d+) committed=(\d+) missing=(\d+) late=0 overflow=0 accounted=(\d+)'){throw "bad state $last"}
            $state=$Matches[1]
            $stamp=[long]$Matches[2]
            if($Matches[3] -ne $Matches[6] -or $stamp -le $prev){throw 'stalled or unaccounted'}
            if($prev -lt 0 -and $stamp -gt 25000000000){throw 'restart failed'}
            $prev=$stamp
            $mem=adb -s $s shell dumpsys meminfo $pkg | Select-String 'TOTAL PSS:'
            "$cycle $stamp $mem" | Add-Content "$d/memory.txt"
            "$cycle $state $stamp"
            if((Get-Date) -gt $cutoff){throw 'timeout'}
        }while($state -ne 'ENDED')
        if("$last" -notmatch 'watermark=120000000000 lag=0 attempted=63944 committed=64203 missing=259 late=0 overflow=0 accounted=63944'){throw "bad totals $last"}
        "Cycle $cycle PASS"
    }
} finally {
    adb -s $s shell am force-stop $pkg
}
