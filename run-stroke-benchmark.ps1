$ErrorActionPreference='Stop'
Set-Location "$env:USERPROFILE\SweepWave-POC"
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$s='192.168.1.17:41115'
$pkg='dev.sweepwave.demo.benchmark'
$activity="$pkg/dev.sweepwave.demo.MainActivity"
$dir='evidence\perf\stroke'
New-Item -ItemType Directory -Force $dir | Out-Null
if((& $adb -s $s shell getprop ro.product.model).Trim() -ne 'SM-T570'){throw 'Wrong device'}
& $adb -s $s install -r demo-app\build\outputs\apk\benchmark\demo-app-benchmark.apk
if($LASTEXITCODE -ne 0){throw 'Install failed'}
& $adb -s $s shell cmd package compile -m speed -f $pkg
if($LASTEXITCODE -ne 0){throw 'Compile failed'}
foreach($style in @('REFERENCE','NO_AA','HAIRLINE','HAIRLINE_NO_AA')){
 & $adb -s $s shell am force-stop $pkg
 & $adb -s $s shell am start -W -n $activity --es benchmark_mode full --es trace_style $style > "$dir\$style-launch.txt"
 Start-Sleep -Seconds 12
 $p=(& $adb -s $s shell pidof $pkg).Trim()
 if(!$p){throw "No process $style"}
 & $adb -s $s shell dumpsys gfxinfo $pkg reset | Out-Null
 & $adb -s $s shell top -b -d 1 -n 9 -p $p > "$dir\$style-cpu.txt"
 & $adb -s $s shell dumpsys gfxinfo $pkg > "$dir\$style-gfx.txt"
 & $adb -s $s shell dumpsys meminfo $pkg > "$dir\$style-memory.txt"
 & $adb -s $s shell screencap -p /sdcard/sweepwave-stroke.png
 & $adb -s $s pull /sdcard/sweepwave-stroke.png "$dir\$style.png" | Out-Null
 & $adb -s $s shell rm -f /sdcard/sweepwave-stroke.png
 & $adb -s $s shell uiautomator dump /sdcard/sweepwave-bench-ui.xml | Out-Null
 $xml=(& $adb -s $s shell cat /sdcard/sweepwave-bench-ui.xml) -join ''
 $xml | Set-Content "$dir\$style-ui.xml"
 & $adb -s $s shell rm -f /sdcard/sweepwave-bench-ui.xml
 "=== $style ==="
 $rows=Get-Content "$dir\$style-cpu.txt" | Where-Object {$_ -match 'dev\.sweepwave\.demo\.benchmark$'}
 $cpu=@($rows | ForEach-Object { ($_ -split '\s+')[8] }) # raw output below, computed separately
 $rows
 Get-Content "$dir\$style-gfx.txt" | Select-String '^Total frames rendered|^Janky frames:|^50th percentile:|^95th percentile:|^Number Slow issue draw commands:|^95th gpu percentile:'
 Get-Content "$dir\$style-memory.txt" | Select-String 'TOTAL PSS:'
 ([xml]$xml).SelectNodes('//node') | Where-Object {$_.text -match 'Benchmark:|window|Missing slots'} | ForEach-Object {$_.text}
}
& $adb -s $s shell am force-stop $pkg
'STROKE RUN COMPLETE'