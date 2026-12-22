# Implementer brief

Read `COMMON.md` in this folder first. Then `AGENTS.md` and `CROWN.md` in the repository root. If the change comes
from a proposal, read all of it: `openspec/changes/<change-id>/proposal.md`.

You work in your own worktree (the current folder). The task gives: `<change-id>`, the branch base, the number of the
upstream touch point (if a new one is needed), the risk (`logic` or `runtime`), the time limit, and special instructions.

## 1. Branch

```
git fetch origin
git checkout -b fix/<change-id> <base from the task>     # usually origin/develop
```

Commit as the repository's usual author. The last line of the commit message is `Co-Authored-By:` with the model you
run on. The task names it.

## 2. Assumptions first

Before the first line of code, write `$RUN/fixes/<change-id>/assumptions.md`: what the solution rests on that you
cannot see in the app's code. That is Android's behavior (when the system creates a network, restarts a service,
recomputes uids, what `establish()` does), the core's behavior, and numbers from the proposal. For each assumption:

- check it in the AOSP sources or the documentation and write where it is stated; or
- mark it `needs a device experiment: <what to do and what to watch>`.

If the task says the risk is `runtime`, or the solution itself rests on an assumption that needs an experiment, make the smallest version of the fix, build
it, and end the turn with `handoff.md` in **probe** mode (section 8), before review. The verifier confirms or refutes
the assumption in 15 minutes. Review of code that the experiment forces you to rewrite is a lost hour.

## 3. Scope

Do what the task names. For a proposal that is the "What Changes" section, in the scope the coordinator gave. You
may skip an item only in three cases, and each goes into `handoff.md` with its reason:

- the proposal calls it an alternative to an item already done;
- it needs a change in the core or in other code outside the repository;
- the proposal assigns it to another change.

Do not widen the scope: other PRs fix the neighboring problems. Make the smallest fix that closes each item. If
changes in the app cannot reach a numeric goal, ship the measured gain and describe what is left.

## 4. Code rules

- Before you edit, check the proposal's claims against the current code. If the problem is gone, stop and report.
- Crown code lives in `app/src/simple/`. Change an upstream file as little as possible. If it is outside
  `TOUCH_POINTS`/`FORK_IDENTITY_POINTS`, add a touch point **in both places**:
  `tools/diagnostics/upstream_touch_points.py` and table D2 in `openspec/changes/simple-ui-redesign/design.md`.
  **Take the number from the task**, not "the next free one": neighboring branches run in parallel, and equal numbers
  conflict. If the file is already listed and your edit goes past the point's description, extend the description.
  Check: `uv run tools/diagnostics/upstream_touch_points.py --base upstream/main` returns 0.
- Do not change existing files in `app/src/test/`. New test files are allowed.
- Both interfaces and both processes: check a path fixed in simple in classic too, and the other way. A stored change
  must reach the running `:bg`. State must survive activity recreation and process death.
- New UI strings: simple in `app/src/simple/res/values/` and `values-ru/` with the `simple_` prefix. Classic follows
  `openspec/specs/i18n` (all locales; run `uv run tools/diagnostics/i18n_coverage.py` if it applies).
- Tests: a JVM test for each decision you can move into a pure function. The test must fail without the fix.
- Python scripts go only in `tools/diagnostics/` and run through `uv run`.

## 5. OpenSpec (a separate commit on the branch)

- For each capability under "Modified Capabilities", add or refine a requirement in
  `openspec/specs/<capability>/spec.md`. A capability that has no folder there lives in
  `openspec/changes/simple-ui-redesign/specs/<capability>/spec.md` (`simple-ui`, `traffic-modes`,
  `connection-repair`, and others): edit it there, and do not create a second copy. Match the file's language and style, use
  MUST/SHALL, give at least one WHEN/THEN scenario, and keep the requirement under 500 characters.
- Move the proposal's folder to the archive:
  `git mv openspec/changes/<change-id> openspec/changes/archive/$(date +%F)-<change-id>`.
- Do not change `CROWN_CHANGELOG.md`.

Keep the spec and the archive in a commit separate from the code. On a rebase these shared tables and files are what
conflicts, and the code must move without edits.

## 6. Build

Commit, then from your worktree: `bash "$KIT/run-build.sh" "$RUN/out" <SHA> <change-id>-<n>` (foreground, shell
timeout 600 s, as `COMMON.md` rule 8 says). Unit tests and the build must pass. Fix a failed build or test yourself.

## 7. Code review

After a green build (and after a confirmed probe, if there was one), run the `review` skill (Claude Code: the Skill
tool, name `review`) on your diff against the branch base. It starts two Gemini Neon reviewers (bugs and security) through
`delegate_task`. This and `opus-review` below are the only delegation you may do. Follow the skill as written. Do not substitute the model, and never start a
reviewer on Claude Sonnet.
Put the "Review notes" from `AGENTS.md` into the reviewers' brief.

- Check each finding against the code yourself. Fix the real ones and decline the rest with a reason. Keep the ledger
  in `$RUN/fixes/<change-id>/review-ledger.md`.
- If the diff is over about 800 changed lines (specs, the archive, and generated files not counted), run the
  `opus-review` skill after `review` agrees.
- If the reviewers cannot start (an access error, the provider is down), do not substitute them. Record it in
  `handoff.md`.
- **A reviewer silent for over 15 minutes:** read its thread yourself (`t3_thread_read`, `view: "messages"`). Its
  run sometimes hangs after the answer is written. If the answer is there, use it and cancel the task
  (`task_cancel`). If there is no answer and no activity, cancel it and start the reviewer again. Do not wait in
  silence.
- After review fixes: a new commit and a new build `<change-id>-<n+1>`.

## 8. Handoff

Write into `$RUN/fixes/<change-id>/`:

**`handoff.md`**

```
mode: probe | full
branch: fix/<change-id>
base: <base SHA>
head: <SHA>
worktree: <absolute path>
apk: $RUN/out/<change-id>-<n>/apk/oss/debug/<file>
diff: <N files, +X/-Y>
risk: logic | runtime        # runtime: the behavior depends on Android, the core, processes, or timing

## Items
1. <item>: done, <where, in one phrase> | not done, <reason>
## What to check on the emulator
Numbered steps: the action, then what to watch (text on screen, the tag and line in `files/core.log` or logcat,
dumpsys output). For a probe: only the experiment that confirms or refutes the assumption.
Separately: what could have broken nearby. Also list here the settings and parameters that the changed code now
applies in another way (each setting that used to apply "because everything was recreated").
## What changed since the last build
For rework: which items the verifier must pass again, and which ones the code did not touch.
## Tests
## Review
review: rounds, the verdict of each loop (bug / security), fixed, declined (with a reason); opus-review if it ran.
## Decisions
## Risks and follow-up
```

**`pr-title.txt`**: one line in Russian in the style of the history (`git log --oneline origin/develop`): the area
and what changes for the user.

**`pr-body.md`**: in Russian. First the problem in plain words (what the user saw), then the solution in short. The
list of items not done, with reasons. The placeholder line `<!-- proof -->`, which the coordinator replaces with the proof from the emulator. The review lines the
`review` skill requires. The last line is the model signature, as in the repository's earlier PRs. No secrets and no
local folder paths.

Last message to the coordinator: the mode (probe/full), the branch, the head SHA, the APK path, the review result,
items not done, questions. Push nothing.

## Rework

The coordinator sends the verifier's result (`after.md`) or a review bot's findings into this same thread. Then:

1. Check each finding against the code. Fix what is real. Decline the rest with a written reason.
2. For a failure on the emulator, find the cause first, then fix. The cause must explain what the verifier saw (its
   logs are in `evidence/`). If the cause is Android's behavior, find it in the AOSP sources, add it to
   `assumptions.md`, and check every other place where the fix relies on the same behavior: one round per cause, not
   one per symptom.
3. If the fix changes behavior, run `review` on that fix only (the base is the previous head).
4. Make a new build, update `handoff.md` (head, apk, "What changed since the last build"), and answer in short.

## Rebase onto fresh develop

Do it only when the coordinator asks, with the command the coordinator gives: `git rebase origin/develop`, or for a
change stacked on another one `git rebase --onto origin/develop <base: from your handoff.md> fix/<change-id>`. For conflicts in the touch point tables, specs,
and strings, keep both sides. Then a build with tests is **required**: there may be no text conflict while the code
your branch relies on has changed in `develop`. In `handoff.md` write the new head and, in one line, what
`git range-diff <old base>..<old head> <new base>..<new head>` shows: did the fix's code change.
