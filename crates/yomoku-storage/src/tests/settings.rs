use yomoku_core::{document::PasteText, pagination::PageLength};

use yomoku_core::{
    statistics::{StatisticsPreferenceUpdate, StatisticsPreferences, StatisticsTimeframe},
    vocabulary::VocabularyStatus,
};

use super::*;

fn save_timeframe(
    storage: &mut Storage,
    timeframe: StatisticsTimeframe,
) -> Result<StatisticsTimeframe, StorageError> {
    storage
        .save_statistics_preferences(StatisticsPreferenceUpdate {
            timeframe: Some(timeframe),
            hidden_statuses: None,
        })
        .map(|preferences| preferences.timeframe)
}

#[test]
fn fresh_reader_page_length_defaults_to_250_and_reopens_unchanged() {
    let database = TestDatabase::new();
    let storage = Storage::open(database.path()).unwrap();
    assert_eq!(PageLength::default(), PageLength::Characters250);
    assert_eq!(storage.page_length().unwrap(), PageLength::Characters250);
    drop(storage);
    assert_eq!(
        Storage::open(database.path())
            .unwrap()
            .page_length()
            .unwrap(),
        PageLength::Characters250
    );
}

#[test]
fn every_preset_is_global_durable_and_does_not_change_documents_or_positions() {
    let database = TestDatabase::new();
    let mut storage = Storage::open(database.path()).unwrap();
    let document = storage
        .unanalyzed_fixture(&PasteText::new("𠮷本文".into()).unwrap())
        .unwrap();
    let position = yomoku_core::pagination::ReadingPosition {
        source_id: document.chapter.source_id,
        chapter_id: document.chapter.chapter_id,
        offset: yomoku_core::document::TextOffset::at(&document.chapter.text, 4).unwrap(),
    };
    let expected = storage
        .save_document_reading_position(document.document_id, position)
        .map(|value| value.map(crate::tests::as_paste))
        .unwrap();
    for length in PageLength::ALL {
        assert_eq!(storage.save_page_length(length).unwrap(), length);
        assert_eq!(storage.page_length().unwrap(), length);
        let mut reopened = Storage::open(database.path()).unwrap();
        assert_eq!(reopened.page_length().unwrap(), length);
        assert_eq!(reopened.load_paste(document.document_id).unwrap(), expected);
    }
}

#[test]
fn update_and_commit_failures_preserve_setting_and_allow_retry() {
    for trigger in [
        "CREATE TRIGGER fail_settings BEFORE UPDATE ON reader_settings BEGIN SELECT RAISE(ABORT, 'fixture'); END;",
        "CREATE TABLE deferred_failure (id INTEGER REFERENCES documents(id) DEFERRABLE INITIALLY DEFERRED); CREATE TRIGGER fail_settings AFTER UPDATE ON reader_settings BEGIN INSERT INTO deferred_failure VALUES (-1); END;",
    ] {
        let database = TestDatabase::new();
        let mut storage = Storage::open(database.path()).unwrap();
        storage.save_page_length(PageLength::Characters750).unwrap();
        storage.connection.execute_batch(trigger).unwrap();
        assert!(matches!(storage.save_page_length(PageLength::Characters250), Err(StorageError::Sqlite(_))));
        assert_eq!(storage.page_length().unwrap(), PageLength::Characters750);
        assert_eq!(Storage::open(database.path()).unwrap().page_length().unwrap(), PageLength::Characters750);
        storage.connection.execute_batch("DROP TRIGGER fail_settings").unwrap();
        assert_eq!(storage.save_page_length(PageLength::Characters250).unwrap(), PageLength::Characters250);
    }
}

#[test]
fn invalid_or_missing_settings_are_rejected_without_repair() {
    for sql in [
        "DELETE FROM reader_settings",
        "PRAGMA ignore_check_constraints = ON; UPDATE reader_settings SET page_length = 501;",
    ] {
        let database = TestDatabase::new();
        let mut storage = Storage::open(database.path()).unwrap();
        storage.connection.execute_batch(sql).unwrap();
        assert!(matches!(
            storage.page_length(),
            Err(StorageError::InvalidSettings)
        ));
        let before = fs::read(database.path()).unwrap();
        assert!(matches!(
            storage.save_page_length(PageLength::Characters250),
            Err(StorageError::InvalidSettings)
        ));
        assert_eq!(fs::read(database.path()).unwrap(), before);
        let reopened = Storage::open(database.path()).unwrap();
        assert!(matches!(
            reopened.page_length(),
            Err(StorageError::InvalidSettings)
        ));
    }
}

#[test]
fn release_schema_rejects_retired_settings() {
    let database = TestDatabase::new();
    let storage = Storage::open(database.path()).unwrap();
    for sql in [
        "UPDATE reader_settings SET page_length = 1500",
        "UPDATE statistics_settings SET timeframe = 'last_six_months'",
    ] {
        assert!(matches!(
            storage.connection.execute(sql, []),
            Err(rusqlite::Error::SqliteFailure(error, _))
                if error.code == rusqlite::ErrorCode::ConstraintViolation
        ));
    }
}

#[test]
fn all_typography_preferences_persist_without_changing_logical_pages_or_document_rows() {
    use yomoku_core::typography::{ReaderFontSize, ReaderLineSpacing, ReaderTypography};
    let database = TestDatabase::new();
    let mut storage = Storage::open(database.path()).unwrap();
    let document = storage
        .unanalyzed_fixture(&PasteText::new("𠮷本文。\n".repeat(300)).unwrap())
        .unwrap();
    let before = storage
        .load_document_reader_snapshot(document.document_id)
        .unwrap()
        .unwrap();
    for font_size in ReaderFontSize::ALL {
        for line_spacing in ReaderLineSpacing::ALL {
            let typography = ReaderTypography {
                font_size,
                line_spacing,
            };
            assert_eq!(
                storage.save_reader_typography(typography).unwrap(),
                typography
            );
            let mut reopened = Storage::open(database.path()).unwrap();
            assert_eq!(reopened.reader_typography().unwrap(), typography);
            let after = reopened
                .load_document_reader_snapshot(document.document_id)
                .unwrap()
                .unwrap();
            assert_eq!(
                after,
                yomoku_core::reader::DocumentReaderSnapshot {
                    word_marker: None,
                    last_read_sequence: None,
                    typography,
                    ..before.clone()
                }
            );
            assert_eq!(storage.page_length().unwrap(), PageLength::default());
        }
    }
}

#[test]
fn typography_statement_and_commit_failure_roll_back_all_fields_and_retry() {
    use yomoku_core::typography::{ReaderFontSize, ReaderLineSpacing, ReaderTypography};
    let changed = ReaderTypography {
        font_size: ReaderFontSize::Sp24,
        line_spacing: ReaderLineSpacing::Percent200,
    };
    for sql in [
        "CREATE TRIGGER fail_typography BEFORE UPDATE ON reader_settings BEGIN SELECT RAISE(ABORT, 'fixture'); END;",
        "CREATE TABLE deferred_typography (id INTEGER REFERENCES documents(id) DEFERRABLE INITIALLY DEFERRED); CREATE TRIGGER fail_typography AFTER UPDATE ON reader_settings BEGIN INSERT INTO deferred_typography VALUES (-1); END;",
    ] {
        let database = TestDatabase::new();
        let mut storage = Storage::open(database.path()).unwrap();
        storage.connection.execute_batch(sql).unwrap();
        assert!(matches!(storage.save_reader_typography(changed), Err(StorageError::Sqlite(_))));
        assert_eq!(storage.reader_typography().unwrap(), ReaderTypography::default());
        assert_eq!(Storage::open(database.path()).unwrap().reader_typography().unwrap(), ReaderTypography::default());
        storage.connection.execute_batch("DROP TRIGGER fail_typography").unwrap();
        assert_eq!(storage.save_reader_typography(changed).unwrap(), changed);
    }
}

#[test]
fn corrupt_typography_is_rejected_without_writes_or_silent_repair() {
    use yomoku_core::typography::ReaderTypography;
    for sql in [
        "DELETE FROM reader_settings",
        "PRAGMA ignore_check_constraints = ON; UPDATE reader_settings SET font_size = 17;",
        "PRAGMA ignore_check_constraints = ON; UPDATE reader_settings SET line_spacing = 151;",
    ] {
        let database = TestDatabase::new();
        let mut storage = Storage::open(database.path()).unwrap();
        storage.connection.execute_batch(sql).unwrap();
        let before = fs::read(database.path()).unwrap();
        assert!(matches!(
            storage.reader_typography(),
            Err(StorageError::InvalidSettings)
        ));
        assert!(matches!(
            storage.save_reader_typography(ReaderTypography::default()),
            Err(StorageError::InvalidSettings)
        ));
        assert_eq!(fs::read(database.path()).unwrap(), before);
    }
}

#[test]
fn statistics_timeframe_defaults_to_all_time_and_reopens_with_other_settings() {
    use yomoku_core::statistics::StatisticsTimeframe::*;
    let database = TestDatabase::new();
    let mut storage = Storage::open(database.path()).unwrap();
    assert_eq!(storage.statistics_preferences().unwrap().timeframe, AllTime);
    storage.save_page_length(PageLength::Characters750).unwrap();
    for value in [LastWeek, LastMonth, LastQuarter, LastYear, AllTime, Today] {
        assert_eq!(save_timeframe(&mut storage, value).unwrap(), value);
        drop(storage);
        storage = Storage::open(database.path()).unwrap();
        assert_eq!(storage.statistics_preferences().unwrap().timeframe, value);
        assert_eq!(storage.page_length().unwrap(), PageLength::Characters750);
    }
    assert!(storage
        .connection
        .execute(
            "INSERT INTO statistics_settings (id, timeframe) VALUES (2, 'last_year')",
            []
        )
        .is_err());
    assert!(storage
        .connection
        .execute("UPDATE statistics_settings SET timeframe = 'unknown'", [])
        .is_err());
    storage
        .connection
        .execute("DELETE FROM statistics_settings", [])
        .unwrap();
    assert!(matches!(
        storage.statistics_preferences(),
        Err(StorageError::InvalidSettings)
    ));
    assert!(matches!(
        save_timeframe(&mut storage, LastWeek),
        Err(StorageError::InvalidSettings)
    ));
}

#[test]
fn statistics_today_migration_preserves_the_version_one_preference() {
    use yomoku_core::statistics::StatisticsTimeframe::{LastQuarter, Today};

    let database = TestDatabase::new();
    let mut connection = Connection::open(database.path()).unwrap();
    migrate(&mut connection, &MIGRATIONS[..1]).unwrap();
    connection
        .execute(
            "UPDATE statistics_settings SET timeframe = 'last_quarter'",
            [],
        )
        .unwrap();
    assert!(connection
        .execute("UPDATE statistics_settings SET timeframe = 'today'", [])
        .is_err());
    drop(connection);

    let mut storage = Storage::open(database.path()).unwrap();
    assert_eq!(storage.schema_version().unwrap(), 5);
    assert_eq!(
        storage.statistics_preferences().unwrap().timeframe,
        LastQuarter
    );
    assert_eq!(save_timeframe(&mut storage, Today).unwrap(), Today);
    drop(storage);
    let storage = Storage::open(database.path()).unwrap();
    assert_eq!(storage.statistics_preferences().unwrap().timeframe, Today);
}

#[test]
fn statistics_timeframe_write_failure_keeps_previous_value_and_can_retry() {
    use yomoku_core::statistics::StatisticsTimeframe::*;
    let database = TestDatabase::new();
    let mut storage = Storage::open(database.path()).unwrap();
    storage.connection.execute_batch("CREATE TRIGGER fail_timeframe BEFORE UPDATE ON statistics_settings BEGIN SELECT RAISE(ABORT, 'fixture'); END;").unwrap();
    assert!(matches!(
        save_timeframe(&mut storage, LastYear),
        Err(StorageError::Sqlite(_))
    ));
    assert_eq!(storage.statistics_preferences().unwrap().timeframe, AllTime);
    assert!(storage.connection.is_autocommit());
    storage
        .connection
        .execute_batch("DROP TRIGGER fail_timeframe")
        .unwrap();
    assert_eq!(save_timeframe(&mut storage, LastYear).unwrap(), LastYear);
    drop(storage);
    assert_eq!(
        Storage::open(database.path())
            .unwrap()
            .statistics_preferences()
            .unwrap()
            .timeframe,
        LastYear
    );
}

#[test]
fn statistics_visibility_migrates_v4_and_saves_independently_of_the_timeframe() {
    let database = TestDatabase::new();
    let mut connection = Connection::open(database.path()).unwrap();
    migrate(&mut connection, &MIGRATIONS[..4]).unwrap();
    connection
        .execute("UPDATE statistics_settings SET timeframe = 'today'", [])
        .unwrap();
    drop(connection);

    let mut storage = Storage::open(database.path()).unwrap();
    let mut expected = StatisticsPreferences {
        timeframe: StatisticsTimeframe::Today,
        hidden_statuses: vec![],
    };
    assert_eq!(storage.statistics_preferences().unwrap(), expected);
    expected.hidden_statuses = VocabularyStatus::ALL.to_vec();
    assert_eq!(
        storage
            .save_statistics_preferences(StatisticsPreferenceUpdate {
                timeframe: None,
                hidden_statuses: Some(expected.hidden_statuses.clone()),
            })
            .unwrap(),
        expected
    );
    expected.timeframe = StatisticsTimeframe::LastWeek;
    save_timeframe(&mut storage, expected.timeframe).unwrap();
    drop(storage);

    let mut storage = Storage::open(database.path()).unwrap();
    assert_eq!(storage.statistics_preferences().unwrap(), expected);
    expected.hidden_statuses.clear();
    assert_eq!(
        storage
            .save_statistics_preferences(StatisticsPreferenceUpdate {
                timeframe: None,
                hidden_statuses: Some(vec![]),
            })
            .unwrap(),
        expected
    );
}

#[test]
fn rolling_quarter_is_saved_under_its_own_name_and_restored() {
    use yomoku_core::statistics::StatisticsTimeframe::LastQuarter;
    let database = TestDatabase::new();
    let mut storage = Storage::open(database.path()).unwrap();
    save_timeframe(&mut storage, LastQuarter).unwrap();
    let slot: String = storage
        .connection
        .query_row("SELECT timeframe FROM statistics_settings", [], |row| {
            row.get(0)
        })
        .unwrap();
    assert_eq!(slot, "last_quarter");
    drop(storage);
    assert_eq!(
        Storage::open(database.path())
            .unwrap()
            .statistics_preferences()
            .unwrap()
            .timeframe,
        LastQuarter
    );
}
