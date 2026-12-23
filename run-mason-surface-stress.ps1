# Short lifecycle and frame-delivery check using the installed benchmark APK.
param([Parameter(Mandatory)][string]$Serial, [ValidateSet('PAIRED_AA','LOSSLESS_HAIRLINE','OPAQUE_TILES')][string]$Style='PAIRED_AA', [switch]$CheckBands)
Set-Location $PSScriptRoot
$ErrorActionPreference='Stop'
$s=$Serial
$pkg='dev.sweepwave.demo.benchmark'
if((adb -s $s shell getprop ro.product.model).Trim() -ne 'MGQ300'){throw 'Wrong tablet'}
$d='evidence/perf/surface-stress-'+(Get-Date -Format yyyyMMdd-HHmmss)
New-Item -ItemType Directory $d | Out-Null
$d
function Test-SweepSpacing([int[]]$Rows) {
    # A status label can also match a trace color. Require twelve evenly spaced rows.
    for($i=0;$i+11 -lt $Rows.Count;$i++){
        $step=($Rows[$i+11]-$Rows[$i])/11.0
        if($step -lt 20){continue}
        $ok=$true
        for($j=1;$j -lt 11;$j++){
            if([Math]::Abs($Rows[$i+$j]-$Rows[$i]-$j*$step) -gt 5){$ok=$false; break}
        }
        if($ok){return $true}
    }
    return $false
}
function Assert-SweepBands {
    # Check the right half only, away from labels. Count separated color bands.
    if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'lost focus'}
    Add-Type -AssemblyName System.Drawing
    $proc=New-Object Diagnostics.Process
    $proc.StartInfo.FileName='adb.exe'
    $proc.StartInfo.Arguments="-s $s exec-out screencap -p"
    $proc.StartInfo.UseShellExecute=$false
    $proc.StartInfo.RedirectStandardOutput=$true
    $stream=New-Object IO.MemoryStream
    try {
        [void]$proc.Start()
        $proc.StandardOutput.BaseStream.CopyTo($stream)
        $proc.WaitForExit()
        $stream.Position=0
        $bmp=[Drawing.Bitmap]::new($stream)
        $bands=@()
        $previous=-10
        for($y=0;$y -lt $bmp.Height;$y++){
            $hits=0
            for($x=[int]($bmp.Width/2);$x -lt $bmp.Width-50;$x+=13){
                $c=$bmp.GetPixel($x,$y)
                if(($c.G -gt 145 -and $c.G-$c.R -gt 65 -and $c.G-$c.B -gt 25) -or
                   ($c.B -gt 170 -and $c.B-$c.G -gt 25 -and $c.G-$c.R -gt 45) -or
                   ($c.R -gt 165 -and $c.R-$c.G -gt 23 -and $c.G-$c.B -gt 50)){$hits++}
            }
            if($hits -ge 5){
                if($y-$previous -gt 8){$bands+=$y}
                $previous=$y
            }
        }
        "$($bmp.Width)x$($bmp.Height) bands=$($bands.Count) rows=$bands" | Tee-Object "$d/bands.txt" | Out-Host
        if(!(Test-SweepSpacing $bands)){throw "missing twelve regularly spaced trace bands"}
    }finally{if($bmp){$bmp.Dispose()};$stream.Dispose();$proc.Dispose()}
}

function Start-SweepStress {
    adb -s $s shell am start -W --activity-single-top -n "$pkg/dev.sweepwave.demo.MainActivity" --es benchmark_mode surface --es trace_style $Style --ez stress12 true --ez profile true | Out-Null
}
try {
    adb -s $s shell input keyevent KEYCODE_WAKEUP
    adb -s $s shell am force-stop $pkg
    Start-SweepStress
    $p=(adb -s $s shell pidof $pkg).Trim()
    Start-Sleep 24
    adb -s $s shell dumpsys activity top | Select-String "dev.sweepwave.android.WaveformSurface" | Select-Object -Last 1 > "$d/layout.txt"
    if(!(adb -s $s shell dumpsys window | Select-String "mCurrentFocus.*$pkg")){throw 'lost focus'}
    adb -s $s shell dumpsys meminfo $pkg | Select-String 'TOTAL PSS:' > "$d/memory.txt"
    if($CheckBands){Assert-SweepBands}
    adb -s $s shell input keyevent KEYCODE_HOME
    $stopwatch=[Diagnostics.Stopwatch]::StartNew()
    do {
        Start-Sleep -Milliseconds 300
        $stopped=adb -s $s logcat --pid=$p -d -s SweepSurface:I | Select-String 'stopped waitMs='
    } until($stopped -or $stopwatch.Elapsed.TotalSeconds -ge 8)
    if((adb -s $s shell pidof $pkg).Trim() -ne $p){throw 'process changed'}
    $log=adb -s $s logcat --pid=$p -d -s SweepSurface:I SweepTiles:I SweepConfig:I SweepWorkerProfile:I SweepStress:I AndroidRuntime:E
    $log > "$d/profile.txt"
    $last=$log | Select-String 'SweepStress.*state=RUNNING' | Select-Object -Last 1
    $post=$log | Select-String 'SweepSurface.*posts=' | Select-Object -Last 1
    $stop=$log | Select-String 'SweepSurface.*stopped' | Select-Object -Last 1
    $last.Line
    $post.Line
    $stop.Line
    if(!($log -match "mode=surface style=$Style stress=true")){throw 'wrong config'}
    if("$last" -notmatch 'channels=12 .*attempted=(\d+) committed=\d+ missing=0 late=0 overflow=0 accounted=(\d+)' -or $Matches[1] -ne $Matches[2]){throw 'sample mismatch'}
    $errors=@()
    if(!$stop){$errors+='shutdown not observed'}
    if(!$post){$errors+="no frames posted, check viewport size"}
    elseif(!($log -match 'SweepWorkerProfile.*frames=100 ')){$errors+='fewer than 100 profiled draws'}
    if("$post" -match 'skipped=([1-9]\d*)'){$errors+="skipped publications=$($Matches[1])"}
    if($errors.Count){throw ($errors -join ', ')}
    'STRESS PASS'
}finally{adb -s $s shell am force-stop $pkg}
