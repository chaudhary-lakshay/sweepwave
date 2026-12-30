# Prepare a project-local copy of the installed Relay without changing global hooks.
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$source=Join-Path $HOME '.claude\relay'
$prompt=Join-Path $HOME '.claude\LIFEOS\LIFEOS_SYSTEM_PROMPT.md'
if(!(Test-Path $prompt)){throw 'LifeOS prompt missing'}
$run=Join-Path $root 'evidence\opus-qwen\relay'
New-Item -ItemType Directory -Force $run | Out-Null
$launcher=Get-Content "$source\launch.mjs" -Raw
$old="role === 'review' ? 'opus' : 'sonnet'"
if(!$launcher.Contains($old) -or !$launcher.Contains('  return a;')){throw 'Review the installed Relay version before adapting it'}
$launcher=$launcher.Replace("id.$old","id.role === 'worker' ? 'claude-opus-5-6' : (id.$old)")
$launcher=$launcher.Replace("model: $old","model: role === 'worker' ? 'claude-opus-5-6' : ($old)")
$launcher=$launcher.Replace("['--model', $old,","['--model', role === 'worker' ? 'claude-opus-5-6' : ($old),")
$launcher=$launcher.Replace('  return a;', "  if (role === 'worker') a.push('--append-system-prompt-file', join(homedir(), '.claude', 'LIFEOS', 'LIFEOS_SYSTEM_PROMPT.md'));" + [char]10 + '  return a;')
Get-ChildItem $source -Filter '*.mjs' | Where-Object { $_.Name -notmatch '\.test\.mjs$|^launch\.mjs$' } | Copy-Item -Destination $run
[IO.File]::WriteAllText("$run\launch.mjs",$launcher,[Text.UTF8Encoding]::new($false))
Push-Location $run
try {
    node --input-type=module -e "import {claudeArgs} from './launch.mjs';const a=claudeArgs({role:'worker',settingsFile:'test',name:'test'});if(a[1]!=='claude-opus-5-6'||!a.includes('--append-system-prompt-file')) process.exit(1);console.log(a.join(' '))"
    if($LASTEXITCODE){throw 'Relay argument check failed'}
} finally {Pop-Location}
