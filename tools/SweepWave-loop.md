# SweepWave handoff

Opus 5.6 manages the plan and review. Only the selected Andorra Qwen 4 35B implements changes. Keep all work in this independent project. No model substitutions, purchases, remote pushes, background global services, or changes to other projects or devices. Use project-local progress notes under evidence/opus-qwen. Do not include credentials or raw recordings.

## Start from a dedicated Herdr PowerShell pane

1. Verify Claude and Andorra access with a minimal prompt on each requested model. Stop on auth, plan or permission issues. Prepare once with tools/Prepare-SweepRelay.ps1. Never overwrite a running Relay copy. Set $R to the absolute evidence/opus-qwen/relay folder. Check HERDR_ENV and the workspace ID with herdr pane current.
2. Run node "$R/launch.mjs" start --role worker --project SweepWave --task calibration --cwd "$PWD" --workspace <workspace-id>. The local launcher uses Relay's managed worker slot for the Opus coordinator and appends LifeOS. Verify the returned ready state, model, hooks and workspace. Stop on any setup dialog.
3. Use node "$R/relay.mjs" paths <pane> for the doctor, watch, wait and contract. Run the doctor. In a separate pane start the returned watch with --no-escalation so the watchdog does not change models. Send the coordinator this file, the exact contract and a reminder to reread this file after any handoff. Monitor with the returned wait command or log. Relay manages Claude only. Qwen 4 35B uses bounded one-shot jobs in separate Herdr panes.

## Coordinator loop

Read git status and log, the progress file and the worker pane before launching anything. Reattach to unfinished work. Run one writer at a time from the repository root using tools/Invoke-SweepQwen.ps1 -Step records, then scale, then signals. Record the pane ID and active step before waiting. Keep the same Qwen 4 35B model for retries. Inspect exit status and actual diff. Never send Claude slash commands to Qwen 4 35B.

Review scope, errors, tests, gap handling, units, timing and raw data preservation. Capture specific corrections in evidence/opus-qwen/<step>-review.txt and retry at most twice for a reproducible failure. Park on access failures immediately. Run offline core tests, assembleDebug and assembleBenchmark, check git diff --check and verify results independently. For records, require multiple verified files and aggregate results outside the APK. For scale, distinguish pixel math from physical ruler measurements. For signals, check sample rates and Nyquist constraints. No clinical claims. Only test on the authorized Mason serial 253C00144B6A with the separate benchmark package if available. Log unverified checks.

Commit reviewed files explicitly per milestone. Leave unrelated changes untouched. Update evidence/opus-qwen/progress.md with commit IDs, evidence and the next action. Use the Relay blocked contract if unresolved. Only mark done after the whole queue is accepted and the final report identifies residual gaps.

Preserve device logs across all runs. Never clear any logcat buffer. Record the device start time and inspect only relevant package events since that time. Include this rule in every device handoff.
