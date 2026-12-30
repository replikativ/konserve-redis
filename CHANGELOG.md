# Changelog

All notable, user-visible changes to konserve-redis are documented here.

## Unreleased

### Security
- Redis accepts `konserve.secret/secret` and `konserve.secret/ref` for `:uri`
  and `:password`. Plain absolute URI strings and passwords still work.
  Authentication credentials stay out of Carmine's pool keys, printed stores,
  and connection diagnostics.
  Requires Konserve 0.9.417.
- **carmine 3.4.1 → 3.8.0**, which brings nippy 3.10.0. nippy before 3.10.0 can run
  attacker-chosen code when thawing crafted bytes (GHSA-3j76-gphv-mwch,
  GHSA-r257-vm5v-7wqc), and nippy 3.4.2 pulled aircompressor 0.27
  (CVE-2025-67721). konserve-redis stores konserve's bytes raw, so the stored
  format is unchanged and stores written by 0.1.30 read back as before.
- konserve 0.9.415, superv.async 0.3.56.

### Added
- **Conditional deletes (`k/dissoc` with `:expected-revision`).** The backing
  implements konserve's `PConditionalDeleteBackingStore` with a Lua script that
  compares the stored blob's header and metadata, which hold the revision, and
  deletes in one step. `konserve.gc/sweep!` uses it: a key rewritten after it was
  listed is kept, and each key with a revision is deleted on its own (a `GET` and
  an `EVAL`) instead of in a batch. Requires konserve `0.9.429`.
- **Paged key listing and native batch deletion for GC sweeps.** The Redis backing
  implements konserve's `PKeyPageBackingStore` with SCAN, so `konserve.gc/sweep!` and
  `k/key-page` read keys one bounded page at a time instead of one `KEYS *` over the
  whole database. Pages hold at most `:limit` keys (default 1000); a key may appear on
  more than one page, as SCAN allows. It also implements `PBatchDeleteBackingStore`
  (one `DEL` per 1000 keys, no values transferred), which `k/batch-dissoc` and the
  sweep use. Requires konserve `0.9.407`+.
- **Read-miss-safe reads (one GET, no EXISTS probe).** The Redis backing implements
  konserve's `PReadMissSafe` and `-read-header` throws `store-key-not-found-ex` when
  GET returns nil. On a konserve that supports the marker the redundant
  `-blob-exists?` (EXISTS) probe is dropped, so a read is one GET, and read-modify-write
  ops (`update-in` / `assoc-in` / `bassoc`) skip it too. Requires konserve `0.9.354`+.

### Changed
- `RedisStore` has no `read-cache` field any more. What a conditional operation
  read is kept with that operation (konserve's `:fence-cell`), so a rejected write
  no longer leaves the old value in memory.
- konserve `0.9.342` → `0.9.354`.
- konserve `0.9.376` → `0.9.407`.
- CI now runs the compliance suite (sync + async) against a Redis service container,
  plus a smoke load-check that catches a stale konserve pin; the release is gated on both.
