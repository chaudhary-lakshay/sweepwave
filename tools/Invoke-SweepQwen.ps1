param(
    [Parameter(Mandatory=$true)][ValidateSet('records','scale','signals')][string]$Step,
    [ValidateSet('qwen4-35b')][string]$Model='qwen4-35b',
    [switch]$DryRun
)
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$goal=@{
    records='Extend desktop ReferenceBench to multiple public MIT-BIH records. Retain single-record support. Verify hashes, lead, gain, sample rate, format and checksum before use, report per-record results, add synthetic decoder tests and reproduction docs. Never bundle recordings.'
    scale='Add opt-in time and amplitude calibration for the synthetic ECG plot. Include a reference pulse and ruler, separate horizontal and vertical scale, tests for known time and voltage intervals and explicit unverified physical scale until measured. Preserve current defaults.'
    signals='Extend synthetic filter comparisons to pleth and respiration with correct sampling rates, units, timing and visible gaps. Reject invalid frequency settings and add regression tests. Keep ECG behavior intact.'
}[$Step]
$task="Work only inside this independent SweepWave checkout. Read README.md and docs/provenance.md. $goal Use existing local dependencies and offline Gradle tests. No other agents, secrets, external uploads, credential files, unrelated repos, device actions, commits, pushes, paid actions or destructive changes. Leave a scoped diff for Opus review. Summarize tests and limitations."
$review=Join-Path $root "evidence\opus-qwen\$Step-review.txt"
if(Test-Path $review){$task+=" Read the local review notes at evidence/opus-qwen/$Step-review.txt for this step."}
if($DryRun){Write-Output "$Model / $Step / $task"; return}
Push-Location $root
try {
    & andorra.cmd --cwd $root --provider andorra --model $Model --decision off --tools coding --no-web-search --wall-time 1200000 --prompt $task
    if($LASTEXITCODE){throw "Qwen 4 35B stopped with exit $LASTEXITCODE. Inspect the pane before retrying. No model fallback."}
} finally {Pop-Location}
