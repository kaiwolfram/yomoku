//! Effective commands use the shared SQLite connection, FIFO queue and dictionary.

use std::sync::Arc;

use yomoku_core::{
    effective_storage::{EffectiveStorageOperation, EffectiveStorageResult},
    reader::ReaderAnalysis,
    storage::DocumentError,
};
use yomoku_storage::{dictionary::Dictionary, Storage};

use crate::imports::Imports;

use super::{map_error, map_word_error, word_dictionary, WordDictionaryLoader};

pub(super) fn execute(
    storage: &mut Storage,
    imports: &mut Imports,
    dictionary: &mut Option<Dictionary>,
    word_loader: &mut WordDictionaryLoader,
    operation: EffectiveStorageOperation,
) -> Result<EffectiveStorageResult, DocumentError> {
    match operation {
        EffectiveStorageOperation::LoadTokens(request) => {
            let base = request.base();
            let snapshot = storage
                .load_effective_reader_tokens(base.document_id, base.page)
                .map_err(map_error)?
                .ok_or(DocumentError::NotFound)?;
            let analysis = snapshot
                .segmentation
                .as_ref()
                .map_or(ReaderAnalysis::Missing, |segmentation| {
                    ReaderAnalysis::Available(segmentation.original_analysis_id)
                });
            if analysis != base.analysis {
                return Err(DocumentError::InvalidDocument);
            }
            Ok(EffectiveStorageResult::TokensLoaded(request, snapshot))
        }
        EffectiveStorageOperation::SetStatus {
            command,
            vocabulary_id,
            status,
            occurred_at_unix_ms,
        } => storage
            .set_effective_reader_status(
                command.key(),
                command.selection().segment_index,
                vocabulary_id,
                status,
                occurred_at_unix_ms,
            )
            .map(|entry| EffectiveStorageResult::StatusChanged(command.selection(), entry))
            .map_err(|error| map_word_error(error, dictionary)),
        EffectiveStorageOperation::LoadWord(command) => {
            let selection = command.selection();
            let key = command.key();
            storage
                .save_reader_word_marker(key.document_id, command.anchor())
                .map_err(map_error)?
                .ok_or(DocumentError::NotFound)?;
            let (mut details, missing_parts) = storage
                .begin_reader_word(
                    word_dictionary(dictionary, word_loader)?,
                    key,
                    selection.segment_index,
                )
                .map_err(|error| map_word_error(error, dictionary))?
                .ok_or(DocumentError::NotFound)?;
            details.candidates.rank_word_frequency();
            let base = details.candidates.verb_base_to_check();
            if missing_parts || (base.is_some() && !imports.analyzer_ready()) {
                return Ok(EffectiveStorageResult::WordDefinitions(
                    selection,
                    Box::new(details),
                ));
            }
            if let Some(base) = base.map(str::to_owned) {
                if imports.check_verb(&details.token.surface, None, &base)? {
                    details.candidates.prefer_verb_base(&base);
                }
            }
            Ok(EffectiveStorageResult::WordLoaded(
                selection,
                Box::new(details),
            ))
        }
        EffectiveStorageOperation::LoadWordExtras {
            command,
            check_verb,
            analyze_parts,
        } => {
            let key = command.key();
            let selection = command.selection();
            if analyze_parts {
                ensure_components(storage, imports, key)?;
            }
            let (token, parts) = storage
                .load_reader_parts(
                    word_dictionary(dictionary, word_loader)?,
                    key,
                    selection.segment_index,
                )
                .map_err(|error| map_word_error(error, dictionary))?;
            let prefer = if check_verb {
                let base = token
                    .metadata
                    .dictionary_form
                    .as_ref()
                    .ok_or(DocumentError::InvalidDocument)?;
                imports.check_verb(&token.surface, None, base.as_str())?
            } else {
                false
            };
            Ok(EffectiveStorageResult::WordExtrasLoaded(
                selection, parts, prefer,
            ))
        }

        EffectiveStorageOperation::PrepareCompletion { intent, command } => storage
            .prepare_effective_page_completion(intent, command.key())
            .map(|prepared| EffectiveStorageResult::CompletionPrepared(Arc::new(prepared)))
            .map_err(map_error),
        EffectiveStorageOperation::CompletePage(prepared) => {
            let (outcome, document) = storage
                .commit_effective_page_completion(&prepared)
                .map_err(map_error)?;
            let document = match document {
                Some(document) => document,
                None => {
                    storage
                        .load_document_reader_snapshot(prepared.completion().document_id)
                        .map_err(map_error)?
                        .ok_or(DocumentError::NotFound)?
                        .document
                }
            };
            Ok(EffectiveStorageResult::PageCompleted(document, outcome))
        }
    }
}

fn ensure_components(
    storage: &mut Storage,
    imports: &mut Imports,
    key: &yomoku_core::effective_reader::EffectiveReaderTokenKey,
) -> Result<(), DocumentError> {
    use yomoku_core::analysis::SplitMode;
    let mut component_chapter = None;
    for mode in [SplitMode::A, SplitMode::B] {
        if !storage
            .has_component_analysis(key.page.chapter_id, &key.segmentation.profile, mode)
            .map_err(map_error)?
        {
            if component_chapter.is_none() {
                component_chapter = Some(
                    storage
                        .load_reader_chapter(key.document_id, key.page.chapter_id)
                        .map_err(map_error)?
                        .ok_or(DocumentError::NotFound)?,
                );
            }
            let chapter = component_chapter.as_ref().expect("loaded chapter");
            let analysis = imports.analyze_mode(chapter, mode, &key.segmentation.profile)?;
            analysis
                .validate(chapter)
                .map_err(|_| DocumentError::InvalidDocument)?;
            if analysis.mode != mode || analysis.profile != key.segmentation.profile {
                return Err(DocumentError::InvalidDocument);
            }
            storage
                .store_chapter_analysis(chapter.chapter_id, &analysis)
                .map_err(map_error)?;
        }
    }
    Ok(())
}
