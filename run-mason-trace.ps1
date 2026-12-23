param([Parameter(Mandatory)][string]$Serial)
Set-Location $PSScriptRoot
$s=$Serial
$pkg='dev.sweepwave.demo.benchmark'
$ErrorActionPreference='Stop'
if((adb -s $s shell getprop ro.product.model).Trim() -ne 'MGQ300'){throw 'device'}
$d='evidence/perf/mason-trace-'+(Get-Date -Format HHmmss)
New-Item -ItemType Directory $d | Out-Null
$d
adb -s $s shell cmd package compile -m speed -f $pkg
if($LASTEXITCODE){throw 'compile'}
adb -s $s shell input keyevent KEYCODE_WAKEUP
try{
    foreach($style in 'REFERENCE','NO_AA','HAIRLINE_NO_AA','HAIRLINE'){
        adb -s $s shell am force-stop $pkg
        adb -s $s shell am start -W -n "$pkg/dev.sweepwave.demo.MainActivity" --es trace_style $style --ez profile true | Out-Null
        Start-Sleep 9
        $p=(adb -s $s shell pidof $pkg).Trim()
        if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'focus'}
        adb -s $s shell dumpsys gfxinfo $pkg reset | Out-Null
        $f="/data/misc/perfetto-traces/sweep-$p.pftrace"
        # The raw trace includes system scheduling events and stays under ignored evidence/.
        adb -s $s shell perfetto -o $f -t 10s -b 32mb gfx view sched freq idle
        if($LASTEXITCODE){throw 'recording failed'}
        adb -s $s pull $f "$d/$style.pftrace"
        if($LASTEXITCODE){throw 'pull failed'}
        adb -s $s shell rm $f
        if((adb -s $s shell pidof $pkg).Trim() -ne $p){throw 'process changed'}
        if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'lost focus'}
        adb -s $s shell dumpsys gfxinfo $pkg framestats > "$d/$style.txt"
        adb -s $s logcat --pid=$p -d -s SweepLifecycle:I SweepConfig:I SweepTiming:I SweepStress:I > "$d/$style-log.txt"
        if(!(Select-String -SimpleMatch -Quiet "mode=full style=$style stress=false" "$d/$style-log.txt")){throw 'wrong renderer'}
    }
}finally{adb -s $s shell am force-stop $pkg}
