//! Shared drill-down navigation and exact-surface status writes.
use super::*;
use crate::{
    anki::AnkiSelection,
    dictionary::{
        valid_parts, DictionaryCandidates, DictionaryLookup, DictionaryPartContext,
        DictionaryPartSelection, DictionaryPartStatusCommand, DictionaryQuery,
    },
    document::TextRange,
    reader::ReaderVocabulary,
    vocabulary::{Surface, VocabularyRow, VocabularyStatus, WordBookmarkCommand},
};

pub(super) struct DictionaryFrame {
    lookup: DictionaryLookup,
    candidates: DictionaryCandidates,
}

pub(super) struct PartStatus {
    selection: AnkiSelection,
    command: DictionaryPartStatusCommand,
    error: Option<DocumentError>,
}

pub(super) struct BookmarkWrite {
    selection: AnkiSelection,
    command: WordBookmarkCommand,
    error: Option<DocumentError>,
}

impl Model {
    fn dictionary_word_mut(
        &mut self,
        selection: AnkiSelection,
    ) -> Option<(&mut DictionaryLookup, &mut DictionaryCandidates)> {
        match selection {
            AnkiSelection::Effective {
                selection,
                lookup_revision,
            } => {
                if self.settings_open || self.content_route != ContentRoute::Reader {
                    return None;
                }
                let details = self.effective_reader.dictionary_word_mut(selection)?;
                if details.lookup.revision != lookup_revision {
                    return None;
                }
                Some((&mut details.lookup, &mut details.candidates))
            }
            AnkiSelection::Vocabulary(selection) => {
                if !self.vocabulary_visible() {
                    return None;
                }
                let word = self
                    .vocabulary
                    .word
                    .as_mut()
                    .filter(|word| word.selection == selection)?;
                Some((&mut word.lookup, word.candidates.as_mut()?))
            }
        }
    }

    fn next_dictionary_revision(&mut self, selection: AnkiSelection) -> Option<u64> {
        match selection {
            AnkiSelection::Effective { .. } => self.effective_reader.next_dictionary_revision(),
            AnkiSelection::Vocabulary(_) => self
                .vocabulary_request_sequence
                .checked_add(1)
                .inspect(|sequence| self.vocabulary_request_sequence = *sequence),
        }
    }

    fn apply_dictionary_revision(
        &mut self,
        selection: AnkiSelection,
        revision: u64,
    ) -> AnkiSelection {
        match selection {
            AnkiSelection::Effective { selection, .. } => AnkiSelection::Effective {
                selection,
                lookup_revision: revision,
            },
            AnkiSelection::Vocabulary(mut selection) => {
                selection.generation = revision;
                self.vocabulary
                    .word
                    .as_mut()
                    .expect("validated word")
                    .selection = selection;
                AnkiSelection::Vocabulary(selection)
            }
        }
    }

    fn dictionary_idle(&self) -> bool {
        !self.storage_busy()
            && !self.completion_pending()
            && !self.effective_mutation_pending()
            && self.vocabulary.word_status.is_none()
            && self.dictionary_part_status.is_none()
            && self.bookmark_write.is_none()
            && self.deferred_reader_event.is_none()
    }

    pub(super) fn bookmark_write_view(&self) -> Option<EffectiveStatusState> {
        self.bookmark_write
            .as_ref()
            .map(|write| EffectiveStatusState {
                pending: true,
                busy: matches!(self.pending_storage, PendingStorage::WordBookmark(_)),
                error: write.error,
            })
    }

    pub(super) fn dictionary_part_status_view(&self) -> Option<EffectiveStatusState> {
        self.dictionary_part_status
            .as_ref()
            .map(|status| EffectiveStatusState {
                pending: true,
                busy: matches!(
                    self.pending_storage,
                    PendingStorage::DictionaryPartStatus(_)
                ),
                error: status.error,
            })
    }
}

impl Yomoku {
    pub(super) fn update_dictionary_lookup(
        &self,
        event: &Event,
        model: &mut Model,
    ) -> Option<Command<Effect, Event>> {
        Some(match *event {
            Event::ChooseDictionaryPart { selection, part } if model.dictionary_idle() => {
                self.open_dictionary_part(selection, part, model)
            }
            Event::BackDictionaryPart(selection) => self.back_dictionary_part(selection, model),
            Event::RetryDictionaryPart(selection) if model.dictionary_idle() => {
                self.retry_dictionary_part(selection, model)
            }
            Event::SetDictionaryPartStatus {
                selection,
                status,
                occurred_at_unix_ms,
            } if model.dictionary_idle() => {
                self.set_dictionary_part_status(selection, status, occurred_at_unix_ms, model)
            }
            Event::RetryDictionaryPartStatus
                if !model.storage_busy()
                    && model
                        .dictionary_part_status
                        .as_ref()
                        .is_some_and(|write| write.error.is_some()) =>
            {
                self.dispatch_dictionary_part_status(model)
            }
            Event::CancelDictionaryPartStatus
                if !model.storage_busy() && model.dictionary_part_status.is_some() =>
            {
                model.dictionary_part_status = None;
                render::render()
            }
            Event::SetWordBookmark {
                selection,
                bookmarked,
                occurred_at_unix_ms,
            } if model.dictionary_idle() => {
                self.set_word_bookmark(selection, bookmarked, occurred_at_unix_ms, model)
            }
            Event::RetryWordBookmark
                if !model.storage_busy()
                    && model
                        .bookmark_write
                        .as_ref()
                        .is_some_and(|write| write.error.is_some()) =>
            {
                self.dispatch_word_bookmark(model)
            }
            Event::CancelWordBookmark
                if !model.storage_busy() && model.bookmark_write.is_some() =>
            {
                model.bookmark_write = None;
                render::render()
            }
            Event::SetWordBookmark { .. }
            | Event::RetryWordBookmark
            | Event::CancelWordBookmark => Command::done(),
            Event::ChooseDictionaryPart { .. }
            | Event::RetryDictionaryPart(_)
            | Event::SetDictionaryPartStatus { .. }
            | Event::RetryDictionaryPartStatus
            | Event::CancelDictionaryPartStatus => Command::done(),
            _ => return None,
        })
    }

    fn open_dictionary_part(
        &self,
        selection: AnkiSelection,
        index: u64,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        let root_surface = model
            .dictionary_parents
            .first()
            .map(|frame| frame.lookup.query.surface.clone());
        let Some((lookup, _)) = model.dictionary_word_mut(selection) else {
            return Command::done();
        };
        if lookup.loading || lookup.error.is_some() {
            return Command::done();
        }
        let Some(part) = usize::try_from(index)
            .ok()
            .and_then(|index| lookup.parts.get(index))
        else {
            return Command::done();
        };
        let offset = lookup
            .part
            .as_ref()
            .map_or(0, |part| i64::from(part.range.start));
        let Ok(start) = (offset + i64::from(part.range.start)).try_into() else {
            return Command::done();
        };
        let Ok(end) = (offset + i64::from(part.range.end)).try_into() else {
            return Command::done();
        };
        let range = TextRange { start, end };
        let root_surface = root_surface.unwrap_or_else(|| lookup.query.surface.clone());
        if range.slice(&root_surface) != Ok(part.surface.as_str()) {
            return Command::done();
        }
        let query = DictionaryQuery {
            surface: part.surface.clone(),
            dictionary_form: part.dictionary_form.clone(),
        };
        let Some(revision) = model.next_dictionary_revision(selection) else {
            return Command::done();
        };
        let (lookup, candidates) = model
            .dictionary_word_mut(selection)
            .expect("validated word");
        let parent = DictionaryFrame {
            lookup: std::mem::replace(
                lookup,
                DictionaryLookup {
                    query: query.clone(),
                    parts: Vec::new(),
                    part: Some(DictionaryPartSelection { range, row: None }),
                    frame_id: revision,
                    revision,
                    loading: true,
                    error: None,
                },
            ),
            candidates: std::mem::replace(
                candidates,
                DictionaryCandidates {
                    surface: query.surface.clone(),
                    dictionary_form: query.dictionary_form.clone(),
                    words: Vec::new(),
                    names: Vec::new(),
                },
            ),
        };
        model.dictionary_parents.push(parent);
        let selection = model.apply_dictionary_revision(selection, revision);
        self.dispatch_dictionary_lookup(
            selection,
            query,
            DictionaryPartContext {
                surface: root_surface,
                range,
            },
            model,
        )
    }

    fn back_dictionary_part(
        &self,
        selection: AnkiSelection,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        if model.dictionary_parents.is_empty()
            || !model
                .dictionary_word_mut(selection)
                .is_some_and(|(lookup, _)| lookup.part.is_some())
        {
            return Command::done();
        }
        let Some(revision) = model.next_dictionary_revision(selection) else {
            return Command::done();
        };
        let parent = model.dictionary_parents.pop().expect("validated parent");
        let (lookup, candidates) = model
            .dictionary_word_mut(selection)
            .expect("validated word");
        *lookup = parent.lookup;
        lookup.revision = revision;
        *candidates = parent.candidates;
        model.apply_dictionary_revision(selection, revision);
        render::render()
    }

    fn retry_dictionary_part(
        &self,
        selection: AnkiSelection,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        let Some(surface) = model
            .dictionary_parents
            .first()
            .map(|frame| frame.lookup.query.surface.clone())
        else {
            return Command::done();
        };
        let Some((lookup, _)) = model.dictionary_word_mut(selection) else {
            return Command::done();
        };
        let Some(part) = lookup.part.as_ref().filter(|_| lookup.error.is_some()) else {
            return Command::done();
        };
        let context = DictionaryPartContext {
            surface,
            range: part.range,
        };
        let query = lookup.query.clone();
        let Some(revision) = model.next_dictionary_revision(selection) else {
            return Command::done();
        };
        let (lookup, _) = model
            .dictionary_word_mut(selection)
            .expect("validated word");
        lookup.error = None;
        lookup.loading = true;
        lookup.revision = revision;
        let selection = model.apply_dictionary_revision(selection, revision);
        self.dispatch_dictionary_lookup(selection, query, context, model)
    }

    fn dispatch_dictionary_lookup(
        &self,
        selection: AnkiSelection,
        query: DictionaryQuery,
        context: DictionaryPartContext,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        model.pending_storage = PendingStorage::DictionaryLookup(selection, query.clone());
        render::render().and(
            Command::request_from_shell(StorageOperation::LookupDictionary(query, context))
                .then_send(move |result| Event::DictionaryLookupFinished(selection, result)),
        )
    }

    pub(super) fn finish_dictionary_lookup(
        &self,
        selection: AnkiSelection,
        result: StorageResult,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        let PendingStorage::DictionaryLookup(owner, query) = &model.pending_storage else {
            return Command::done();
        };
        if *owner != selection {
            return Command::done();
        }
        let query = query.clone();
        model.pending_storage = PendingStorage::Idle;
        if let Some((lookup, candidates)) = model.dictionary_word_mut(selection) {
            lookup.loading = false;
            match result {
                StorageResult::DictionaryLoaded(found)
                    if found.candidates.surface == query.surface
                        && found.candidates.dictionary_form == query.dictionary_form
                        && valid_parts(&query.surface, &found.parts)
                        && found
                            .row
                            .as_ref()
                            .is_none_or(|row| row.surface == query.surface) =>
                {
                    lookup.parts = found.parts;
                    lookup.part.as_mut().expect("loaded part").row = found.row;
                    *candidates = found.candidates;
                }
                StorageResult::Failed(error) => lookup.error = Some(error),
                _ => lookup.error = Some(DocumentError::InvalidDocument),
            }
        }
        render::render()
    }

    fn set_dictionary_part_status(
        &self,
        selection: AnkiSelection,
        status: VocabularyStatus,
        occurred_at_unix_ms: i64,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        let Some((lookup, _)) = model.dictionary_word_mut(selection) else {
            return Command::done();
        };
        let Some(part) = lookup
            .part
            .as_ref()
            .filter(|_| !lookup.loading && lookup.error.is_none())
        else {
            return Command::done();
        };
        let current = part
            .row
            .as_ref()
            .map_or(VocabularyStatus::New, |row| row.status);
        if current == status || occurred_at_unix_ms < 0 {
            return Command::done();
        }
        let Ok(surface) = Surface::new(&lookup.query.surface) else {
            return Command::done();
        };
        model.dictionary_part_status = Some(PartStatus {
            selection,
            command: DictionaryPartStatusCommand {
                surface,
                expected_id: part.row.as_ref().map(|row| row.id),
                status,
                occurred_at_unix_ms,
            },
            error: None,
        });
        self.dispatch_dictionary_part_status(model)
    }

    fn dispatch_dictionary_part_status(&self, model: &mut Model) -> Command<Effect, Event> {
        let write = model
            .dictionary_part_status
            .as_mut()
            .expect("validated pending status");
        let Some(attempt) = model.storage_sequence.checked_add(1) else {
            write.error = Some(DocumentError::Unavailable);
            return render::render();
        };
        write.error = None;
        let command = write.command.clone();
        model.storage_sequence = attempt;
        model.pending_storage = PendingStorage::DictionaryPartStatus(attempt);
        render::render().and(
            Command::request_from_shell(StorageOperation::SetDictionaryPartStatus(command))
                .then_send(move |result| Event::DictionaryPartStatusFinished(attempt, result)),
        )
    }

    pub(super) fn finish_dictionary_part_status(
        &self,
        attempt: u64,
        result: StorageResult,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        if !matches!(model.pending_storage, PendingStorage::DictionaryPartStatus(active) if active == attempt)
        {
            return Command::done();
        }
        model.pending_storage = PendingStorage::Idle;
        let write = model
            .dictionary_part_status
            .as_mut()
            .expect("pending status");
        let (row, previous) = match result {
            StorageResult::DictionaryPartStatusChanged { row, previous }
                if row.surface == write.command.surface.as_str()
                    && row.status == write.command.status
                    && write.command.expected_id.is_none_or(|id| id == row.id) =>
            {
                (row, previous)
            }
            result => {
                write.error = Some(match result {
                    StorageResult::Failed(error) => error,
                    _ => DocumentError::InvalidDocument,
                });
                return render::render();
            }
        };
        let selection = write.selection;
        model.dictionary_part_status = None;
        if let Some((lookup, _)) = model.dictionary_word_mut(selection) {
            lookup.part.as_mut().expect("saved part").row = Some(row.clone());
        }
        model.effective_reader.apply_surface_status(
            &row.surface,
            ReaderVocabulary {
                id: row.id,
                status: row.status,
            },
        );
        model.invalidate_statistics();
        model.invalidate_library_words();
        let query = &model.vocabulary.query;
        if row.surface.starts_with(&query.prefix) {
            let matched_before = previous.is_some_and(|status| query.matches_status(status))
                && (!query.bookmarked_only || row.bookmarked);
            let matches_now = query.matches_row(&row);
            if matched_before != matches_now && model.vocabulary.matching_count.is_some() {
                if model.vocabulary_visible() {
                    return self.refresh_vocabulary_prefix(model);
                }
                model.invalidate_vocabulary();
            } else if matches_now {
                model.patch_vocabulary_status(row.id, row.status);
            }
        }
        render::render()
    }
}

impl Yomoku {
    fn set_word_bookmark(
        &self,
        selection: AnkiSelection,
        bookmarked: bool,
        occurred_at_unix_ms: i64,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        let Some((lookup, _)) = model.dictionary_word_mut(selection) else {
            return Command::done();
        };
        if lookup.loading || lookup.error.is_some() || occurred_at_unix_ms < 0 {
            return Command::done();
        }
        let Ok(surface) = Surface::new(&lookup.query.surface) else {
            return Command::done();
        };
        let (expected_id, current) = if let Some(part) = &lookup.part {
            (
                part.row.as_ref().map(|row| row.id),
                part.row.as_ref().is_some_and(|row| row.bookmarked),
            )
        } else {
            match selection {
                AnkiSelection::Effective { selection, .. } => {
                    let details = model
                        .effective_reader
                        .dictionary_word_mut(selection)
                        .expect("validated reader word");
                    (
                        details.token.vocabulary.map(|entry| entry.id),
                        details.bookmarked,
                    )
                }
                AnkiSelection::Vocabulary(_) => {
                    let row = &model
                        .vocabulary
                        .word
                        .as_ref()
                        .expect("validated vocabulary word")
                        .row;
                    (Some(row.id), row.bookmarked)
                }
            }
        };
        if current == bookmarked {
            return Command::done();
        }
        model.bookmark_write = Some(BookmarkWrite {
            selection,
            command: WordBookmarkCommand {
                surface,
                expected_id,
                bookmarked,
                occurred_at_unix_ms,
            },
            error: None,
        });
        self.dispatch_word_bookmark(model)
    }

    fn dispatch_word_bookmark(&self, model: &mut Model) -> Command<Effect, Event> {
        let write = model
            .bookmark_write
            .as_mut()
            .expect("pending bookmark write");
        let Some(attempt) = model.storage_sequence.checked_add(1) else {
            write.error = Some(DocumentError::Unavailable);
            return render::render();
        };
        write.error = None;
        let command = write.command.clone();
        model.storage_sequence = attempt;
        model.pending_storage = PendingStorage::WordBookmark(attempt);
        render::render().and(
            Command::request_from_shell(StorageOperation::SetWordBookmark(command))
                .then_send(move |result| Event::WordBookmarkFinished(attempt, result)),
        )
    }

    pub(super) fn finish_word_bookmark(
        &self,
        attempt: u64,
        result: StorageResult,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        if !matches!(model.pending_storage, PendingStorage::WordBookmark(active) if active == attempt)
        {
            return Command::done();
        }
        model.pending_storage = PendingStorage::Idle;
        let write = model
            .bookmark_write
            .as_mut()
            .expect("pending bookmark write");
        let row = match result {
            StorageResult::WordBookmarkChanged { row, .. }
                if row.surface == write.command.surface.as_str()
                    && row.bookmarked == write.command.bookmarked
                    && write.command.expected_id.is_none_or(|id| id == row.id) =>
            {
                row
            }
            result => {
                write.error = Some(match result {
                    StorageResult::Failed(error) => error,
                    _ => DocumentError::InvalidDocument,
                });
                return render::render();
            }
        };
        let write = model
            .bookmark_write
            .take()
            .expect("validated bookmark write");
        model.effective_reader.apply_surface_status(
            &row.surface,
            ReaderVocabulary {
                id: row.id,
                status: row.status,
            },
        );
        model.effective_reader.apply_surface_bookmark(&row);
        if let Some(word) = model
            .vocabulary
            .word
            .as_mut()
            .filter(|word| word.row.id == row.id)
        {
            word.row = row.clone();
        }
        if let Some((lookup, _)) = model.dictionary_word_mut(write.selection) {
            if lookup.query.surface == row.surface {
                if let Some(part) = &mut lookup.part {
                    part.row = Some(row.clone());
                }
            }
        }
        if write.command.expected_id.is_none() {
            model.invalidate_statistics();
            model.invalidate_library_words();
        }
        self.refresh_after_bookmark(model, row, write.command.expected_id.is_some())
    }

    fn refresh_after_bookmark(
        &self,
        model: &mut Model,
        row: VocabularyRow,
        existed: bool,
    ) -> Command<Effect, Event> {
        // Compare with the accepted command rather than a retried write's storage result.
        let query = &model.vocabulary.query;
        let mut before = row.clone();
        before.bookmarked = !row.bookmarked;
        let matched_before = existed && query.matches_row(&before);
        let matches_now = query.matches_row(&row);
        if matched_before != matches_now && model.vocabulary.matching_count.is_some() {
            if model.vocabulary_visible() {
                return self.refresh_vocabulary_prefix(model);
            }
            model.invalidate_vocabulary();
        } else if matches_now {
            model.patch_vocabulary_bookmark(row.id, row.bookmarked);
        }
        render::render()
    }
}
