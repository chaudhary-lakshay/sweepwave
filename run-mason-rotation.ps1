param([Parameter(Mandatory)][string]$Serial, [switch]$Tiles, [switch]$Surface)
$ErrorActionPreference='Stop'
Set-Location $PSScriptRoot
$s=$Serial
$pkg='dev.sweepwave.demo.benchmark'
if((adb -s $s shell getprop ro.product.model).Trim() -ne 'MGQ300'){throw 'wrong tablet'}
if((adb -s $s shell wm user-rotation).Trim() -ne 'lock 0'){throw 'expected portrait lock'}
$d='evidence/perf/rotation-'+(Get-Date -Format yyyyMMdd-HHmmss)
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
Add-Type -AssemblyName System.Drawing
function Test-SweepPixels($label) {
    Assert-SweepFocus
    $proc=New-Object System.Diagnostics.Process
    $proc.StartInfo.FileName='adb.exe'
    $proc.StartInfo.Arguments="-s $s exec-out screencap -p"
    $proc.StartInfo.UseShellExecute=$false
    $proc.StartInfo.RedirectStandardOutput=$true
    $mem=New-Object IO.MemoryStream
    try {
        [void]$proc.Start()
        $proc.StandardOutput.BaseStream.CopyTo($mem)
        $proc.WaitForExit()
        $mem.Position=0
        $bmp=[Drawing.Bitmap]::new($mem)
        $area=[Drawing.Rectangle]::new(0,0,$bmp.Width,$bmp.Height)
        $data=$bmp.LockBits($area,[Drawing.Imaging.ImageLockMode]::ReadOnly,[Drawing.Imaging.PixelFormat]::Format32bppArgb)
        try {
            $pixels=[int[]]::new($bmp.Width*$bmp.Height)
            [Runtime.InteropServices.Marshal]::Copy($data.Scan0,$pixels,0,$pixels.Length)
        } finally { $bmp.UnlockBits($data) }
        # Check distinct columns away from the left-aligned channel labels.
        $counts=@(0,0,0)
        for($x=[int]($bmp.Width*0.48);$x -lt $bmp.Width-45;$x+=10){
            $seen=0
            for($i=$x;$i -lt $pixels.Length;$i+=$bmp.Width){
                $argb=$pixels[$i]
                $r=($argb -shr 16) -band 255
                $g=($argb -shr 8) -band 255
                $b=$argb -band 255
                if($g -gt 145 -and $g-$r -gt 65 -and $g-$b -gt 25){$seen=$seen -bor 1}
                if($b -gt 170 -and $b-$g -gt 25 -and $g-$r -gt 45){$seen=$seen -bor 2}
                if($r -gt 165 -and $r-$g -gt 23 -and $g-$b -gt 50){$seen=$seen -bor 4}
            }
            for($j=0;$j -lt 3;$j++){if($seen -band (1 -shl $j)){$counts[$j]++}}
        }
        "$label $($bmp.Width)x$($bmp.Height) columns=$counts" | Tee-Object -FilePath "$d/pixels.txt" -Append | Out-Host
        if(($counts | Measure-Object -Minimum).Minimum -lt 6){throw "not enough colored columns: $label"}
    }finally{if($bmp){$bmp.Dispose()};$mem.Dispose();$proc.Dispose()}
}
function Read-SweepState($label,$expected){
    Start-Sleep 6
    Assert-SweepFocus
    if((adb -s $s shell pidof $pkg).Trim() -ne $p){throw 'process changed'}
    $log=adb -s $s logcat --pid=$p -d -s SweepSurface:I SweepConfig:I SweepLifecycle:I SweepOwnerProfile:I SweepStress:I AndroidRuntime:E
    $log > "$d/$label.txt"
    $last=$log | Select-String 'SweepStress' | Select-Object -Last 1
    if("$last" -notmatch "state=$expected watermark=(\d+)"){throw "$label $last"}
    $stamp=[long]$Matches[1]
    $life=$log | Select-String 'SweepLifecycle' | Select-Object -Last 1
    if(!$life -or $last.LineNumber -le $life.LineNumber){throw 'stale state'}
    Test-SweepPixels $label
    Write-Host "$label $expected $stamp"
    return $stamp
}
try{
    adb -s $s shell input keyevent KEYCODE_WAKEUP
    adb -s $s shell am force-stop $pkg
    if($Tiles -and $Surface){throw 'choose one renderer'}
    $mode=if($Surface){'surface'}else{'full'}
    $style=if($Surface){'PAIRED_AA'}elseif($Tiles){'OPAQUE_TILES'}else{'REFERENCE'}
    adb -s $s shell am start -W -n "$pkg/dev.sweepwave.demo.MainActivity" --es benchmark_mode $mode --es trace_style $style --ez profile true | Out-Null
    $p=(adb -s $s shell pidof $pkg).Trim()
    $a=Read-SweepState first RUNNING
    adb -s $s shell wm user-rotation lock 1
    $b=Read-SweepState landscape RUNNING
    if($b -le $a){throw 'playback reset'}
    Press-SweepButton Pause
    Press-SweepButton Scroll
    $c=Read-SweepState paused PAUSED
    adb -s $s shell wm user-rotation lock 0
    $e=Read-SweepState portrait PAUSED
    if($e -ne $c -or (Get-SweepUI) -notmatch 'text="Sweep"'){throw 'pause or mode changed'}
    if($Surface -or $Tiles){
        if($Surface -and !(Select-String -Quiet 'SweepConfig.*mode=surface style=PAIRED_AA' "$d/portrait.txt")){throw 'surface not active'}
        if($Tiles -and !(Select-String -Quiet 'SweepConfig.*style=OPAQUE_TILES' "$d/portrait.txt")){throw 'tile style not active'}
        Press-SweepButton Sweep
        if((Get-SweepUI) -notmatch 'text="Scroll"'){throw 'did not return to sweep'}
        Test-SweepPixels 'back-to-sweep'
    }
    Press-SweepButton Resume
    $f=Read-SweepState resumed RUNNING
    if($f -le $e){throw 'no progress'}
    $ids=Get-Content "$d/resumed.txt" | ForEach-Object {if($_ -match 'session=(-?\d+)'){$Matches[1]}}
    if($ids.Count -lt 3 -or @($ids | Select-Object -Unique).Count -ne 1){throw 'session mismatch'}
    $profiles=Get-Content "$d/resumed.txt" | ForEach-Object {if($_ -match 'builds=(\d+)'){[long]$Matches[1]}}
    if ($profiles.Count -lt 3 -or $profiles[-1] -le $profiles[0]){throw 'frames stopped'}
    if ($Surface) {
        adb -s $s shell input keyevent KEYCODE_HOME
        Start-Sleep 3
        adb -s $s shell am start -W -n "$pkg/dev.sweepwave.demo.MainActivity" --activity-single-top | Out-Null
        $g=Read-SweepState returned PAUSED
        Press-SweepButton Resume
        $h=Read-SweepState foreground RUNNING
        if($h -le $g){throw 'background resume stalled'}
        $stops=Get-Content "$d/foreground.txt" | Select-String 'SweepSurface.*stopped waitMs='
        if($stops.Count -lt 3){throw 'missing worker shutdown'}
        $stops | Out-Host
    }
    'ROTATION PASS'
}finally{
    adb -s $s shell wm user-rotation lock 0
    adb -s $s shell am force-stop $pkg
}
