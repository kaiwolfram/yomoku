//! Complete database snapshots. The shell owns the private staging directory.

use std::{fs::File, io::Read, path::Path, sync::Arc, time::Duration};

use rusqlite::{
    backup::{Backup, StepResult},
    config::DbConfig,
    limits::Limit,
    Connection, OpenFlags,
};

use crate::{analysis::read_effective_reader_chapter_in, migrate, Storage, MIGRATIONS};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum BackupError {
    InvalidBackup,
    Unavailable,
}

impl Storage {
    /// VACUUM makes a consistent, compact copy including committed WAL data and ID counters.
    pub fn create_backup_snapshot(&self, snapshot: &Path) -> Result<(), BackupError> {
        let path = snapshot.to_str().ok_or(BackupError::Unavailable)?;
        self.connection
            .execute("VACUUM main INTO ?1", [path])
            .map_err(|_| BackupError::Unavailable)?;
        Ok(())
    }

    /// Validate and migrate only the private snapshot before opening the destination.
    /// SQLite rolls back the destination if the backup handle drops before Done.
    pub fn restore_backup_snapshot(database: &Path, snapshot: &Path) -> Result<(), BackupError> {
        let candidate = validated_snapshot(snapshot)?;
        let mut destination = Connection::open(database).map_err(|_| BackupError::Unavailable)?;
        destination
            .busy_timeout(Duration::from_secs(5))
            .map_err(|_| BackupError::Unavailable)?;
        let restore = Backup::new(&candidate.connection, &mut destination)
            .map_err(|_| BackupError::Unavailable)?;
        if restore.step(-1).map_err(|_| BackupError::Unavailable)? == StepResult::Done {
            Ok(())
        } else {
            Err(BackupError::Unavailable)
        }
    }
}

fn validated_snapshot(path: &Path) -> Result<Storage, BackupError> {
    check_header(path)?;
    // Allow SQLite to check CHECK constraints, while query_only blocks writes during validation.
    // Disable untrusted schema features before the first schema read.
    let mut connection = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_WRITE)
        .map_err(|_| BackupError::Unavailable)?;
    harden(&connection).map_err(|_| BackupError::Unavailable)?;
    let version = snapshot_version(&connection)?;
    check_database(&connection, version).map_err(|_| BackupError::InvalidBackup)?;

    if version < MIGRATIONS.len() {
        connection
            .pragma_update(None, "query_only", false)
            .map_err(|_| BackupError::Unavailable)?;
        migrate(&mut connection, MIGRATIONS).map_err(|_| BackupError::InvalidBackup)?;
        connection
            .pragma_update(None, "query_only", true)
            .map_err(|_| BackupError::Unavailable)?;
        check_database(&connection, MIGRATIONS.len()).map_err(|_| BackupError::InvalidBackup)?;
    }

    let mut storage =
        Storage::with_reader_integrity(connection).map_err(|_| BackupError::Unavailable)?;
    storage
        .page_length()
        .map_err(|_| BackupError::InvalidBackup)?;
    storage
        .reader_typography()
        .map_err(|_| BackupError::InvalidBackup)?;
    storage
        .statistics_preferences()
        .map_err(|_| BackupError::InvalidBackup)?;
    storage
        .anki_default_deck()
        .map_err(|_| BackupError::InvalidBackup)?;
    storage
        .load_feedback_signing_keys()
        .map_err(|_| BackupError::InvalidBackup)?;
    let documents = storage
        .list_documents()
        .map_err(|_| BackupError::InvalidBackup)?;
    for document in documents {
        let reader = storage
            .load_document_reader_snapshot(document.document_id)
            .map_err(|_| BackupError::InvalidBackup)?
            .ok_or(BackupError::InvalidBackup)?;
        for chapter in reader.document.chapters {
            read_effective_reader_chapter_in(&storage.connection, Arc::new(chapter))
                .map_err(|_| BackupError::InvalidBackup)?;
        }
    }
    Ok(storage)
}

fn check_header(path: &Path) -> Result<(), BackupError> {
    let mut file = File::open(path).map_err(|_| BackupError::Unavailable)?;
    let length = file.metadata().map_err(|_| BackupError::Unavailable)?.len();
    let mut header = [0; 100];
    file.read_exact(&mut header)
        .map_err(|_| BackupError::InvalidBackup)?;
    let page_size = match u16::from_be_bytes([header[16], header[17]]) {
        1 => 65_536,
        value => u64::from(value),
    };
    let pages = u32::from_be_bytes(header[28..32].try_into().expect("four page count bytes"));
    if &header[..16] != b"SQLite format 3\0"
        || header[18..20] != [1, 1]
        || !(512..=65_536).contains(&page_size)
        || !page_size.is_power_of_two()
        || pages == 0
        || u64::from(pages) * page_size != length
    {
        return Err(BackupError::InvalidBackup);
    }
    Ok(())
}

fn harden(connection: &Connection) -> rusqlite::Result<()> {
    connection.set_db_config(DbConfig::SQLITE_DBCONFIG_DEFENSIVE, true)?;
    connection.set_db_config(DbConfig::SQLITE_DBCONFIG_TRUSTED_SCHEMA, false)?;
    connection.set_db_config(DbConfig::SQLITE_DBCONFIG_ENABLE_TRIGGER, false)?;
    connection.set_db_config(DbConfig::SQLITE_DBCONFIG_ENABLE_VIEW, false)?;
    connection.set_limit(Limit::SQLITE_LIMIT_SQL_LENGTH, 100_000)?;
    connection.set_limit(Limit::SQLITE_LIMIT_COLUMN, 128)?;
    connection.set_limit(Limit::SQLITE_LIMIT_EXPR_DEPTH, 64)?;
    connection.set_limit(Limit::SQLITE_LIMIT_PARSER_DEPTH, 100)?;
    connection.set_limit(Limit::SQLITE_LIMIT_ATTACHED, 0)?;
    connection.pragma_update(None, "foreign_keys", true)?;
    connection.pragma_update(None, "query_only", true)?;
    connection.pragma_update(None, "cell_size_check", true)
}

fn snapshot_version(connection: &Connection) -> Result<usize, BackupError> {
    for version in (1..=MIGRATIONS.len()).rev() {
        if schema_matches(connection, version).map_err(|_| BackupError::InvalidBackup)? {
            return Ok(version);
        }
    }
    Err(BackupError::InvalidBackup)
}

fn schema_matches(connection: &Connection, version: usize) -> rusqlite::Result<bool> {
    let mut reference = Connection::open_in_memory()?;
    migrate(&mut reference, &MIGRATIONS[..version]).map_err(|_| rusqlite::Error::InvalidQuery)?;
    let query = "SELECT type, name, tbl_name, sql FROM main.sqlite_schema ORDER BY type, name";
    let mut expected = reference.prepare(query)?;
    let mut actual = connection.prepare(query)?;
    let mut expected_rows = expected.query([])?;
    let mut actual_rows = actual.query([])?;
    while let Some(expected) = expected_rows.next()? {
        let Some(actual) = actual_rows.next()? else {
            return Ok(false);
        };
        for column in 0..4 {
            if expected.get_ref(column)? != actual.get_ref(column)? {
                return Ok(false);
            }
        }
    }
    Ok(actual_rows.next()?.is_none())
}

fn check_database(connection: &Connection, version: usize) -> rusqlite::Result<()> {
    let mut journal =
        connection.prepare("SELECT version, name FROM schema_migrations ORDER BY version")?;
    let mut rows = journal.query([])?;
    for migration in &MIGRATIONS[..version] {
        let row = rows.next()?.ok_or(rusqlite::Error::InvalidQuery)?;
        if row.get::<_, i64>(0)? != migration.version || row.get_ref(1)?.as_str()? != migration.name
        {
            return Err(rusqlite::Error::InvalidQuery);
        }
    }
    let integrity: String =
        connection.query_row("PRAGMA main.integrity_check(1)", [], |row| row.get(0))?;
    let mut foreign_keys = connection.prepare("PRAGMA main.foreign_key_check")?;
    let clock_exists: bool = connection.query_row(
        "SELECT EXISTS(SELECT 1 FROM library_read_clock WHERE id = 1 AND sequence >=
            COALESCE((SELECT MAX(last_read_sequence) FROM documents), 0))",
        [],
        |row| row.get(0),
    )?;
    if rows.next()?.is_some()
        || integrity != "ok"
        || foreign_keys.query([])?.next()?.is_some()
        || !clock_exists
    {
        return Err(rusqlite::Error::InvalidQuery);
    }
    Ok(())
}
