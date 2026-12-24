# Data model

The current schema is version **5** and has **27 application tables** plus
SQLite's internal `sqlite_sequence` table. The journal records
[`0001_release_initial_schema`](../crates/yomoku-storage/migrations/0001_release_initial_schema.sql),
[`0002_statistics_today`](../crates/yomoku-storage/migrations/0002_statistics_today.sql),
[`0003_feedback_identity`](../crates/yomoku-storage/migrations/0003_feedback_identity.sql),
[`0004_word_bookmarks`](../crates/yomoku-storage/migrations/0004_word_bookmarks.sql), and
[`0005_statistics_status_visibility`](../crates/yomoku-storage/migrations/0005_statistics_status_visibility.sql).

| Area | Tables |
| --- | --- |
| Content | `sources`, `chapters`, `documents`, `chapter_texts`, `paste_content_hashes`, `imported_files`, `epub_documents`, `epub_chapters`, `epub_spans`, `epub_assets`, `epub_inline_images` |
| Analysis and vocabulary | `chapter_analyses`, `analyzed_tokens`, `vocabulary`, `vocabulary_status_events` |
| Progress and history | `reading_positions`, `reader_word_markers`, `library_read_clock`, `completion_commands`, `reading_completions`, `completion_analyses`, `reading_occurrences` |
| Settings and schema | `reader_settings`, `anki_settings`, `statistics_settings`, `feedback_identity`, `schema_migrations` |

## Initialization and compatibility

The small migration runner opens an immediate transaction, reads the journal and
applies missing migrations in order. Concurrent opens serialize. Foreign keys are
enabled on every repository connection. Unknown, future and pre-release development
journals produce the incompatible-database error and leave the database intact.

The initial schema indexes vocabulary by registration time and ID, and EPUB
inline images by document ID and asset path.

`reader_word_markers` stores one live document’s selected chapter and half-open
UTF-8 byte range. The reader snapshot loads it independently of the reading position.
Accepting a selection replaces the row before dictionary lookup. Deleting the
document cascades to its marker.

## Content and analysis

A live document owns one source and ordered canonical chapter text. File imports
retain the input SHA-256 for duplicate detection and discard the input bytes.
TXT/SRT retain the selected encoding and a digest of the canonical UTF-8 text.
EPUB retains ordered spine chapters, formatting, and extracted image assets.
Pastes use a digest of their exact text. Duplicate imports preserve existing
title, status and progress.
Deletion removes live content while preserving supported historical provenance.
Only individually confirmed document deletion is exposed in the app. Vocabulary
rows open word sheets with individual status controls; there is no bulk action.

SRT cue parsing is transient: canonical text preserves blank-line separators.
EPUB stores heading/emphasis/strong and HTTP(S) link spans. Internal and unsupported
links contribute visible text without annotation rows. Recognized EPUB/Aozora reading
annotations are discarded while preserving their base text; no ruby metadata is stored.

Offsets are UTF-8 byte positions at scalar boundaries, never UTF-16 indices.
Analysis headers retain engine/dictionary profile and A/B/C mode; indexed tokens
retain exact surface, anchor, classification, reading and dictionary form. The
reader uses stored Mode C analysis. New imports use policy v7. Reader dictionary
lookups can generate A/B components for v6 and v7 books while preserving saved
boundaries and reading history.
Import refinement and Vocabulary lookup use the current raw Sudachi profile.
Bundled dictionaries live outside the user database and remain read-only.

Vocabulary uses exact surface identity. Imports register previously unseen Japanese
surfaces without changing existing status. Explicit status history supports the
five statuses. Deleting vocabulary removes its events/occurrences without causing
existing books to register it again. There are no custom dictionary records.

Migration 4 adds a checked boolean `vocabulary.bookmarked` column defaulting
to false and a partial surface index for bookmarked entries. Explicit bookmarking
can register an absent exact surface as New and sets the flag in the same transaction.
Flag changes preserve existing status and reading events. Old databases and backups
migrate with all existing words unbookmarked.

## Library read status

`documents.read_override` is nullable. The effective Library status uses the
override when present and otherwise inherits `documents.finished_at_least_once`.
New books start with a NULL override. Manual marking updates only the override on
the live document. The permanent finish marker still
governs whether opening the reader resets the position to page one.

## Completion

`prepare_effective_page_completion` validates the rendered page and allocates an ID
in `completion_commands` with a 32-byte SHA-256 fingerprint covering the page
command, Mode C analysis provenance and accepted occurrences. The frozen command
lives in the native session.

`commit_effective_page_completion` verifies the pending fingerprint and clears it
in the transaction that writes `reading_completions`, `completion_analyses`,
occurrences, New-to-Known transitions, and progress. On the final page it also sets
the finish marker and clears the Library read override. A retry of
a committed command matches its ID, page, departing position, page length,
timestamp and analysis provenance against the receipt. A replay preserves later
manual read changes and also works after content deletion. A deliberate reread
uses a new command ID and counts again. Statistics and Vocabulary query
committed history directly.
Previous updates the reading position without recording completion. No reading
durations or pending-time state are persisted.

## Settings

The singleton reader settings default to 16 sp font and 150% line spacing.
Saved typography preferences survive reopening. Logical pagination uses a fixed
250-character target. The legacy page-length preference column is retained for
backup compatibility. New completion receipts record 250 and historical
receipts retain their original page length.
Library read recency uses a persisted monotonic sequence.

The entire Anki database state is:

```sql
CREATE TABLE anki_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    default_deck_id INTEGER CHECK (default_deck_id > 0)
) STRICT;
INSERT INTO anki_settings VALUES (1, NULL);
```

The saved deck is a preference, not proof of availability in the current collection.
Prepared notes, duplicate results and active provider ownership are transient.
New AnkiDroid note insertions include `yomoku` in the provider’s space-separated
`tags` value; existing duplicate notes are never retagged.
There are no submission/model-creation journals, export history or startup replay.

## Statistics preference

The required `statistics_settings` singleton (`id = 1`) stores a timeframe of
`today`, `last_week`, `last_month`, `last_quarter`, `last_year`, or `all_time`.
Migration 2 extends the constraint to allow `today` and copies the saved preference.
New databases default to `all_time`, and existing databases and backups retain
their saved preference. All-time grouping is calculated per query. Native typed
read/save effects share the SQLite FIFO; one preference request runs at a time,
coalescing later selections even after navigation. Statistics Retry retries failed
preference operations. Missing or invalid settings are errors and are never repaired.

Migration 5 adds `hidden_status_mask`. Bits 0 through 4 correspond to New,
Learning, Familiar, Known, and Ignored. Zero is the default and shows all five
statuses. The mask applies to all timeframes and is included in manual backups.

The `last_quarter` value selects the rolling three-month interval.
The `today` value is displayed as Last 24h and selects a rolling 24-hour interval grouped by UTC hour using
the existing millisecond reading and vocabulary history.
