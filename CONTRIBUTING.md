# Contributing

## Before you merge

A merge into the default branch goes straight to the public site, and the server is set up and updated from it too. So merge only when every check has finished and passed.

Look right before you merge, on the exact commit you are about to merge. There are two lists, and both have to be green:

1. Every check on that commit:

   ```bash
   R=mbaliga/migrant-construction-workers-digitization
   gh api "repos/$R/commits/COMMIT/check-runs?per_page=100" \
     -q '.check_runs[] | [.name, .status, .conclusion] | @tsv'
   ```

2. The newest run of every workflow on the branch:

   ```bash
   gh api "repos/$R/actions/runs?branch=BRANCH&per_page=100" \
     -q '.workflow_runs | group_by([.workflow_id, .event])[] | max_by(.run_number) | [.name, .event, .head_sha[:7], .status, .conclusion] | @tsv'
   ```

The second list matters because most workflows run only when files they care about change. A check can fail on one commit, not run on the next, and so be missing from the first list while it is still broken.

- `queued`, `in_progress` and `cancelled` are not a pass. Wait, or run it again.
- Merge with the commit you checked (`-f sha=COMMIT`), so a later push cannot slip in.
- One exception: `Workers Builds: ankita-support`, Cloudflare's preview build, fails on every branch until preview builds are turned off in Cloudflare. On the default branch itself it has to pass.
- Never skip or weaken a test to get a green check.

## What never goes into this repository

It is public. Keep out passwords, keys, keystores, and anything from a real worker's record. Tests and examples use made-up people.
