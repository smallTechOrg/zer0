# Build notes (harness-friction journal)

Journal of friction met while building SMA-191 (Zer0 in Slack as a teammate) with the zero-shot harness.

- 2026-12-10 19:04 IST: run start. Branch feature/zer0-slack-teammate-20261210-1904-v0.1 from main. Add-a-capability
  build on an existing spec (Phases 1-5 done); new Phases 6-9. Root session owns deploy and the human gate.
- 2026-12-10 (during DESIGN): model decision changed mid-build by the user (binding, overrides the brief). Default
  model is now claude-haiku-5-5 for everything (answers and background work); claude-sonnet-5-5 optional for
  higher-level / multi-step reasoning; Opus allowed. Anthropic only, via router0, runtime-selectable. The spec-writer
  was already running with the old default (Sonnet), so the change is applied in a follow-up spec pass. Friction: no
  way to redirect a running sub-agent; the correction costs a second pass.
- 2026-12-10 (during DESIGN): coordinator instruction: the user is away and approved building Phases 6-9 back to back
  on this branch/PR without human gates between phases; each phase still gets its full real gate (tests + live
  scenario tests via router0 + boot gate + migration check) and its own commit + push. Never merge/deploy/run
  workflows. Cross-repo needs are listed in the handoff with exact contracts; Zer0's side degrades gracefully.
- Phase 6: shared working tree + parallel generators means concurrent Maven runs clash on target/; worked around with a
  mkdir-lock wrapper (scratchpad mvn-locked.sh). Generators saw transient failures from each other's half-done files.
- Phase 6 gate VERIFIED first time (280 tests, live 9/9 on claude-haiku-5-5). Auditor nits carried into Phase 7.
- Phase 7: spec assumed tool names (copy_google_file, create_google_doc) that tools0 does not have; it already offers
  drive_copy_file / drive_create_file by file_id. Caught by reading tools0's spec before building; a corrective spec
  pass was needed. Lesson: the spec-writer should read sibling repos' MCP tool lists before naming cross-repo tools.
- Phase 7: live checks caught three prompt bugs the scripted tests could not (ask-for-title instead of search; opening
  every link before copying; dropping the "can't open links" line). Real-model gates earn their cost.
- Phase 7: deploy/deploy.sh still pinned Sonnet as the production default; found by grepping deploy config, not by
  any gate. Gates do not cover deploy defaults.
- 5-hour usage limit hit mid Phase 7 audit; resumed after reset with at most 2 sub-agents in parallel.
- ~22:55-23:02 IST: the root session ran the Phase 6 gate in another worktree against the same zer0_test database;
  test failures in that window may be DB clashes, not code. Root now uses zer0_test_root. Friction: parallel
  worktrees share one test DB by default.
- Phase 8: the auditor caught a prompt-injection escape (only the exact </background> was defused) and a user-test
  step that could not work (open asks had raw ts, no thread link). Both were invisible to the generators' own green
  tests. Independent review keeps paying for itself.
- Phase 8: oneShot's 1000-token cap silently truncated real briefs (MAX_TOKENS); only the live check showed it.
- Root session verified Phases 6-8, merged PR #33 (e9f551e) and deployed to production (Haiku). Branch fast-forwarded
  to origin/main; Phase 9 goes to a new PR. Friction: a merged PR mid-build means the "one PR per build" model
  splits; the handoff must name both PRs.
- Second usage-limit cut-off during Phase 9: the wiring generator and the spec pass both died before writing a file,
  so all their work was lost and they were re-run. Friction: sub-agents should write files early so a cut-off keeps
  partial progress.
- Phase 9: the auditor caught Slack mrkdwn injection in nudges/roundups (tool titles pasted unescaped: <!channel>
  pings, forged links). Generators' tests were green; the security review found it.
- 2026-12-11: Phase 9 gate VERIFIED (416 tests; live manners 9/9, proactive 3/3 on claude-haiku-5-5). New PR because
  PR #33 was merged by the root session mid-build.
