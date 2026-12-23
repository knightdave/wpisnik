# CI time budget

Changes must keep hosted pull request CI under 10 minutes of wall time, measured from workflow run creation until the required `check` job finishes. This includes queueing and setup; it is not a per-job limit.

Before merging a change that affects CI duration, verify the elapsed time on a hosted PR run. If it exceeds the budget, fix the regression without skipping tests, weakening isolation, or bypassing release guards.

The `device` jobs test the emulator scripts. In a pull request they skip that work, and still succeed, when none of the files they read has changed. Every push runs it.

GitHub protects `main`: nothing merges before the `check` job succeeds, and force pushes and deletion are refused.
