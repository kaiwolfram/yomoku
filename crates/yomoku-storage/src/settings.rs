use rusqlite::{OptionalExtension, TransactionBehavior};
use yomoku_core::pagination::PageLength;
use yomoku_core::statistics::{
    StatisticsPreferenceUpdate, StatisticsPreferences, StatisticsTimeframe,
};
use yomoku_core::typography::{ReaderFontSize, ReaderLineSpacing, ReaderTypography};
use yomoku_core::vocabulary::VocabularyStatus;

use crate::{Storage, StorageError};

impl Storage {
    pub fn reader_typography(&self) -> Result<ReaderTypography, StorageError> {
        read_reader_typography(&self.connection)
    }

    /// Persist visual preferences atomically; publish only committed values.
    pub fn save_reader_typography(
        &mut self,
        typography: ReaderTypography,
    ) -> Result<ReaderTypography, StorageError> {
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        read_page_length(&transaction)?;
        read_reader_typography(&transaction)?;
        transaction.execute(
            "UPDATE reader_settings SET font_size = ?1, line_spacing = ?2 WHERE id = 1",
            [typography.font_size.sp(), typography.line_spacing.percent()],
        )?;
        transaction.commit()?;
        Ok(typography)
    }

    pub fn page_length(&self) -> Result<PageLength, StorageError> {
        read_page_length(&self.connection)
    }

    /// Return only after commit; never replace a missing or corrupt settings row.
    pub fn save_page_length(&mut self, length: PageLength) -> Result<PageLength, StorageError> {
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        read_page_length(&transaction)?;
        transaction.execute(
            "UPDATE reader_settings SET page_length = ?1 WHERE id = 1",
            [length.characters() as i64],
        )?;
        transaction.commit()?;
        Ok(length)
    }
}

pub(crate) fn read_reader_typography(
    connection: &rusqlite::Connection,
) -> Result<ReaderTypography, StorageError> {
    let values: Option<(i64, i64)> = connection
        .query_row(
            "SELECT font_size, line_spacing FROM reader_settings WHERE id = 1",
            [],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?;
    let (size, spacing) = values.ok_or(StorageError::InvalidSettings)?;
    Ok(ReaderTypography {
        font_size: ReaderFontSize::ALL
            .into_iter()
            .find(|value| value.sp() == size)
            .ok_or(StorageError::InvalidSettings)?,
        line_spacing: ReaderLineSpacing::ALL
            .into_iter()
            .find(|value| value.percent() == spacing)
            .ok_or(StorageError::InvalidSettings)?,
    })
}

pub(crate) fn read_page_length(
    connection: &rusqlite::Connection,
) -> Result<PageLength, StorageError> {
    let value: Option<i64> = connection
        .query_row(
            "SELECT page_length FROM reader_settings WHERE id = 1",
            [],
            |row| row.get(0),
        )
        .optional()?;
    PageLength::ALL
        .into_iter()
        .find(|length| Some(length.characters() as i64) == value)
        .ok_or(StorageError::InvalidSettings)
}

impl Storage {
    pub fn statistics_preferences(&self) -> Result<StatisticsPreferences, StorageError> {
        read_statistics_preferences(&self.connection)
    }

    pub fn save_statistics_preferences(
        &mut self,
        update: StatisticsPreferenceUpdate,
    ) -> Result<StatisticsPreferences, StorageError> {
        use StatisticsTimeframe::*;
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        read_statistics_preferences(&transaction)?;
        let timeframe = update.timeframe.map(|timeframe| match timeframe {
            LastWeek => "last_week",
            LastMonth => "last_month",
            LastQuarter => "last_quarter",
            LastYear => "last_year",
            AllTime => "all_time",
            Today => "today",
        });
        let hidden_status_mask = update.hidden_statuses.map(|statuses| {
            statuses
                .into_iter()
                .map(status_bit)
                .fold(0, |mask, bit| mask | bit)
        });
        transaction.execute(
            "UPDATE statistics_settings
             SET timeframe = COALESCE(?1, timeframe),
                 hidden_status_mask = COALESCE(?2, hidden_status_mask)
             WHERE id = 1",
            (timeframe, hidden_status_mask),
        )?;
        let preferences = read_statistics_preferences(&transaction)?;
        transaction.commit()?;
        Ok(preferences)
    }
}

fn read_statistics_preferences(
    connection: &rusqlite::Connection,
) -> Result<StatisticsPreferences, StorageError> {
    use StatisticsTimeframe::*;
    let value: Option<(String, i64)> = connection
        .query_row(
            "SELECT timeframe, hidden_status_mask FROM statistics_settings WHERE id = 1",
            [],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?;
    let (timeframe, mask) = value.ok_or(StorageError::InvalidSettings)?;
    let timeframe = match timeframe.as_str() {
        "last_week" => LastWeek,
        "last_month" => LastMonth,
        "last_quarter" => LastQuarter,
        "last_year" => LastYear,
        "all_time" => AllTime,
        "today" => Today,
        _ => return Err(StorageError::InvalidSettings),
    };
    if !(0..=31).contains(&mask) {
        return Err(StorageError::InvalidSettings);
    }
    let hidden_statuses = VocabularyStatus::ALL
        .into_iter()
        .filter(|status| mask & status_bit(*status) != 0)
        .collect();
    Ok(StatisticsPreferences {
        timeframe,
        hidden_statuses,
    })
}

fn status_bit(status: VocabularyStatus) -> i64 {
    match status {
        VocabularyStatus::New => 1,
        VocabularyStatus::Learning => 2,
        VocabularyStatus::Familiar => 4,
        VocabularyStatus::Known => 8,
        VocabularyStatus::Ignored => 16,
    }
}
