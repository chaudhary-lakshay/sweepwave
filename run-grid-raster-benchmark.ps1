$ErrorActionPreference='Stop'
Set-Location "$env:USERPROFILE\SweepWave-POC"
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$s='192.168.1.17:41115'
$pkg='dev.sweepwave.demo.benchmark'
$activity="$pkg/dev.sweepwave.demo.MainActivity"
$dir='evidence\perf\grid-raster'
New-Item -ItemType Directory -Force $dir | Out-Null
if((& $adb -s $s shell getprop ro.product.model).Trim() -ne 'SM-T570'){throw 'Wrong device'}
& $adb -s $s install -r demo-app\build\outputs\apk\benchmark\demo-app-benchmark.apk
if($LASTEXITCODE -ne 0){throw 'Install failed'}
& $adb -s $s shell cmd package compile -m speed -f $pkg
if($LASTEXITCODE -ne 0){throw 'Compile failed'}
& $adb -s $s shell am force-stop $pkg
& $adb -s $s shell am start -W -n $activity --ez raster_probe true
$deadline=(Get-Date).AddSeconds(30)
do {
  Start-Sleep -Seconds 1
  $log=(& $adb -s $s logcat -d -t 1000 -s SweepRaster:I | Select-String 'PASS frames=|FAIL ')
} until($log -or (Get-Date) -gt $deadline)
$log | Tee-Object -FilePath "$dir\raster.txt"
if(!$log){'RASTER NO RESULT'}
$cases=@(
 @{name='reference_repeat';mode='full';style='REFERENCE'},
 @{name='hairline_repeat';mode='full';style='HAIRLINE_NO_AA'},
 @{name='hairline_no_grid';mode='no_grid';style='HAIRLINE_NO_AA'},
 @{name='grid_only';mode='grid_only';style='HAIRLINE_NO_AA'}
)
foreach($case in $cases){
 $name=$case.name
 & $adb -s $s shell am force-stop $pkg
 & $adb -s $s shell am start -W -n $activity --es benchmark_mode $case.mode --es trace_style $case.style > "$dir\$name-launch.txt"
 Start-Sleep -Seconds 12
 $p=(& $adb -s $s shell pidof $pkg).Trim()
 if(!$p){throw "No process $name"}
 & $adb -s $s shell dumpsys gfxinfo $pkg reset | Out-Null
 & $adb -s $s shell top -b -d 1 -n 9 -p $p > "$dir\$name-cpu.txt"
 & $adb -s $s shell dumpsys gfxinfo $pkg > "$dir\$name-gfx.txt"
 & $adb -s $s shell dumpsys meminfo $pkg > "$dir\$name-memory.txt"
 & $adb -s $s shell uiautomator dump /sdcard/sweepwave-bench-ui.xml | Out-Null
 $xml=(& $adb -s $s shell cat /sdcard/sweepwave-bench-ui.xml) -join ''
 $xml | Set-Content "$dir\$name-ui.xml"
 & $adb -s $s shell rm -f /sdcard/sweepwave-bench-ui.xml
 "=== $name ==="
 $rows=@(Get-Content "$dir\$name-cpu.txt" | Where-Object {$_ -match 'dev\.sweepwave\.demo\.benchmark$'})
 $rows
 Get-Content "$dir\$name-gfx.txt" | Select-String '^Total frames rendered|^Janky frames:|^50th percentile:|^95th percentile:|^Number Slow UI thread:|^Number Slow issue draw commands:|^95th gpu percentile:'
 Get-Content "$dir\$name-memory.txt" | Select-String 'TOTAL PSS:'
 ([xml]$xml).SelectNodes('//node') | Where-Object {$_.text -match 'Benchmark:|window|Missing slots'} | ForEach-Object {$_.text}
}
& $adb -s $s shell am force-stop $pkg
'GRID RUN COMPLETE'