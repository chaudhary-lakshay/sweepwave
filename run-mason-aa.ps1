# Build :demo-app:assembleBenchmark first. Only targets the specified Mason.
param([Parameter(Mandatory)][string]$Serial, [switch]$FullReplay, [switch]$Tiles, [switch]$Surface)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$s = $Serial
$pkg='dev.sweepwave.demo.benchmark'
function Test-SweepCapture($d,$n,$mode,$style) {
    $log = Get-Content "$d/$n-profile.txt"
    $gfx = Get-Content "$d/$n-gfx.txt"
    if (!($log -match "mode=$mode style=$style stress=false cursor=false fast=false")) { throw "$n configuration mismatch" }
    if ($log -match 'AndroidRuntime.*FATAL EXCEPTION') { throw "$n crashed" }
    if ($mode -eq 'surface') {
        $posts = $log | Select-String 'SweepSurface.*posts='
        if ($posts.Count -lt 150) {throw "$n insufficient posts"}
        $posts | Select-Object -Last 1 | Out-Host
    } elseif (!($log -match "SweepTiming.*mode=$mode/$style .*unique=100 ")) { throw "$n timing missing" }
    if (!($gfx -match '^Total frames rendered: [1-9]\d*')) { throw "$n no measured frames" }
    $last = $log | Select-String 'SweepStress' | Select-Object -Last 1
    if ("$last" -notmatch 'channels=3 state=RUNNING watermark=(\d+).*attempted=(\d+) committed=\d+ missing=259 late=0 overflow=0 accounted=(\d+)') {
        throw "$n incomplete replay or unexpected losses"
    }
    if ([long]$Matches[1] -lt 14000000000 -or $Matches[2] -ne $Matches[3]) { throw "$n timing or accounting failed" }
}
$label='mason-aa-'+(Get-Date -Format yyyyMMdd-HHmmss)
$label
$cases='ref/full/REFERENCE','pair/full/PAIRED_AA','soft/software_view/REFERENCE','soft2/software_view/REFERENCE','pair2/full/PAIRED_AA','ref2/full/REFERENCE'
if ($Surface) {
    if ($Tiles -or $FullReplay) {throw 'Select one benchmark'}
    $cases='view/full/PAIRED_AA','surface/surface/PAIRED_AA','surface2/surface/PAIRED_AA','view2/full/PAIRED_AA'
}
if ($Tiles) {
    if ($FullReplay) {throw 'Use -Tiles or -FullReplay separately'}
    $cases='paired/full/PAIRED_AA','opaque/full/OPAQUE_TILES','opaque2/full/OPAQUE_TILES','paired2/full/PAIRED_AA'
}
if((adb -s $s shell getprop ro.product.model).Trim() -ne 'MGQ300'){throw 'wrong tablet'}
$d="evidence/perf/$label"
New-Item -ItemType Directory $d | Out-Null
adb -s $s shell input keyevent KEYCODE_WAKEUP
$bat=adb -s $s shell dumpsys battery
if(!($bat -match 'USB powered: true') -or [int](($bat -match '^\s*level:' | Select-Object -First 1) -replace '\D','') -lt 30){throw 'check power'}
try{
    adb -s $s install -r demo-app/build/outputs/apk/benchmark/demo-app-benchmark.apk
    if($LASTEXITCODE){throw 'install'}
    adb -s $s shell cmd package compile -m speed -f $pkg
    if($LASTEXITCODE){throw 'compile'}
    adb -s $s shell am force-stop $pkg
    adb -s $s shell am start -W -n "$pkg/dev.sweepwave.demo.MainActivity" --ez raster_probe true --ez cursor_planner true
    $p=(adb -s $s shell pidof $pkg).Trim()
    for($i=0;$i -lt 35;$i++){
        Start-Sleep 1
        $r=adb -s $s logcat --pid=$p -d -s SweepRaster:I | Select-String 'PASS frames=|FAIL '
        if($r){break}
    }
    $r | Tee-Object "$d/raster.txt"
    if(!($r -match 'PASS frames=35 cursor=true')){throw 'raster'}

    if ($Tiles -and !($r -match 'opaque=7 reused=[1-9]')) {throw 'tile raster evidence missing'}
    if ($FullReplay) {

        adb -s $s shell input keyevent KEYCODE_WAKEUP
        adb -s $s shell am force-stop $pkg
        adb -s $s shell am start -W -n "$pkg/dev.sweepwave.demo.MainActivity" --ez profile true --es trace_style PAIRED_AA > "$d/launch.txt"
        $p=(adb -s $s shell pidof $pkg).Trim()
        for($i=1;$i -le 13;$i++){
            Start-Sleep 10
            if((adb -s $s shell pidof $pkg).Trim() -ne $p){throw 'PID changed'}
            if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'lost focus'}
            adb -s $s shell dumpsys meminfo $pkg | Select-String 'TOTAL PSS:' | Add-Content "$d/pss.txt"
            adb -s $s logcat --pid=$p -d -s SweepConfig:I SweepStress:I SweepGCProfile:I SweepTiming:I AndroidRuntime:E > "$d/profile.txt"
            $last=Get-Content "$d/profile.txt" | Select-String 'SweepStress' | Select-Object -Last 1
            "$i $last"
            if($last -match 'state=ENDED'){break}
        }
        if($last -notmatch 'state=ENDED.*attempted=63944 committed=64203 missing=259 late=0 overflow=0 accounted=63944'){throw 'review totals'}
        if (!(Select-String -Quiet -SimpleMatch 'mode=full style=PAIRED_AA stress=false cursor=false fast=false' "$d/profile.txt")) {throw 'replay flags'}
        'FULL REPLAY PASS'
        return
    }

    foreach($case in $cases){
        $n,$mode,$style=$case.Split('/')
        adb -s $s shell am force-stop $pkg
        adb -s $s shell am start -W -n "$pkg/dev.sweepwave.demo.MainActivity" --es benchmark_mode $mode --es trace_style $style --ez profile true > "$d/$n-launch.txt"
        Start-Sleep 9
        $p=(adb -s $s shell pidof $pkg).Trim()
        if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'not visible'}
        adb -s $s shell dumpsys gfxinfo $pkg reset | Out-Null
        if($LASTEXITCODE){throw 'gfxinfo reset failed'}
        Start-Sleep 13
        if ($Surface) {
            # Window gfxinfo cannot measure the separately composited SurfaceView.
            $layers=adb -s $s shell dumpsys SurfaceFlinger --list | Where-Object {$_ -like "*$pkg*"}
            $layers > "$d/$n-layers.txt"
            $index=0
            foreach($layer in $layers){
                if ($layer -match "['\r\n]") {continue}
                adb -s $s shell "dumpsys SurfaceFlinger --latency '$layer'" > "$d/$n-latency-$index.txt"
                $index++
            }
        }
        adb -s $s shell dumpsys gfxinfo $pkg > "$d/$n-gfx.txt"
        adb -s $s logcat --pid=$p -d -s SweepSurface:I SweepWorkerProfile:I SweepConfig:I SweepTiles:I SweepOwnerProfile:I SweepUIProfile:I SweepGCProfile:I SweepStress:I SweepTiming:I AndroidRuntime:E > "$d/$n-profile.txt"
        if ((adb -s $s shell pidof $pkg).Trim() -ne $p) { throw "$n process changed" }
        if (!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")) { throw "$n lost focus" }
        Test-SweepCapture $d $n $mode $style
        adb -s $s shell dumpsys meminfo $pkg | Select-String 'TOTAL PSS:' > "$d/$n-memory.txt"
        if ($style -eq 'OPAQUE_TILES' -and !(Select-String -Quiet 'SweepTiles.*refreshed=[1-9]\d* reused=[1-9]' "$d/$n-profile.txt")) {
            throw "$n no tile reuse recorded"
        }
        $n; Get-Content "$d/$n-gfx.txt" | Select-String '^Total frames|^Janky frames:|^50th percentile:|^95th percentile:'
    }
}finally{adb -s $s shell am force-stop $pkg}
