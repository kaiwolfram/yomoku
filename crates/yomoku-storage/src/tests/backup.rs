use rusqlite::{backup::StepResult, types::Value};
use yomoku_core::{
    completion::PageCompletionIntent,
    document::{TextAnchor, TextOffset, TextRange},
    pagination::ReadingPosition,
    reader::{ReaderAnalysis, ReaderPage},
    statistics::{StatisticsPreferenceUpdate, StatisticsPreferences, StatisticsTimeframe},
    typography::{ReaderFontSize, ReaderLineSpacing, ReaderTypography},
    vocabulary::VocabularyStatus,
};

use super::{imports::fixture, positions::position, *};

fn rows(connection: &Connection, table: &str) -> Vec<Vec<Value>> {
    let mut statement = connection
        .prepare(&format!("SELECT * FROM {table} ORDER BY 1, 2"))
        .unwrap();
    let columns = statement.column_count();
    statement
        .query_map([], |row| {
            (0..columns).map(|column| row.get(column)).collect()
        })
        .unwrap()
        .collect::<Result<_, _>>()
        .unwrap()
}

#[test]
fn compact_wal_snapshot_restores_every_table_and_id_sequence() {
    let source = TestDatabase::new();
    let snapshot = TestDatabase::new();
    let target = TestDatabase::new();
    let mut storage = Storage::open(source.path()).unwrap();
    storage
        .connection
        .pragma_update(None, "journal_mode", "WAL")
        .unwrap();
    let EpubImportOutcome::Created(book) = storage
        .import_analyzed_epub(
            &epub_fixture::book(true, &format!("<p>{}</p><p>猫 犬</p>", "字".repeat(250))),
            "test.epub",
            10,
            fixture,
        )
        .unwrap()
    else {
        panic!("expected a new EPUB");
    };
    let id = book.document.document_id;
    let opened = storage.open_document_reader_snapshot(id).unwrap().unwrap();
    let chapter = &opened.document.chapters[1];
    let cat = chapter.text.find('猫').unwrap();
    let exact = ReadingPosition {
        source_id: chapter.source_id,
        chapter_id: chapter.chapter_id,
        offset: TextOffset::at(&chapter.text, cat + "猫".len()).unwrap(),
    };
    let marker = TextAnchor {
        source_id: chapter.source_id,
        chapter_id: chapter.chapter_id,
        range: TextRange {
            start: TextOffset::at(&chapter.text, cat).unwrap(),
            end: exact.offset,
        },
    };
    storage.save_document_reading_position(id, exact).unwrap();
    storage.save_reader_word_marker(id, marker).unwrap();
    storage.set_document_read(id, true).unwrap();

    let PasteImportOutcome::Created(deleted) = storage
        .import_analyzed_paste(&PasteText::new("猫 犬".into()).unwrap(), 20, fixture)
        .unwrap()
    else {
        panic!("expected new pasted text");
    };
    let deleted_id = deleted.document.document_id;
    let opened = storage
        .load_document_reader_snapshot(deleted_id)
        .unwrap()
        .unwrap();
    let page = ReaderPage::open_document(&opened.document).unwrap();
    let ReaderAnalysis::Available(analysis_id) = opened.analyses[0].analysis else {
        panic!("expected stored analysis");
    };
    let command = storage
        .prepare_fixture_completion(PageCompletionIntent {
            document_id: deleted_id,
            page: page.anchor,
            departing_position: page.position,
            completed_at_unix_ms: 30,
            analysis_id,
        })
        .unwrap();
    storage.record_effective_page_completion(&command).unwrap();
    let receipt_length = |connection: &Connection| {
        connection
            .query_row("SELECT page_length FROM reading_completions", [], |row| {
                row.get::<_, i64>(0)
            })
            .unwrap()
    };
    assert_eq!(receipt_length(&storage.connection), 250);
    storage.delete_document(deleted_id).unwrap();
    // This short deleted document had the same anchor under the old 500-character preset.
    storage
        .connection
        .execute_batch(
            "UPDATE reader_settings SET page_length = 500;
             UPDATE reading_completions SET page_length = 500;",
        )
        .unwrap();
    let typography = ReaderTypography {
        font_size: ReaderFontSize::Sp20,
        line_spacing: ReaderLineSpacing::Percent175,
    };
    storage.save_reader_typography(typography).unwrap();
    let statistics_preferences = storage
        .save_statistics_preferences(StatisticsPreferenceUpdate {
            timeframe: Some(StatisticsTimeframe::Today),
            hidden_statuses: Some(vec![VocabularyStatus::New, VocabularyStatus::Ignored]),
        })
        .unwrap();
    storage
        .save_anki_default_deck(Some(7.try_into().unwrap()))
        .unwrap();

    let surface = yomoku_core::vocabulary::Surface::new("猫").unwrap();
    let entry = storage.vocabulary_entry(&surface).unwrap().unwrap();
    storage
        .set_word_bookmark(&yomoku_core::vocabulary::WordBookmarkCommand {
            surface,
            expected_id: Some(entry.id),
            bookmarked: true,
            occurred_at_unix_ms: 40,
        })
        .unwrap()
        .unwrap();
    storage.create_backup_snapshot(&snapshot.path()).unwrap();
    let source_db = &storage.connection;
    for table in [
        "epub_assets",
        "reading_positions",
        "reader_word_markers",
        "reading_occurrences",
        "vocabulary_status_events",
    ] {
        assert!(!rows(source_db, table).is_empty(), "{table}");
    }
    let mut other = Storage::open(target.path()).unwrap();
    other
        .unanalyzed_fixture(&PasteText::new("Current library".into()).unwrap())
        .unwrap();
    drop(other);

    Storage::restore_backup_snapshot(&target.path(), &snapshot.path()).unwrap();
    let mut restored = Storage::open(target.path()).unwrap();
    assert_eq!(
        restored.statistics_preferences().unwrap(),
        statistics_preferences
    );
    let mut statement = source_db
        .prepare("SELECT name FROM sqlite_schema WHERE type = 'table'")
        .unwrap();
    let tables = statement
        .query_map([], |row| row.get::<_, String>(0))
        .unwrap();
    for table in tables {
        let table = table.unwrap();
        assert_eq!(
            rows(source_db, &table),
            rows(&restored.connection, &table),
            "{table}"
        );
    }
    for db in [source.path(), target.path()] {
        let mut reopened = Storage::open(db).unwrap();
        let opened = reopened.open_document_reader_snapshot(id).unwrap().unwrap();
        let page = ReaderPage::open_document(&opened.document).unwrap();
        assert_eq!(page.text.trim(), "猫 犬");
        assert_eq!(page.position, exact);
        assert_eq!(opened.word_marker, Some(marker));
        assert_eq!(opened.typography, typography);
        assert_eq!(receipt_length(&reopened.connection), 500);
        let legacy_preference: i64 = reopened
            .connection
            .query_row(
                "SELECT page_length FROM reader_settings WHERE id = 1",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(legacy_preference, 500);
    }
    let new = restored
        .unanalyzed_fixture(&PasteText::new("新しい本".into()).unwrap())
        .unwrap();
    assert!(new.document_id > deleted_id);
}

#[test]
fn old_release_snapshot_migrates_and_corrupt_candidates_leave_destination_intact() {
    let snapshot = TestDatabase::new();
    let target = TestDatabase::new();
    let mut old = Connection::open(snapshot.path()).unwrap();
    migrate(&mut old, &MIGRATIONS[..1]).unwrap();
    old.execute("UPDATE statistics_settings SET timeframe = 'last_week'", [])
        .unwrap();
    old.execute(
        "INSERT INTO vocabulary (surface, status, registered_at_unix_ms) VALUES ('犬', 'known', 1)",
        [],
    )
    .unwrap();
    drop(old);
    Storage::restore_backup_snapshot(&target.path(), &snapshot.path()).unwrap();
    let restored = Storage::open(target.path()).unwrap();
    assert_eq!(restored.schema_version().unwrap(), 5);
    assert!(
        !restored
            .vocabulary_entry(&yomoku_core::vocabulary::Surface::new("犬").unwrap())
            .unwrap()
            .unwrap()
            .bookmarked
    );
    assert_eq!(
        restored.statistics_preferences().unwrap(),
        StatisticsPreferences {
            timeframe: StatisticsTimeframe::LastWeek,
            hidden_statuses: vec![],
        }
    );
    assert_eq!(
        history(&snapshot.path()),
        [
            (1, MIGRATIONS[0].name.to_owned()),
            (2, MIGRATIONS[1].name.to_owned()),
            (3, MIGRATIONS[2].name.to_owned()),
            (4, MIGRATIONS[3].name.to_owned()),
            (5, MIGRATIONS[4].name.to_owned()),
        ]
    );
    drop(restored);

    let before = fs::read(target.path()).unwrap();
    let valid = fs::read(snapshot.path()).unwrap();
    let mutations = [
        "CREATE TRIGGER extra AFTER INSERT ON documents BEGIN DELETE FROM vocabulary; END",
        "UPDATE schema_migrations SET version = 99 WHERE version = 2",
        "DELETE FROM reader_settings",
        "INSERT INTO chapter_texts VALUES (999, 'orphan')",
    ];
    for sql in mutations {
        let connection = Connection::open(snapshot.path()).unwrap();
        connection
            .pragma_update(None, "foreign_keys", false)
            .unwrap();
        connection.execute_batch(sql).unwrap();
        drop(connection);
        assert_eq!(
            Storage::restore_backup_snapshot(&target.path(), &snapshot.path()),
            Err(BackupError::InvalidBackup),
            "{sql}"
        );
        assert_eq!(fs::read(target.path()).unwrap(), before);
        fs::write(snapshot.path(), &valid).unwrap();
    }
    fs::write(snapshot.path(), &valid[..valid.len() - 1]).unwrap();
    assert_eq!(
        Storage::restore_backup_snapshot(&target.path(), &snapshot.path()),
        Err(BackupError::InvalidBackup)
    );
    assert_eq!(fs::read(target.path()).unwrap(), before);
}

#[test]
fn invalid_reader_position_leaves_destination_library_readable() {
    let snapshot = TestDatabase::new();
    let target = TestDatabase::new();
    let mut candidate = Storage::open(snapshot.path()).unwrap();
    candidate
        .unanalyzed_fixture(&PasteText::new("最初の本".into()).unwrap())
        .unwrap();
    let book = candidate
        .unanalyzed_fixture(&PasteText::new("猫と犬".into()).unwrap())
        .unwrap();
    candidate
        .save_document_reading_position(book.document_id, position(&book, "猫".len()))
        .unwrap()
        .unwrap();
    candidate
        .connection
        .execute("UPDATE reading_positions SET byte_offset = 1", [])
        .unwrap();
    assert_eq!(candidate.list_documents().unwrap().len(), 2);
    assert!(matches!(
        candidate.load_document_reader_snapshot(book.document_id),
        Err(StorageError::InvalidDocument)
    ));
    drop(candidate);

    let mut destination = Storage::open(target.path()).unwrap();
    let original = destination
        .unanalyzed_fixture(&PasteText::new("Keep this book".into()).unwrap())
        .unwrap();
    let original_library = destination.list_documents().unwrap();
    drop(destination);

    assert_eq!(
        Storage::restore_backup_snapshot(&target.path(), &snapshot.path()),
        Err(BackupError::InvalidBackup)
    );
    let mut destination = Storage::open(target.path()).unwrap();
    assert_eq!(destination.list_documents().unwrap(), original_library);
    let restored = destination
        .load_document_reader_snapshot(original.document_id)
        .unwrap()
        .unwrap();
    assert_eq!(restored.document, original.into());
}

#[test]
fn corrupt_pinned_token_leaves_destination_library_intact() {
    let snapshot = TestDatabase::new();
    let target = TestDatabase::new();
    let mut candidate = Storage::open(snapshot.path()).unwrap();
    let EpubImportOutcome::Created(book) = candidate
        .import_analyzed_epub(
            &epub_fixture::book(false, "<p>猫 犬</p>"),
            "test.epub",
            10,
            fixture,
        )
        .unwrap()
    else {
        panic!("expected a new EPUB");
    };
    let id = book.document.document_id;
    let reader = candidate
        .load_document_reader_snapshot(id)
        .unwrap()
        .unwrap();
    let ReaderAnalysis::Available(analysis_id) = reader.analyses.last().unwrap().analysis else {
        panic!("expected stored analysis");
    };
    assert_eq!(
        candidate
            .connection
            .execute(
                "UPDATE analyzed_tokens SET start_byte = 1 WHERE analysis_id = ?1 AND token_index = 0",
                [i64::from(analysis_id)],
            )
            .unwrap(),
        1
    );
    assert!(candidate
        .load_document_reader_snapshot(id)
        .unwrap()
        .is_some());
    drop(candidate);

    let mut destination = Storage::open(target.path()).unwrap();
    let original = destination
        .unanalyzed_fixture(&PasteText::new("Keep this book".into()).unwrap())
        .unwrap();
    drop(destination);
    let before = fs::read(target.path()).unwrap();
    assert_eq!(
        Storage::restore_backup_snapshot(&target.path(), &snapshot.path()),
        Err(BackupError::InvalidBackup)
    );
    assert_eq!(fs::read(target.path()).unwrap(), before);
    let mut destination = Storage::open(target.path()).unwrap();
    let restored = destination
        .load_document_reader_snapshot(original.document_id)
        .unwrap()
        .unwrap();
    assert_eq!(restored.document, original.into());
}

#[test]
fn restored_feedback_identity_comes_from_the_backup_and_invalid_keys_are_rejected() {
    let source = TestDatabase::new();
    let target = TestDatabase::new();
    let snapshot = TestDatabase::new();
    let legacy_snapshot = TestDatabase::new();
    let storage = Storage::open(source.path()).unwrap();
    assert!(storage.load_feedback_signing_keys().unwrap().is_none());
    let keys = storage.feedback_signing_keys().unwrap();
    let public_key = keys.public_key();
    let encrypted: String = storage
        .connection
        .query_row("SELECT encrypted_nsec FROM feedback_identity", [], |row| {
            row.get(0)
        })
        .unwrap();
    assert!(encrypted.starts_with("ncryptsec1"));
    storage.create_backup_snapshot(&snapshot.path()).unwrap();
    drop(storage);
    assert_eq!(
        Storage::open(source.path())
            .unwrap()
            .feedback_signing_keys()
            .unwrap()
            .public_key(),
        public_key
    );

    let previous_key = Storage::open(target.path())
        .unwrap()
        .feedback_signing_keys()
        .unwrap()
        .public_key();
    assert_ne!(previous_key, public_key);
    Storage::restore_backup_snapshot(&target.path(), &snapshot.path()).unwrap();
    assert_eq!(
        Storage::open(target.path())
            .unwrap()
            .feedback_signing_keys()
            .unwrap()
            .public_key(),
        public_key
    );

    let invalid = Connection::open(snapshot.path()).unwrap();
    invalid
        .execute(
            "UPDATE feedback_identity SET encrypted_nsec = 'x' || substr(encrypted_nsec, 2)",
            [],
        )
        .unwrap();
    drop(invalid);
    let before = fs::read(target.path()).unwrap();
    assert_eq!(
        Storage::restore_backup_snapshot(&target.path(), &snapshot.path()),
        Err(BackupError::InvalidBackup)
    );
    assert_eq!(fs::read(target.path()).unwrap(), before);

    let mut legacy = Connection::open(legacy_snapshot.path()).unwrap();
    migrate(&mut legacy, &MIGRATIONS[..2]).unwrap();
    drop(legacy);
    Storage::restore_backup_snapshot(&target.path(), &legacy_snapshot.path()).unwrap();
    let restored = Storage::open(target.path()).unwrap();
    assert!(restored.load_feedback_signing_keys().unwrap().is_none());
    assert_ne!(
        restored.feedback_signing_keys().unwrap().public_key(),
        public_key
    );
}

#[test]
fn unfinished_sqlite_restore_rolls_back_current_data() {
    let source = TestDatabase::new();
    let target = TestDatabase::new();
    let from = Storage::open(source.path()).unwrap();
    let mut to = Storage::open(target.path()).unwrap();
    to.unanalyzed_fixture(&PasteText::new("Keep this book".into()).unwrap())
        .unwrap();
    let before = fs::read(target.path()).unwrap();
    {
        let restore = rusqlite::backup::Backup::new(&from.connection, &mut to.connection).unwrap();
        assert_eq!(restore.step(2).unwrap(), StepResult::More);
    }
    drop(to);
    assert_eq!(fs::read(target.path()).unwrap(), before);
}
