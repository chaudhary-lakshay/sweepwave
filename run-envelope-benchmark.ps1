$ErrorActionPreference='Stop'
Set-Location "$env:USERPROFILE\SweepWave-POC"
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$s='192.168.1.17:41115'
$pkg='dev.sweepwave.demo.benchmark'
$activity="$pkg/dev.sweepwave.demo.MainActivity"
$dir='evidence\perf\envelope'
New-Item -ItemType Directory -Force $dir | Out-Null
if((& $adb -s $s shell getprop ro.product.model).Trim() -ne 'SM-T570'){throw 'Wrong device'}
& $adb -s $s install -r demo-app\build\outputs\apk\benchmark\demo-app-benchmark.apk
if($LASTEXITCODE -ne 0){throw 'Install failed'}
& $adb -s $s shell cmd package compile -m speed -f $pkg
if($LASTEXITCODE -ne 0){throw 'Compile failed'}
& $adb -s $s shell am force-stop $pkg
& $adb -s $s shell am start -W -n $activity --ez raster_probe true
$p=(& $adb -s $s shell pidof $pkg).Trim()
$deadline=(Get-Date).AddSeconds(30)
do {
 Start-Sleep -Seconds 1
 $log=(& $adb -s $s logcat --pid=$p -d -s SweepRaster:I | Select-String 'PASS frames=|FAIL ')
} until($log -or (Get-Date) -gt $deadline)
$log | Tee-Object -FilePath "$dir\raster.txt"
if(!$log){'RASTER NO RESULT'}
foreach($stress in @($false,$true)){
 $name=if($stress){'12ch'}else{'3ch'}
 & $adb -s $s shell am force-stop $pkg
 $v=$stress.ToString().ToLowerInvariant()
 & $adb -s $s shell am start -W -n $activity --es benchmark_mode cached_grid --es trace_style ENVELOPE_HAIRLINE --ez stress12 $v > "$dir\$name-launch.txt"
 Start-Sleep -Seconds 12
 $p=(& $adb -s $s shell pidof $pkg).Trim()
 if(!$p){throw "No process $name"}
 & $adb -s $s shell dumpsys gfxinfo $pkg reset | Out-Null
 & $adb -s $s shell top -b -d 2 -n 17 -p $p > "$dir\$name-cpu.txt"
 & $adb -s $s shell dumpsys gfxinfo $pkg > "$dir\$name-gfx.txt"
 & $adb -s $s shell dumpsys meminfo $pkg > "$dir\$name-memory.txt"
 & $adb -s $s logcat --pid=$p -d -s SweepTiming:I SweepStress:I SweepEnvelope:I AndroidRuntime:E > "$dir\$name-timing.txt"
 & $adb -s $s shell screencap -p /sdcard/sweepwave-stress.png
 & $adb -s $s pull /sdcard/sweepwave-stress.png "$dir\$name.png" | Out-Null
 & $adb -s $s shell rm -f /sdcard/sweepwave-stress.png
 "=== $name ==="
 Get-Content "$dir\$name-cpu.txt" | Where-Object {$_ -match 'dev\.sweepwave\.demo\.benchmark$'}
 Get-Content "$dir\$name-gfx.txt" | Select-String '^Total frames rendered|^Janky frames:|^50th percentile:|^95th percentile:|^Number Slow issue draw commands:|^95th gpu percentile:'
 Get-Content "$dir\$name-memory.txt" | Select-String 'TOTAL PSS:'
 Get-Content "$dir\$name-timing.txt" | Where-Object {$_ -notmatch "SweepEnvelope:"}; Get-Content "$dir\$name-timing.txt" | Where-Object {$_ -match "SweepEnvelope:"} | Select-Object -Last 12
}
& $adb -s $s shell am force-stop $pkg
'ENVELOPE RUN COMPLETE'