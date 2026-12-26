//! Selected-word requests retain their native identity until the callback arrives.
use super::{
    EffectivePageToken, EffectiveReaderSelection, EffectiveReaderSession, EffectiveSelectionCommand,
};
use crate::{
    dictionary::DictionaryCandidates,
    effective_reader::EffectiveReaderWordDetails,
    effective_storage::{EffectiveStorageOperation as Operation, EffectiveStorageResult as Output},
    reader::ReaderVocabulary,
    storage::DocumentError,
    vocabulary::Surface,
};
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct EffectiveWordDetails {
    pub lookup: crate::dictionary::DictionaryLookup,
    pub selection: EffectiveReaderSelection,
    pub token: EffectivePageToken,
    pub encountered: u64,
    pub last_seen_unix_ms: Option<i64>,
    pub bookmarked: bool,
    /// An earlier visible occurrence takes precedence over the saved date.
    pub seen_earlier_on_page: bool,
    pub candidates: DictionaryCandidates,
}
#[derive(Clone, Debug, Default, Deserialize, Eq, PartialEq, Serialize)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct EffectiveReaderWordState {
    pub selection: Option<EffectiveReaderSelection>,
    pub details: Option<EffectiveWordDetails>,
    pub error: Option<DocumentError>,
    pub busy: bool,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct EffectiveWordRequest {
    attempt: u64,
    command: EffectiveSelectionCommand,
    extras: Option<WordExtras>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct WordExtras {
    check_verb: bool,
    analyze_parts: bool,
}
impl EffectiveWordRequest {
    pub fn anchor(&self) -> crate::document::TextAnchor {
        self.command.anchor()
    }

    pub fn operation(&self) -> Operation {
        match &self.extras {
            None => Operation::LoadWord(self.command.clone()),
            Some(extras) => Operation::LoadWordExtras {
                command: self.command.clone(),
                check_verb: extras.check_verb,
                analyze_parts: extras.analyze_parts,
            },
        }
    }
}
#[derive(Default)]
pub(super) struct WordState {
    attempt: u64,
    selection: Option<EffectiveReaderSelection>,
    details: Option<EffectiveWordDetails>,
    error: Option<DocumentError>,
    pending: Option<EffectiveWordRequest>,
}
impl WordState {
    pub(super) fn blocks_completion(&self) -> bool {
        self.pending.is_some()
    }
}
impl EffectiveReaderSession {
    pub fn next_dictionary_revision(&mut self) -> Option<u64> {
        self.words.attempt = self.words.attempt.checked_add(1)?;
        Some(self.words.attempt)
    }
    pub fn dictionary_word_mut(
        &mut self,
        selection: EffectiveReaderSelection,
    ) -> Option<&mut EffectiveWordDetails> {
        if self.words.selection != Some(selection)
            || self.words.pending.is_some()
            || self.words.error.is_some()
        {
            return None;
        }
        self.words
            .details
            .as_mut()
            .filter(|details| details.selection == selection)
    }
    pub fn mutation_pending(&self) -> bool {
        self.status_state().pending
    }
    pub(super) fn observe_word_status(
        &mut self,
        page: super::EffectivePageIdentity,
        surface: &str,
        vocabulary: Option<ReaderVocabulary>,
    ) {
        if let Some(details) = self
            .words
            .details
            .as_mut()
            .filter(|d| d.selection.page == page && d.token.surface == surface)
        {
            details.token.vocabulary = vocabulary;
            if vocabulary.is_none() {
                details.encountered = 0;
                details.last_seen_unix_ms = None;
                details.bookmarked = false;
            }
        }
    }
    pub fn apply_surface_bookmark(&mut self, row: &crate::vocabulary::VocabularyRow) {
        if let Some(details) = self.words.details.as_mut().filter(|details| {
            details.token.surface == row.surface
                && details
                    .token
                    .vocabulary
                    .is_some_and(|entry| entry.id == row.id)
        }) {
            details.bookmarked = row.bookmarked;
        }
    }

    pub fn word_state(&self) -> EffectiveReaderWordState {
        // Keep the accepted storage result untouched. Each render projects the
        // current page again so taps/status changes cannot accumulate history.
        let details = self.words.details.as_ref().map(|saved| {
            let mut projected = saved.clone();
            if let Some(page) = self
                .page()
                .filter(|page| page.identity == saved.selection.page)
            {
                let earlier_occurrences = page
                    .tokens
                    .iter()
                    .filter(|token| {
                        token.surface == saved.token.surface
                            && token.segment_index < saved.selection.segment_index
                    })
                    .count() as u64;
                projected.encountered = saved.encountered.saturating_add(earlier_occurrences + 1);
                projected.seen_earlier_on_page = earlier_occurrences > 0;
            }
            projected
        });
        EffectiveReaderWordState {
            selection: self.words.selection,
            details,
            error: self.words.error,
            busy: self.words.pending.is_some(),
        }
    }
    pub fn dismiss_word(&mut self) {
        self.words.selection = None;
        self.words.details = None;
        self.words.error = None;
    }
    pub fn begin_word_load(
        &mut self,
        selection: EffectiveReaderSelection,
    ) -> Option<EffectiveWordRequest> {
        if self.words.pending.is_some()
            || self.completion_state().pending
            || self.status_state().pending
        {
            return None;
        }
        let command = self.freeze_selection(selection)?;
        self.words.attempt = self.words.attempt.checked_add(1)?;
        let request = EffectiveWordRequest {
            attempt: self.words.attempt,
            command,
            extras: None,
        };
        if self.words.selection == Some(selection)
            && self.words.error.is_some()
            && self.words.details.is_some()
        {
            return self.begin_extras(request);
        }
        self.dismiss_word();
        self.words.selection = Some(selection);
        self.words.pending = Some(request.clone());
        Some(request)
    }
    fn begin_extras(&mut self, mut request: EffectiveWordRequest) -> Option<EffectiveWordRequest> {
        let details = self.words.details.as_mut()?;
        request.extras = Some(WordExtras {
            check_verb: details.candidates.verb_base_to_check().is_some(),
            analyze_parts: details.token.surface.chars().nth(1).is_some(),
        });
        self.words.error = None;
        self.words.pending = Some(request.clone());
        Some(request)
    }

    pub(super) fn pending_extras(&self) -> Option<EffectiveWordRequest> {
        self.words
            .pending
            .as_ref()
            .filter(|r| r.extras.is_some())
            .cloned()
    }

    pub fn finish_word_request(
        &mut self,
        request: &EffectiveWordRequest,
        result: Result<Output, DocumentError>,
    ) -> bool {
        if self.words.pending.as_ref() != Some(request) {
            return false;
        }
        let selection = request.command.selection();
        let visible =
            self.words.selection == Some(selection) && self.selection_token(selection).is_some();
        self.words.pending = None;
        if let Some(extras) = &request.extras {
            if visible {
                let details = self.words.details.as_mut().expect("pending word extras");
                self.words.error = match result {
                    Ok(Output::WordExtrasLoaded(returned, parts, prefer))
                        if returned == selection
                            && (!prefer || extras.check_verb)
                            && crate::dictionary::valid_parts(&details.token.surface, &parts) =>
                    {
                        if prefer {
                            let base = details
                                .candidates
                                .dictionary_form
                                .clone()
                                .expect("checked verb base");
                            details.candidates.prefer_verb_base(&base);
                        }
                        details.lookup.parts = parts;
                        None
                    }
                    Err(error) => Some(error),
                    _ => Some(DocumentError::InvalidDocument),
                };
            }
            return true;
        }
        let partial = matches!(result, Ok(Output::WordDefinitions(..)));
        let result = match result {
            Ok(
                Output::WordLoaded(returned, details) | Output::WordDefinitions(returned, details),
            ) if returned == selection => self.compact_word(request, *details),
            Ok(_) => Err(DocumentError::InvalidDocument),
            Err(error) => Err(error),
        };
        if visible {
            match result {
                Ok(details) => {
                    for token in &mut self.current.as_mut().expect("visible page").view.tokens {
                        if token.surface == details.token.surface {
                            token.vocabulary = details.token.vocabulary;
                        }
                    }
                    self.words.details = Some(details);
                    self.words.error = None;
                    if partial {
                        self.begin_extras(request.clone());
                    }
                }
                Err(error) => self.words.error = Some(error),
            }
        }
        true
    }
    fn compact_word(
        &self,
        request: &EffectiveWordRequest,
        details: EffectiveReaderWordDetails,
    ) -> Result<EffectiveWordDetails, DocumentError> {
        let selection = request.command.selection();
        if details.last_seen_unix_ms.is_some_and(|date| date < 0)
            || &details.key != request.command.key()
            || !crate::dictionary::valid_parts(&details.token.surface, &details.parts)
            || details.token.segment_index != selection.segment_index
            || details.candidates.surface != details.token.surface
            || details.candidates.dictionary_form.as_deref()
                != details
                    .token
                    .metadata
                    .dictionary_form
                    .as_ref()
                    .map(Surface::as_str)
        {
            return Err(DocumentError::InvalidDocument);
        }
        let token = EffectivePageToken::from(details.token);
        // Authenticate all visible fields against the retained page; vocabulary
        // alone is allowed to have changed since the page read.
        if self.words.selection == Some(selection) {
            let expected = self
                .page()
                .filter(|page| page.identity == selection.page)
                .and_then(|page| {
                    page.tokens
                        .iter()
                        .find(|value| value.segment_index == selection.segment_index)
                });
            if !expected.is_some_and(|expected| {
                let mut expected = expected.clone();
                expected.vocabulary = token.vocabulary;
                expected == token
            }) {
                return Err(DocumentError::InvalidDocument);
            }
        }
        Ok(EffectiveWordDetails {
            lookup: crate::dictionary::DictionaryLookup::new(
                &details.candidates,
                details.parts,
                request.attempt,
            ),
            selection,
            token,
            encountered: details.encountered,
            last_seen_unix_ms: details.last_seen_unix_ms,
            bookmarked: details.bookmarked,
            seen_earlier_on_page: false,
            candidates: details.candidates,
        })
    }
}
