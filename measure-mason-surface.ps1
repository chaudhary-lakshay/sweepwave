param([Parameter(Mandatory)][string]$Directory)
$ErrorActionPreference='Stop'
function Get-Percentile($values,$fraction){
    $a=@($values | Sort-Object)
    if(!$a.Count){throw 'empty timing data'}
    [math]::Round($a[[math]::Ceiling($a.Count*$fraction)-1],2)
}
foreach($n in 'view','surface','surface2','view2'){
    $d=$Directory
    if(!(Test-Path "$d/$n-profile.txt")){continue}
    $surface=$n.StartsWith('surface')
    $layers=@(Get-Content "$d/$n-layers.txt")
    $pattern=if($surface){'^SurfaceView\[.*\]\(BLAST\)#'}else{'^dev\.sweepwave\.demo\.benchmark/.*MainActivity#'}
    $match=@($layers | Where-Object {$_ -match $pattern})
    if($match.Count -ne 1){throw "$n layer missing or ambiguous"}
    $index=[array]::IndexOf($layers,$match[0])
    $present=@(Get-Content "$d/$n-latency-$index.txt" | ForEach-Object {
        if($_ -match '^\s*\d+\s+(\d+)\s+\d+'){
            $v=[long]$Matches[1]
            if($v -gt 0 -and $v -lt [long]::MaxValue){$v}
        }
    })
    if($present.Count -lt 50){throw "$n insufficient presentation data"}
    $gaps=for($i=1;$i -lt $present.Count;$i++){
        ($present[$i]-$present[$i-1])/1e6
    }
    $log=Get-Content "$d/$n-profile.txt"
    $gfx=Get-Content "$d/$n-gfx.txt"
    $p95='-'
    $work=@{}
    $skipped='-'
    if($surface){
        $times=@($log | ForEach-Object {
            if($_ -match 'posts=(\d+) skipped=(\d+).*ageUs=(\d+)' -and [int]$Matches[1] -gt 100){[int]$Matches[3]/1000}
        })
        $p95=Get-Percentile $times .95
        foreach($field in 'lockUs','drawUs','postUs','workUs') {
            $samples=@($log | ForEach-Object {
                if($_ -match "posts=(\d+).* $field=(\d+)" -and [int]$Matches[1] -gt 100){[int]$Matches[2]/1000}
            })
            if($samples.Count){$work[$field]=Get-Percentile $samples .95}
        }
        $last=$log | Select-String 'SweepSurface.*posts=' | Select-Object -Last 1
        if("$last" -match 'skipped=(\d+)'){$skipped=$Matches[1]}
    }
    [pscustomobject]@{
        Case=$n
        LayerSamples=$present.Count
        GapMedianMs=Get-Percentile $gaps .50
        GapP95Ms=Get-Percentile $gaps .95
        MaxGapMs=Get-Percentile $gaps 1
        Over150ms=@($gaps | Where-Object {$_ -gt 150}).Count
        PublishToPostP95ms=$p95
        LockP95Ms=$work['lockUs']
        DrawP95Ms=$work['drawUs']
        PostP95Ms=$work['postUs']
        WorkP95Ms=$work['workUs']
        Skipped=$skipped
        GfxJank=($gfx -match '^Janky frames:') -join ' '
        PSS=([regex]::Match((Get-Content "$d/$n-memory.txt" -Raw),'TOTAL PSS:\s+(\d+)')).Groups[1].Value
    }
}
