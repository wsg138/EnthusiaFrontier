# Region reclaim performance and data-safety gate

Use two disposable copies of the same world and candidate ledger, never the live SMP. Keep the runtime, cleanup settings and player/chunk load the same. Enable physical reclaim for both runs and use a realistically large region directory. Do not use an external writer against a live server's storage.

1. Fixture cases: empty unchanged MCA; occupied MCA; external `.mcc` sidecar; alternative region container; and a candidate changed by a normal server load/save after inspection but before reclaim. Include a blocker in an entity or POI store to verify that an earlier store is retained too. The alternative format can trip the configured fail-closed latch; test that case separately or last.
2. Capture both baseline and candidate using `spark profiler start --only-ticks-over 50` and `spark profiler stop --save-to-file`. Use the same duration and load. Include tick totals, counts over 50 ms, and the corresponding server-thread stacks for both.
3. Retain the `FRONTIER_CLEANUP_AUDIT stage=region` lines and before/after directory listings or hashes. A run with no real candidate processing is not a pass. Only an unchanged empty candidate should unlink. A candidate with an active load or changed files must defer; if safe after a fresh observation, it can be reconsidered on a later scan.
4. Confirm `hasAlternativeContainer` and `externalChunkSidecars` no longer appear in the scheduled reclaim path on the server thread and that slow tick frequency improves. The existing real-Paper restart harness is a separate correctness check; it does not replace this comparison.

A successful unlink changes the directory itself. Other queued observations of that directory then defer until a new background scan, rather than rebasing old absence assumptions onto a new directory state. A successful unlink with backlog schedules one coalesced, physical-only refresh after the metadata settles and the old queue drains. A constantly changing directory can defer reclaim; that is safer than using stale directory contents. This feature assumes normal Paper/Moonrise ownership of the world directories and reliable local filesystem metadata.

## Isolated restart harness

`tools/run_paper_reclaim_acceptance.py` starts two Paper processes for its synthetic restart check. Pass a **new, nonexistent** `--server-dir` under an existing scratch parent. Every existing target (even an empty directory or a symlink) is refused before configuration or startup. For a rerun, choose a fresh sibling; do not clear an existing target. Never point this launcher at a shared TEST or live server root. The shared TEST performance gate above is separate.
