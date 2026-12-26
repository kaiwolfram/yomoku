# Architecture

The [product specification](PRODUCT_SPEC.md) defines behavior. Yomoku has one
production reader and a versioned release schema.

## Ownership

| Component | Responsibility |
| --- | --- |
| Kotlin/Compose | Rendering, lifecycle, file descriptors, permissions, AnkiDroid ContentResolver and browser intents |
| `yomoku-core` | Pure Crux model/events, pagination, dictionary projection, vocabulary rules and in-memory operation ownership |
| `yomoku-runtime` | EffectRouter, lazy analyzer/dictionary loaders and one FIFO SQLite/analysis worker |
| `yomoku-storage` | SQLite repositories, atomic imports/completions and schema runner |
| `yomoku-analysis` / `yomoku-import` | Sudachi adapter and pure EPUB/TXT/SRT parsing |
| `yomoku-ffi` | Narrow typed Crux/BoltFFI interface and generated Kotlin codecs |

Core has no SQL or platform I/O. `YomokuBridge::new` and `effect_router` require
both dictionary loaders; imports always analyze atomically. There is no text-only
fallback or alternative reader constructor. Full and word dictionaries load lazily
on the worker. New imports validate and deduplicate before loading both assets,
before the write transaction. Android verifies immutable bundled assets before providing them.
The Android publisher can verify the word/name index on an I/O dispatcher once
a foreground reader page has tappable words. The first worker request shares that
verification and consumes its result. A failed preparation and subsequent index
reopens use normal verification. Only the FIFO opens SQLite. Lifecycle background
events release Full after queued work, without eager reload.

## Production reader

`Model::default()` owns an `EffectiveReaderSession`. Stored Mode C analysis is
the reader's segmentation. For new imports the version-3 adapter joins conjugated
verb/adjective and copula endings and allowlisted non-independent helper chains.
The worker then retains dictionary-backed C tokens or uses dictionary-backed B/A
components only when they cover the complete source span. Payload-free membership
checks are cached within each import. The stored profile identifies the import
policy and pinned JMdict/JMnedict index, in addition to Sudachi. Dictionary errors
roll back the entire import; existing C snapshots remain immutable. Raw A/B
components still honor version-1, version-2 and current import profiles with the
unchanged pinned Sudachi dictionary. A/B analyses remain available for dictionary components;
they do not select another reader. The native session retains chapter data and
validates each page. The shell receives a compact page and revision identity;
selections contain that identity and a segment index. Stale callbacks cannot attach
to a later page or session. UTF-8 anchors remain canonical; Compose validates and
converts only displayed ranges to UTF-16, including crossing tokens.

Dictionary lookup uses bundled JMdict/JMnedict only. Empty results show the
existing no-match state. There is no custom-entry editor, fallback or export.
Status changes commit through the worker and update repeated surfaces globally.
Storage retains one fully validated word selection for status saves. Reuse requires
the exact page/segmentation key and segment index, unchanged SQLite local change,
external data and schema revisions, and a live exact-surface vocabulary ID check
inside the immediate write transaction. Expected status/history writes retain the
validation; other changes and failed writes discard it and require full validation.
Shared text styling, links and images remain independent of word
selection. Whole-document payloads are not part of the live view.

Preparation validates the rendered page, reserves a command ID and saves a SHA-256
fingerprint of the completion command, Mode C provenance and accepted occurrences.
The native session retains the command for retries. Commit verifies and clears the
fingerprint in the transaction that records history, status changes, progress and
finish state. Storage acknowledges committed retries from the receipt even after
document deletion. Explicit rereads use new commands and count again. Previous
moves position without counting.
Reading durations are not collected or persisted.

The worker uses whole-document snapshot/open/position operations and effective
page/word lookups. The reader renders canonical base text only. EPUB reader
projections contain canonical text, annotations and image metadata, separately
from extracted image payloads. Lazy A/B analysis requests canonical
chapter text directly rather than a whole-document snapshot.

The core and storage retain page anchors for the open document using the fixed 250-character target.
Storage shares the active chapter's validated Mode C segmentation across page,
word and completion operations. After saving the marker, the worker reads live
word data and frequency-ranked definitions. A multi-character tap without cached
A/B snapshots, or a verb ranking that needs a cold analyzer, publishes definitions
before a second FIFO request. That request revalidates the selection and returns
parts and the verb preference only. Both stages share a sheet revision. A failed
second stage retains the definitions for explicit retry. Warm lookups finish in
one request. Ordered spans bound token projection to the visible page or selected
word. Status and encounters are read from the current database transaction.

Storage validates the document after canonical content writes and invalidates
chapter analyses after relevant local writes. Rollbacks, schema changes and
external commits also invalidate the cached revision. The same checks cover
trigger writes and EPUB binary digests. Cold opens verify binary bytes from
borrowed SQLite rows. Explicit image and cover reads independently hash their
requested bytes. The connection tracks row changes with the
[SQLite update hook](https://sqlite.org/c3ref/update_hook.html).

Completion preparation uses the retained anchors and active segmentation. A new
commit returns the document validated in its write transaction with saved progress
and finish state. An exact retry or an intervening content change requires a fresh
validated document read after the receipt is committed.

| Operation | Production API |
| --- | --- |
| Snapshot / explicit entry | `load_document_reader_snapshot` / `open_document_reader_snapshot` |
| Position | `save_document_reading_position` |
| Page / selected word | `load_effective_reader_tokens` / `load_effective_reader_word` |
| Completion | `prepare_effective_page_completion` / `commit_effective_page_completion` |

## AnkiDroid

Settings persists only the default deck. Prepared fields, current duplicate queries,
setup observations and active operation ownership live in memory. A typed provider
effect consumes a Ready invocation once; attempt/allocation identity rejects repeated
taps and stale callbacks. No SQLite begin/finish transaction surrounds external writes.
Queries refresh on dictionary lookup, return to the app and immediately before
insertion. Read-only observations can refresh from a validated selection during
reader I/O; explicit insertion still requires the reader mutation gates. Failed/incomplete queries remain errors. Every write revalidates provider
permission, deck and model. Existing-note buttons use fresh verified note IDs.

An interruption can leave a partial external write. A later explicit retry starts
with fresh queries; startup never replays a write. There is no durable export log,
reconciliation protocol or cross-process exactly-once promise. Compatible existing
models can be reused; incompatible/partial same-name models are never overwritten.
See [ANKIDROID_API.md](ANKIDROID_API.md) for provider details.

## Persistence and builds

The [data model](DATA_MODEL.md) contains 25 application tables. The initial schema
includes the Statistics preference. A transactional migration runner/journal remains
for future releases; historical development files are rejected without clearing them. Bundled dictionaries are separate read-only assets.

Gradle debug/release variants select matching Rust profiles and separate generated
outputs. Native generation tasks serialize and use a cross-process lock because
BoltFFI metadata expansion shares Cargo artifacts. Release includes both supported
ABIs and excludes debug probes. See [DEVELOPMENT.md](DEVELOPMENT.md).

Manual backups contain a compact snapshot of the full user database. The Android
shell streams a versioned file through the system document picker. Snapshot,
validation, migration, and transactional replacement share the native storage
queue. After restore, the shell starts a fresh core session. Android cloud
backup and device transfer exclude the app’s data.
