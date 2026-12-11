$ErrorActionPreference='Stop'
Set-Location "$env:USERPROFILE\SweepWave-POC"
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$s='192.168.1.17:41115'
$pkg='dev.sweepwave.demo.benchmark'
$activity="$pkg/dev.sweepwave.demo.MainActivity"
$dir='evidence\perf\profile'
New-Item -ItemType Directory -Force $dir | Out-Null
if((& $adb -s $s shell getprop ro.product.model).Trim() -ne 'SM-T570'){throw 'Wrong device'}
& $adb -s $s shell dumpsys battery | Set-Content "$dir\battery-before.txt"
& $adb -s $s install -r demo-app\build\outputs\apk\benchmark\demo-app-benchmark.apk
if($LASTEXITCODE -ne 0){throw 'Install failed'}
& $adb -s $s shell cmd package compile -m speed -f $pkg
if($LASTEXITCODE -ne 0){throw 'Compile failed'}
$cases=@(
 @{name='engine';mode='engine';style='HAIRLINE_NO_AA'},
 @{name='geometry';mode='geometry';style='HAIRLINE_NO_AA'},
 @{name='full';mode='cached_grid';style='HAIRLINE_NO_AA'},
 @{name='envelope';mode='cached_grid';style='ENVELOPE_HAIRLINE'}
)
foreach($case in $cases){
 $name=$case.name
 & $adb -s $s shell am force-stop $pkg
 & $adb -s $s shell am start -W -n $activity --es benchmark_mode $case.mode --es trace_style $case.style --ez stress12 true --ez profile true > "$dir\$name-launch.txt"
 Start-Sleep -Seconds 12
 $p=(& $adb -s $s shell pidof $pkg).Trim()
 if(!$p){throw "No process $name"}
 & $adb -s $s shell dumpsys gfxinfo $pkg reset | Out-Null
 & $adb -s $s shell top -H -b -d 2 -n 8 -p $p > "$dir\$name-threads.txt"
 & $adb -s $s shell dumpsys gfxinfo $pkg > "$dir\$name-gfx.txt"
 & $adb -s $s shell dumpsys meminfo $pkg > "$dir\$name-memory.txt"
 & $adb -s $s logcat --pid=$p -d -s SweepOwnerProfile:I SweepUIProfile:I SweepGCProfile:I SweepStress:I SweepTiming:I AndroidRuntime:E > "$dir\$name-profile.txt"
 "=== $name ==="
 Get-Content "$dir\$name-threads.txt" | Select-String 'sweepwave-owner|RenderThread|hwuiTask|Jit thread|HeapTaskDaemon|dev.sweepwave' | Select-Object -Last 45
 Get-Content "$dir\$name-gfx.txt" | Select-String '^Total frames rendered|^Janky frames:|^50th percentile:|^95th percentile:|^Number Slow issue draw commands:'
 Get-Content "$dir\$name-memory.txt" | Select-String 'TOTAL PSS:'
 Get-Content "$dir\$name-profile.txt" | Select-Object -Last 18
}
& $adb -s $s shell am force-stop $pkg
& $adb -s $s shell dumpsys battery | Set-Content "$dir\battery-after.txt"
'PROFILE RUN COMPLETE'