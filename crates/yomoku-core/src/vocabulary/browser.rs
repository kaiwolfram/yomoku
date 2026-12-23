//! Vocabulary browser. Storage owns matching and I/O.

use serde::{Deserialize, Serialize};

use super::VocabularyStatus;
use crate::document::VocabularyId;

pub const VOCABULARY_PAGE_SIZE: u64 = 100;

#[derive(Clone, Copy, Debug, Default, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[repr(C)]
pub enum VocabularySort {
    #[default]
    Newest,
    Frequency,
    LastSeen,
    Alphabetical,
    Oldest,
    FrequencyAscending,
    LastSeenAscending,
    AlphabeticalDescending,
}

#[derive(Clone, Debug, Default, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct VocabularyQuery {
    /// Literal written prefix; no normalization, trimming or wildcard syntax.
    pub prefix: String,
    /// OR within this set, AND with the prefix. Empty matches every status.
    pub statuses: Vec<VocabularyStatus>,
    pub sort: VocabularySort,
    pub bookmarked_only: bool,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct VocabularyRow {
    pub id: VocabularyId,
    pub surface: String,
    pub status: VocabularyStatus,
    pub registered_at_unix_ms: i64,
    /// Committed completed-reading occurrences, including repetitions/rereads.
    pub encountered_count: u64,
    /// Latest completed-reading date; registration and lookup do not count.
    pub last_seen_unix_ms: Option<i64>,
    pub bookmarked: bool,
}

/// Count and rows share one read snapshot. Offsets apply to an unchanged query
/// and dataset; callers must restart pagination after relevant mutations.
#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct VocabularyPage {
    pub matching_count: u64,
    pub offset: u64,
    pub rows: Vec<VocabularyRow>,
    pub next_offset: Option<u64>,
}

/// Session-retained query and loaded prefix of its results. None count means
/// the first page has not succeeded; Some(0) is a successfully empty result.
#[derive(Clone, Debug, Default, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct VocabularyState {
    pub query: VocabularyQuery,
    pub matching_count: Option<u64>,
    pub rows: Vec<VocabularyRow>,
    pub next_offset: Option<u64>,
    pub loading: bool,
    pub error: Option<crate::storage::DocumentError>,
    pub word: Option<VocabularyWordState>,
    /// Accepted writes survive sheet dismissal; Retry keeps this exact payload.
    pub word_status: Option<VocabularyWordStatusCommand>,
    pub word_status_error: Option<crate::storage::DocumentError>,
}

impl VocabularyQuery {
    pub fn matches_status(&self, status: VocabularyStatus) -> bool {
        self.statuses.is_empty() || self.statuses.contains(&status)
    }

    pub fn matches_row(&self, row: &VocabularyRow) -> bool {
        row.surface.starts_with(&self.prefix)
            && self.matches_status(row.status)
            && (!self.bookmarked_only || row.bookmarked)
    }

    /// A status filter is a set. Preserve literal spelling while making equal
    /// subsets independent of checkbox order or duplicate shell values.
    pub fn canonicalized(mut self) -> Self {
        self.statuses = VocabularyStatus::ALL
            .into_iter()
            .filter(|status| self.statuses.contains(status))
            .collect();
        self
    }
}

/// A temporary dictionary lookup, independent of any source book.
#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct VocabularyWordState {
    pub lookup: crate::dictionary::DictionaryLookup,
    pub selection: crate::anki::VocabularyAnkiSelection,
    pub row: VocabularyRow,
    pub candidates: Option<crate::dictionary::DictionaryCandidates>,
    pub error: Option<crate::storage::DocumentError>,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct VocabularyWordDetails {
    pub parts: Vec<crate::dictionary::DictionaryPart>,
    pub row: VocabularyRow,
    pub candidates: crate::dictionary::DictionaryCandidates,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct VocabularyWordStatusCommand {
    pub id: VocabularyId,
    pub status: VocabularyStatus,
    pub occurred_at_unix_ms: i64,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct WordBookmarkCommand {
    pub surface: super::Surface,
    pub expected_id: Option<VocabularyId>,
    pub bookmarked: bool,
    pub occurred_at_unix_ms: i64,
}
