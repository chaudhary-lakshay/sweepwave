$ErrorActionPreference='Stop'
Set-Location "$env:USERPROFILE\SweepWave-POC"
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$s='192.168.1.17:41115'
$pkg='dev.sweepwave.demo.benchmark'
$activity="$pkg/dev.sweepwave.demo.MainActivity"
$dir='evidence\perf\isolation'
New-Item -ItemType Directory -Force $dir | Out-Null
if((& $adb -s $s shell getprop ro.product.model).Trim() -ne 'SM-T570'){throw 'Wrong device'}
& $adb -s $s install -r demo-app\build\outputs\apk\benchmark\demo-app-benchmark.apk
if($LASTEXITCODE -ne 0){throw 'Install failed'}

& $adb -s $s shell cmd package compile -m speed -f $pkg | Tee-Object -FilePath "$dir\compile.txt"
if($LASTEXITCODE -ne 0){throw 'AOT compile failed'}
& $adb -s $s shell dumpsys package $pkg | Select-String 'pkgFlags=|privateFlags=|versionName=' | Set-Content "$dir\package-flags.txt"
foreach($mode in @('engine','geometry','draw','full')){
  & $adb -s $s shell am force-stop $pkg
  & $adb -s $s shell am start -W -n $activity --es benchmark_mode $mode | Set-Content "$dir\$mode-launch.txt"
  Start-Sleep -Seconds 12
  $p=(& $adb -s $s shell pidof $pkg).Trim()
  if(!$p){throw "No process for $mode"}
  & $adb -s $s shell dumpsys gfxinfo $pkg reset | Out-Null
  & $adb -s $s shell top -b -d 1 -n 9 -p $p > "$dir\$mode-cpu.txt"
  & $adb -s $s shell dumpsys gfxinfo $pkg > "$dir\$mode-gfx.txt"
  & $adb -s $s shell dumpsys meminfo $pkg > "$dir\$mode-memory.txt"
  & $adb -s $s shell top -H -b -d 1 -n 3 -p $p > "$dir\$mode-threads.txt"
  & $adb -s $s shell uiautomator dump /sdcard/sweepwave-bench-ui.xml | Out-Null
  $xml=(& $adb -s $s shell cat /sdcard/sweepwave-bench-ui.xml) -join ''
  $xml | Set-Content "$dir\$mode-ui.xml"
  & $adb -s $s shell rm -f /sdcard/sweepwave-bench-ui.xml
  "=== $mode ==="
  Get-Content "$dir\$mode-cpu.txt" | Select-String ([regex]::Escape($pkg))
  Get-Content "$dir\$mode-gfx.txt" | Select-String '^Total frames rendered|^Janky frames:|^50th percentile:|^95th percentile:'
  Get-Content "$dir\$mode-memory.txt" | Select-String 'TOTAL PSS:'
  ([xml]$xml).SelectNodes('//node') | Where-Object {$_.text -match 'Benchmark:|window|Missing slots'} | ForEach-Object {$_.text}
}
& $adb -s $s shell am force-stop $pkg
'ISOLATION RUN COMPLETE'
