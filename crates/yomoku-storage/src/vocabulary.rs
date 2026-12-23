use rusqlite::{Connection, OptionalExtension, TransactionBehavior};
use yomoku_core::{
    dictionary::DictionaryPartStatusCommand,
    document::VocabularyId,
    vocabulary::{Surface, VocabularyEntry, VocabularyRow, VocabularyStatus, WordBookmarkCommand},
};

use crate::{Storage, StorageError};

mod status;
pub(crate) use status::decode_status;

impl Storage {
    /// Register analyzer-supplied Japanese surfaces, preserving existing entries.
    /// Returns the number created, not token frequency or reading encounters.
    pub fn register_vocabulary(
        &mut self,
        surfaces: &[Surface],
        registered_at_unix_ms: i64,
    ) -> Result<usize, StorageError> {
        validate_timestamp(registered_at_unix_ms)?;
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let created = register_vocabulary_in(&transaction, surfaces.iter(), registered_at_unix_ms)?;
        transaction.commit()?;
        Ok(created)
    }

    /// Lookup never registers entries or changes their status/history.
    pub fn vocabulary_entry(
        &self,
        surface: &Surface,
    ) -> Result<Option<VocabularyEntry>, StorageError> {
        read_entry_by_surface(&self.connection, surface)
    }

    /// Commit the status and its dated event together. Re-selecting the current
    /// status is a no-op; an absent (e.g. deleted) ID never recreates an entry.
    pub fn set_vocabulary_status(
        &mut self,
        id: VocabularyId,
        status: VocabularyStatus,
        occurred_at_unix_ms: i64,
    ) -> Result<Option<VocabularyEntry>, StorageError> {
        validate_timestamp(occurred_at_unix_ms)?;
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let entry = set_vocabulary_status_in(&transaction, id, status, occurred_at_unix_ms)?;
        transaction.commit()?;
        Ok(entry)
    }

    pub fn set_dictionary_part_status(
        &mut self,
        command: &DictionaryPartStatusCommand,
    ) -> Result<Option<(VocabularyRow, Option<VocabularyStatus>)>, StorageError> {
        validate_timestamp(command.occurred_at_unix_ms)?;
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let existing = read_entry_by_surface(&transaction, &command.surface)?;
        if command
            .expected_id
            .is_some_and(|id| existing.as_ref().is_none_or(|entry| entry.id != id))
        {
            return Ok(None);
        }
        let previous = existing.as_ref().map(|entry| entry.status);
        let id = match existing {
            Some(entry) => entry.id,
            None if command.status == VocabularyStatus::New => return Ok(None),
            None => {
                register_vocabulary_in(
                    &transaction,
                    [&command.surface],
                    command.occurred_at_unix_ms,
                )?;
                read_entry_by_surface(&transaction, &command.surface)?
                    .ok_or(StorageError::InvalidVocabulary)?
                    .id
            }
        };
        set_vocabulary_status_in(
            &transaction,
            id,
            command.status,
            command.occurred_at_unix_ms,
        )?
        .ok_or(StorageError::InvalidVocabulary)?;
        let row = crate::vocabulary_browser::vocabulary_row_where(
            &transaction,
            "v.id = ?",
            i64::from(id),
        )?
        .ok_or(StorageError::InvalidVocabulary)?;
        transaction.commit()?;
        Ok(Some((row, previous)))
    }

    /// Apply an explicit flag and register a previously absent surface only when bookmarking.
    pub fn set_word_bookmark(
        &mut self,
        command: &WordBookmarkCommand,
    ) -> Result<Option<(VocabularyRow, Option<bool>)>, StorageError> {
        validate_timestamp(command.occurred_at_unix_ms)?;
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let existing = read_entry_by_surface(&transaction, &command.surface)?;
        if command
            .expected_id
            .is_some_and(|id| existing.as_ref().is_none_or(|entry| entry.id != id))
        {
            return Ok(None);
        }
        let previous = existing.as_ref().map(|entry| entry.bookmarked);
        let id = match existing {
            Some(entry) => entry.id,
            None if !command.bookmarked => return Ok(None),
            None => {
                register_vocabulary_in(
                    &transaction,
                    [&command.surface],
                    command.occurred_at_unix_ms,
                )?;
                read_entry_by_surface(&transaction, &command.surface)?
                    .ok_or(StorageError::InvalidVocabulary)?
                    .id
            }
        };
        transaction.execute(
            "UPDATE vocabulary SET bookmarked = ?1 WHERE id = ?2 AND bookmarked != ?1",
            (command.bookmarked, i64::from(id)),
        )?;
        let row = crate::vocabulary_browser::vocabulary_row_where(
            &transaction,
            "v.id = ?",
            i64::from(id),
        )?
        .ok_or(StorageError::InvalidVocabulary)?;
        transaction.commit()?;
        Ok(Some((row, previous)))
    }

    /// Historical-data helper, intentionally absent from app events and FFI.
    /// Permanently erase a frozen selection and its status events,
    /// occurrences and dictionary-form links in a single transaction. Retain
    /// page completions/time/provenance and all live content/analysis. No rescan
    /// or re-registration occurs. Absent/repeated IDs are idempotent no-ops.
    pub fn delete_vocabulary_entries(&mut self, ids: &[VocabularyId]) -> Result<(), StorageError> {
        if ids.is_empty() {
            return Ok(());
        }
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        {
            // Bind one ID at a time to avoid SQLite's parameter limit. Existing
            // foreign keys cascade only this vocabulary generation's history.
            let mut delete = transaction.prepare("DELETE FROM vocabulary WHERE id = ?1")?;
            for &id in ids {
                delete.execute([i64::from(id)])?;
            }
        }
        transaction.commit()?;
        Ok(())
    }
}

fn validate_timestamp(timestamp: i64) -> Result<(), StorageError> {
    if timestamp < 0 {
        return Err(StorageError::InvalidVocabulary);
    }
    Ok(())
}

pub(crate) fn encode_status(status: VocabularyStatus) -> &'static str {
    match status {
        VocabularyStatus::New => "new",
        VocabularyStatus::Learning => "learning",
        VocabularyStatus::Familiar => "familiar",
        VocabularyStatus::Known => "known",
        VocabularyStatus::Ignored => "ignored",
    }
}

type EntryColumns = (i64, String, String, i64, bool);

pub(crate) fn entry_columns(row: &rusqlite::Row<'_>) -> rusqlite::Result<EntryColumns> {
    Ok((
        row.get(0)?,
        row.get(1)?,
        row.get(2)?,
        row.get(3)?,
        row.get(4)?,
    ))
}

pub(crate) fn validate_entry(
    (id, surface, status, timestamp, bookmarked): EntryColumns,
) -> Result<VocabularyEntry, StorageError> {
    validate_timestamp(timestamp)?;
    let status = decode_status(&status)?;
    Ok(VocabularyEntry {
        id: VocabularyId::try_from(id).map_err(|_| StorageError::InvalidVocabulary)?,
        surface: Surface::new(surface).map_err(|_| StorageError::InvalidVocabulary)?,
        status,
        registered_at_unix_ms: timestamp,
        bookmarked,
    })
}

pub(crate) fn read_entry_by_surface(
    connection: &Connection,
    surface: &Surface,
) -> Result<Option<VocabularyEntry>, StorageError> {
    #[cfg(test)]
    crate::tests::reader_work::SURFACES
        .with_borrow_mut(|forms| forms.push(surface.as_str().to_owned()));
    connection
        .query_row(
            "SELECT id, surface, status, registered_at_unix_ms, bookmarked FROM vocabulary WHERE surface = ?1",
            [surface.as_str()],
            entry_columns,
        )
        .optional()?
        .map(validate_entry)
        .transpose()
}

pub(crate) fn register_vocabulary_in<'a>(
    connection: &Connection,
    surfaces: impl IntoIterator<Item = &'a Surface>,
    registered_at_unix_ms: i64,
) -> Result<usize, StorageError> {
    validate_timestamp(registered_at_unix_ms)?;
    let mut created = 0;
    for surface in surfaces {
        if read_entry_by_surface(connection, surface)?.is_some() {
            continue;
        }
        connection.execute(
            "INSERT INTO vocabulary (surface, status, registered_at_unix_ms) VALUES (?1, 'new', ?2)",
            (surface.as_str(), registered_at_unix_ms),
        )?;
        let id = VocabularyId::try_from(connection.last_insert_rowid())
            .map_err(|_| StorageError::InvalidVocabulary)?;
        connection.execute(
            "INSERT INTO vocabulary_status_events
             (semantics_version, vocabulary_id, old_status, new_status, cause, occurred_at_unix_ms)
             VALUES (1, ?1, NULL, 'new', 'registration', ?2)",
            (i64::from(id), registered_at_unix_ms),
        )?;
        created += 1;
    }
    Ok(created)
}

/// Caller owns the transaction, including any selection/provenance validation.
pub(crate) fn set_vocabulary_status_in(
    connection: &Connection,
    id: VocabularyId,
    status: VocabularyStatus,
    occurred_at_unix_ms: i64,
) -> Result<Option<VocabularyEntry>, StorageError> {
    validate_timestamp(occurred_at_unix_ms)?;
    let stored = connection
        .query_row(
            "SELECT id, surface, status, registered_at_unix_ms, bookmarked FROM vocabulary WHERE id = ?1",
            [i64::from(id)],
            entry_columns,
        )
        .optional()?;
    let Some(mut entry) = stored.map(validate_entry).transpose()? else {
        return Ok(None);
    };
    if entry.status != status {
        connection.execute(
            "UPDATE vocabulary SET status = ?1 WHERE id = ?2",
            (encode_status(status), i64::from(id)),
        )?;
        connection.execute(
            "INSERT INTO vocabulary_status_events
         (semantics_version, vocabulary_id, old_status, new_status, cause, occurred_at_unix_ms)
         VALUES (1, ?1, ?2, ?3, 'manual', ?4)",
            (
                i64::from(id),
                encode_status(entry.status),
                encode_status(status),
                occurred_at_unix_ms,
            ),
        )?;
        entry.status = status;
    }
    Ok(Some(entry))
}
