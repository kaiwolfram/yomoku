//! Worker-owned import analysis. Factories may cross threads; analyzers never do.

use std::{
    sync::{mpsc, Arc, Mutex, Weak},
    time::{SystemTime, UNIX_EPOCH},
};

use yomoku_core::{
    analysis::{AnalysisProfile, ChapterAnalysis, ImportAnalysis, SplitMode},
    dictionary::{DictionaryCandidates, DictionaryPartContext},
    document::{ChapterText, PasteText, ReaderDocument, TextRange},
    imports::{EpubImport, SrtImport, TextEncoding, TxtImport},
    storage::{DocumentError, StorageResult},
};
use yomoku_import::txt::{TextEncoding as Decoding, TxtError};
use yomoku_storage::{
    EpubImportError, EpubImportOutcome, FilePreflight, ImportCancellation, PasteImportError,
    PasteImportOutcome, SrtImportError, SrtImportOutcome, Storage, StorageError, TxtImportError,
    TxtImportOutcome,
};

use crate::storage::{map_error, Job};

mod refinement;
use refinement::Refinement;
use yomoku_storage::dictionary::Dictionary;

/// A ready analyzer, created, reused and dropped exclusively on the FIFO worker.
/// Do not perform database work or publish provisional chapter IDs in `analyze`.
/// A closure capturing a Sudachi Analyzer implements this without requiring Send.
pub trait PasteAnalyzer {
    fn analyze(&mut self, chapter: &ChapterText) -> Result<ChapterAnalysis, DocumentError>;

    fn analyze_for_import(
        &mut self,
        chapter: &ChapterText,
    ) -> Result<ImportAnalysis, DocumentError> {
        self.analyze(chapter).map(ImportAnalysis::from)
    }

    /// Dictionary component analysis only. Implementations must honor the pinned
    /// import profile; a newer engine/dictionary cannot reinterpret old content.
    /// Import-only test factories may reject this capability.
    fn analyze_mode(
        &mut self,
        _chapter: &ChapterText,
        _mode: SplitMode,
        _profile: &AnalysisProfile,
    ) -> Result<ChapterAnalysis, DocumentError> {
        Err(DocumentError::Unavailable)
    }

    fn is_inflected_verb(&mut self, _text: &str, _range: Option<TextRange>, _base: &str) -> bool {
        false
    }
}

impl<F> PasteAnalyzer for F
where
    F: FnMut(&ChapterText) -> Result<ChapterAnalysis, DocumentError>,
{
    fn analyze(&mut self, chapter: &ChapterText) -> Result<ChapterAnalysis, DocumentError> {
        self(chapter)
    }
}

/// Load/verify platform assets here, before SQLite starts the import transaction.
/// A failed load is retryable. The factory is lazy even when Library is refreshed.
pub type AnalyzerLoader = Box<dyn FnMut() -> Result<Box<dyn PasteAnalyzer>, DocumentError> + Send>;

/// FIFO worker handle: queued cache policy/image reads and direct file cancellation.
/// Keeping this handle alive does not retain a closed bridge's worker or callback.
pub struct AnalyzerLifecycle {
    pub(crate) sender: Weak<mpsc::Sender<Job>>,
    pub(crate) file: Weak<FileImportControl>,
}

impl AnalyzerLifecycle {
    /// Cancel the currently accepted EPUB/TXT/SRT attempt directly, never through FIFO.
    /// Call off the UI thread: an in-flight COMMIT can hold the per-file gate.
    /// Stop batch submission until this call and the import result both finish.
    /// A successful commit remains Created/Existing; idle calls are harmless.
    pub fn cancel_file_import(&self) -> std::io::Result<()> {
        self.file.upgrade().ok_or_else(worker_closed)?.cancel();
        Ok(())
    }

    /// Background/UI-hidden releases the cache after earlier atomic operations.
    /// Imports accepted while hidden finish, then release their analyzer too.
    /// Foreground permits reuse, but never eagerly opens the dictionary.
    pub fn set_foreground(&self, foreground: bool) -> std::io::Result<()> {
        self.sender
            .upgrade()
            .ok_or_else(worker_closed)?
            .send(Job::Foreground(foreground))
            .map_err(|_| worker_closed())
    }
}

/// Published synchronously before enqueue, so cancellation also reaches work
/// waiting behind another FIFO job. Never hold this registry while taking the
/// per-file commit gate or delivering callbacks.
#[derive(Default)]
pub(crate) struct FileImportControl(Mutex<Option<Arc<ImportCancellation>>>);

impl FileImportControl {
    pub(crate) fn begin(&self) -> Arc<ImportCancellation> {
        let attempt = Arc::new(ImportCancellation::default());
        *self.0.lock().unwrap_or_else(|error| error.into_inner()) = Some(attempt.clone());
        attempt
    }

    pub(crate) fn finish(&self, attempt: &Arc<ImportCancellation>) {
        let mut current = self.0.lock().unwrap_or_else(|error| error.into_inner());
        if current
            .as_ref()
            .is_some_and(|value| Arc::ptr_eq(value, attempt))
        {
            *current = None;
        }
    }

    fn cancel(&self) {
        let attempt = self
            .0
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .clone();
        if let Some(attempt) = attempt {
            attempt.cancel();
        }
    }
}

pub(crate) fn worker_closed() -> std::io::Error {
    std::io::Error::new(std::io::ErrorKind::BrokenPipe, "import worker closed")
}

pub(crate) struct Imports {
    loader: AnalyzerLoader,
    analyzer: Option<Box<dyn PasteAnalyzer>>,
    foreground: bool,
}

impl Imports {
    pub(crate) fn new(loader: AnalyzerLoader) -> Self {
        Self {
            loader,
            analyzer: None,
            foreground: true,
        }
    }

    pub(crate) fn set_foreground(&mut self, foreground: bool) {
        self.foreground = foreground;
        self.release_if_hidden();
    }

    pub(crate) fn release_if_hidden(&mut self) {
        if !self.foreground {
            self.analyzer = None;
        }
    }

    pub(crate) fn rank_dictionary_candidates(
        &mut self,
        candidates: &mut DictionaryCandidates,
        context: Option<&DictionaryPartContext>,
    ) {
        candidates.rank_word_frequency();
        let Some(base) = candidates.verb_base_to_check().map(str::to_owned) else {
            return;
        };
        let (text, range) = match context {
            Some(part) => (part.surface.as_str(), Some(part.range)),
            None => (candidates.surface.as_str(), None),
        };
        if self.check_verb(text, range, &base).unwrap_or(false) {
            candidates.prefer_verb_base(&base);
        }
    }

    pub(crate) fn analyzer_ready(&self) -> bool {
        self.analyzer.is_some()
    }

    pub(crate) fn check_verb(
        &mut self,
        text: &str,
        range: Option<TextRange>,
        base: &str,
    ) -> Result<bool, DocumentError> {
        if self.analyzer.is_none() {
            self.analyzer = Some((self.loader)()?);
        }
        Ok(self
            .analyzer
            .as_mut()
            .expect("loaded analyzer")
            .is_inflected_verb(text, range, base))
    }

    /// Analyze a temporary chapter only; never publish its synthetic identity or persist analyses.
    pub(crate) fn vocabulary_forms(
        &mut self,
        surface: &str,
    ) -> Result<(Option<String>, Vec<yomoku_core::dictionary::DictionaryPart>), DocumentError> {
        let chapter = ChapterText {
            source_id: 1.try_into().expect("positive temporary ID"),
            chapter_id: 1.try_into().expect("positive temporary ID"),
            text: surface.to_owned(),
        };
        if self.analyzer.is_none() {
            self.analyzer = Some((self.loader)()?);
        }
        let result = (|| {
            let analyzer = self.analyzer.as_mut().expect("loaded analyzer");
            let full = analyzer.analyze(&chapter)?;
            full.validate(&chapter)
                .map_err(|_| DocumentError::InvalidDocument)?;
            if full.mode != SplitMode::C {
                return Err(DocumentError::InvalidDocument);
            }
            let base = full
                .tokens
                .iter()
                .find(|token| token.is_japanese && token.surface == surface)
                .and_then(|token| token.dictionary_form.as_ref())
                .map(|form| form.as_str().to_owned());
            let mut components = full.tokens;
            for mode in [SplitMode::A, SplitMode::B] {
                let analysis = analyzer.analyze_mode(&chapter, mode, &full.profile)?;
                analysis
                    .validate(&chapter)
                    .map_err(|_| DocumentError::InvalidDocument)?;
                if analysis.mode != mode || analysis.profile != full.profile {
                    return Err(DocumentError::InvalidDocument);
                }
                components.extend(analysis.tokens);
            }
            let forms = yomoku_core::dictionary::component_parts(
                components,
                yomoku_core::document::TextOffset::START,
            );
            Ok((base, forms))
        })();
        if result.is_err() {
            self.analyzer = None;
        }
        result
    }

    pub(crate) fn analyze_mode(
        &mut self,
        chapter: &ChapterText,
        mode: SplitMode,
        profile: &AnalysisProfile,
    ) -> Result<ChapterAnalysis, DocumentError> {
        if self.analyzer.is_none() {
            self.analyzer = Some((self.loader)()?);
        }
        let result = self
            .analyzer
            .as_mut()
            .expect("loaded analyzer")
            .analyze_mode(chapter, mode, profile);
        if result.is_err() {
            self.analyzer = None;
        }
        result
    }

    pub(crate) fn import_txt<'a>(
        &mut self,
        storage: &mut Storage,
        input: TxtImport,
        cancellation: &ImportCancellation,
        load_dictionary: impl FnOnce() -> Result<&'a Dictionary, DocumentError>,
    ) -> Result<StorageResult, DocumentError> {
        if cancellation.is_cancelled() {
            return Ok(StorageResult::ImportCancelled);
        }
        let selection = input.encoding.map(|encoding| match encoding {
            TextEncoding::Utf8 => Decoding::Utf8,
            TextEncoding::ShiftJis => Decoding::ShiftJis,
        });
        let preflight = storage
            .prepare_txt::<std::convert::Infallible>(
                &input.original_bytes,
                &input.filename,
                selection,
            )
            .map_err(|error| match error {
                TxtImportError::Parse(error) => map_txt_error(error),
                TxtImportError::Storage(error) => map_error(error),
                TxtImportError::Analysis(error) => match error {},
            })?;
        drop(input);
        let prepared = match preflight {
            FilePreflight::Existing(document) => {
                return Ok(if cancellation.is_cancelled() {
                    StorageResult::ImportCancelled
                } else {
                    StorageResult::Existing(document)
                })
            }
            FilePreflight::Prepared(prepared) => prepared,
        };
        if cancellation.is_cancelled() {
            return Ok(StorageResult::ImportCancelled);
        }
        if self.analyzer.is_none() {
            self.analyzer = Some((self.loader)()?);
        }
        let mut refinement = Refinement::new(load_dictionary()?)?;
        let analyzer = self.analyzer.as_mut().expect("loaded analyzer");
        match storage.import_prepared_txt(
            prepared,
            registration_timestamp()?,
            cancellation,
            |chapter| refinement.analyze(analyzer.as_mut(), chapter),
        ) {
            Ok(None) => Ok(StorageResult::ImportCancelled),
            Ok(Some(TxtImportOutcome::Created(imported))) => Ok(StorageResult::Created(
                imported
                    .document
                    .library_summary()
                    .map_err(|_| DocumentError::InvalidDocument)?,
            )),
            Ok(Some(TxtImportOutcome::Existing(document))) => Ok(StorageResult::Existing(document)),
            Err(TxtImportError::Parse(error)) => Err(map_txt_error(error)),
            Err(TxtImportError::Analysis(error)) => {
                self.analyzer = None;
                Err(error)
            }
            Err(TxtImportError::Storage(StorageError::InvalidAnalysis)) => {
                self.analyzer = None;
                Err(DocumentError::InvalidDocument)
            }
            Err(TxtImportError::Storage(error)) => Err(map_error(error)),
        }
    }

    pub(crate) fn import_srt<'a>(
        &mut self,
        storage: &mut Storage,
        input: SrtImport,
        cancellation: &ImportCancellation,
        load_dictionary: impl FnOnce() -> Result<&'a Dictionary, DocumentError>,
    ) -> Result<StorageResult, DocumentError> {
        if cancellation.is_cancelled() {
            return Ok(StorageResult::ImportCancelled);
        }
        let selection = input.encoding.map(|encoding| match encoding {
            TextEncoding::Utf8 => Decoding::Utf8,
            TextEncoding::ShiftJis => Decoding::ShiftJis,
        });
        let preflight = storage
            .prepare_srt::<std::convert::Infallible>(
                &input.original_bytes,
                &input.filename,
                selection,
            )
            .map_err(|error| match error {
                SrtImportError::Decode(error) => map_srt_decode_error(error),
                SrtImportError::Empty(_) => DocumentError::EmptySrt,
                SrtImportError::Storage(error) => map_error(error),
                SrtImportError::Analysis(error) => match error {},
            })?;
        drop(input);
        let prepared = match preflight {
            FilePreflight::Existing(document) => {
                return Ok(if cancellation.is_cancelled() {
                    StorageResult::ImportCancelled
                } else {
                    StorageResult::Existing(document)
                })
            }
            FilePreflight::Prepared(prepared) => prepared,
        };
        if cancellation.is_cancelled() {
            return Ok(StorageResult::ImportCancelled);
        }
        if self.analyzer.is_none() {
            self.analyzer = Some((self.loader)()?);
        }
        let mut refinement = Refinement::new(load_dictionary()?)?;
        let analyzer = self.analyzer.as_mut().expect("loaded analyzer");
        match storage.import_prepared_srt(
            prepared,
            registration_timestamp()?,
            cancellation,
            |chapter| refinement.analyze(analyzer.as_mut(), chapter),
        ) {
            Ok(None) => Ok(StorageResult::ImportCancelled),
            Ok(Some(SrtImportOutcome::Created(imported))) => Ok(StorageResult::Created(
                imported
                    .document
                    .library_summary()
                    .map_err(|_| DocumentError::InvalidDocument)?,
            )),
            Ok(Some(SrtImportOutcome::Existing(document))) => Ok(StorageResult::Existing(document)),
            Err(SrtImportError::Decode(error)) => Err(map_srt_decode_error(error)),
            Err(SrtImportError::Empty(_)) => Err(DocumentError::EmptySrt),
            Err(SrtImportError::Analysis(error)) => {
                self.analyzer = None;
                Err(error)
            }
            Err(SrtImportError::Storage(StorageError::InvalidAnalysis)) => {
                self.analyzer = None;
                Err(DocumentError::InvalidDocument)
            }
            Err(SrtImportError::Storage(error)) => Err(map_error(error)),
        }
    }

    pub(crate) fn import_epub<'a>(
        &mut self,
        storage: &mut Storage,
        input: EpubImport,
        cancellation: &ImportCancellation,
        load_dictionary: impl FnOnce() -> Result<&'a Dictionary, DocumentError>,
    ) -> Result<StorageResult, DocumentError> {
        if cancellation.is_cancelled() {
            return Ok(StorageResult::ImportCancelled);
        }
        let preflight = storage
            .prepare_epub::<std::convert::Infallible>(&input.original_bytes, &input.filename)
            .map_err(|error| match error {
                EpubImportError::Parse(_) => DocumentError::InvalidEpub,
                EpubImportError::Storage(error) => map_error(error),
                EpubImportError::Analysis(error) => match error {},
            })?;
        drop(input);
        let prepared = match preflight {
            FilePreflight::Existing(document) => {
                return Ok(if cancellation.is_cancelled() {
                    StorageResult::ImportCancelled
                } else {
                    StorageResult::Existing(document)
                })
            }
            FilePreflight::Prepared(prepared) => prepared,
        };
        if cancellation.is_cancelled() {
            return Ok(StorageResult::ImportCancelled);
        }
        if self.analyzer.is_none() {
            self.analyzer = Some((self.loader)()?);
        }
        let mut refinement = Refinement::new(load_dictionary()?)?;
        let analyzer = self.analyzer.as_mut().expect("loaded analyzer");
        match storage.import_prepared_epub(
            prepared,
            registration_timestamp()?,
            cancellation,
            |chapter| refinement.analyze(analyzer.as_mut(), chapter),
        ) {
            Ok(None) => Ok(StorageResult::ImportCancelled),
            Ok(Some(EpubImportOutcome::Created(imported))) => {
                let stored = imported.document;
                ReaderDocument {
                    document_id: stored.document_id,
                    title: stored.title,
                    finished_at_least_once: stored.finished_at_least_once,
                    read_override: stored.read_override,
                    reading_position: stored.reading_position,
                    formatting: Vec::new(),
                    images: Vec::new(),
                    chapters: stored
                        .chapters
                        .into_iter()
                        .map(|item| item.chapter)
                        .collect(),
                }
                .library_summary()
                .map(StorageResult::Created)
                .map_err(|_| DocumentError::InvalidDocument)
            }
            Ok(Some(EpubImportOutcome::Existing(document))) => {
                Ok(StorageResult::Existing(document))
            }
            Err(EpubImportError::Parse(_)) => Err(DocumentError::InvalidEpub),
            Err(EpubImportError::Analysis(error)) => {
                self.analyzer = None;
                Err(error)
            }
            Err(EpubImportError::Storage(StorageError::InvalidAnalysis)) => {
                self.analyzer = None;
                Err(DocumentError::InvalidDocument)
            }
            Err(EpubImportError::Storage(error)) => Err(map_error(error)),
        }
    }

    pub(crate) fn import<'a>(
        &mut self,
        storage: &mut Storage,
        paste: &PasteText,
        load_dictionary: impl FnOnce() -> Result<&'a Dictionary, DocumentError>,
    ) -> Result<StorageResult, DocumentError> {
        if let Some(document) = storage.find_imported_paste(paste).map_err(map_error)? {
            let mut summary = document
                .library_summary()
                .map_err(|_| DocumentError::InvalidDocument)?;
            summary.last_read_sequence = storage
                .last_read_sequence(document.document_id)
                .map_err(map_error)?;
            return Ok(StorageResult::Existing(summary));
        }
        if self.analyzer.is_none() {
            self.analyzer = Some((self.loader)()?);
        }
        // Wall time dates registration history; active reading uses a separate
        // monotonic clock and is never started/committed by an import.
        let timestamp = registration_timestamp()?;
        let mut refinement = Refinement::new(load_dictionary()?)?;
        let analyzer = self.analyzer.as_mut().expect("loaded analyzer");
        let result = storage.import_analyzed_paste(paste, timestamp, |chapter| {
            refinement.analyze(analyzer.as_mut(), chapter)
        });
        match result {
            Ok(PasteImportOutcome::Created(imported)) => Ok(StorageResult::Created(
                imported
                    .document
                    .library_summary()
                    .map_err(|_| DocumentError::InvalidDocument)?,
            )),
            Ok(PasteImportOutcome::Existing(document)) => {
                let mut summary = document
                    .library_summary()
                    .map_err(|_| DocumentError::InvalidDocument)?;
                summary.last_read_sequence = storage
                    .last_read_sequence(document.document_id)
                    .map_err(map_error)?;
                Ok(StorageResult::Existing(summary))
            }
            Err(PasteImportError::Analysis(error)) => {
                // A later attempt loads fresh state after any engine failure.
                self.analyzer = None;
                Err(error)
            }
            Err(PasteImportError::Storage(StorageError::InvalidAnalysis)) => {
                self.analyzer = None;
                Err(DocumentError::InvalidDocument)
            }
            Err(PasteImportError::Storage(error)) => Err(map_error(error)),
        }
    }
}

fn registration_timestamp() -> Result<i64, DocumentError> {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|duration| i64::try_from(duration.as_millis()).ok())
        .ok_or(DocumentError::Unavailable)
}

fn map_txt_error(error: TxtError) -> DocumentError {
    match error {
        TxtError::EncodingRequired => DocumentError::TxtEncodingRequired,
        TxtError::InvalidEncoding(Decoding::Utf8) => DocumentError::TxtInvalidUtf8,
        TxtError::InvalidEncoding(Decoding::ShiftJis) => DocumentError::TxtInvalidShiftJis,
        TxtError::UnsupportedEncoding => DocumentError::TxtUnsupportedEncoding,
        TxtError::Undecodable => DocumentError::TxtUndecodable,
        TxtError::EmptyText => DocumentError::EmptyTxt,
    }
}

fn map_srt_decode_error(error: TxtError) -> DocumentError {
    match error {
        TxtError::EncodingRequired => DocumentError::SrtEncodingRequired,
        TxtError::InvalidEncoding(Decoding::Utf8) => DocumentError::SrtInvalidUtf8,
        TxtError::InvalidEncoding(Decoding::ShiftJis) => DocumentError::SrtInvalidShiftJis,
        TxtError::UnsupportedEncoding => DocumentError::SrtUnsupportedEncoding,
        TxtError::Undecodable => DocumentError::SrtUndecodable,
        TxtError::EmptyText => DocumentError::EmptySrt,
    }
}
