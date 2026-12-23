use crux_core::Core;
use yomoku_core::app::{Destination, Effect, Event, ViewModel, Yomoku};

#[test]
fn destination_commands_update_view_and_request_one_render() {
    let core = Core::<Yomoku>::new();
    for destination in [
        Destination::Statistics,
        Destination::Vocabulary,
        Destination::Library,
    ] {
        let effects = core.process_event(Event::SelectDestination(destination));
        assert!(matches!(effects.as_slice(), [Effect::Render(_)]));
        assert_eq!(core.view().destination, destination);
    }
}

#[test]
fn reselecting_library_can_request_initial_render() {
    let core = Core::<Yomoku>::new();
    for _ in 0..2 {
        let effects = core.process_event(Event::SelectDestination(Destination::Library));
        assert!(matches!(effects.as_slice(), [Effect::Render(_)]));
        assert_eq!(core.view().destination, Destination::Library);
    }
}

#[test]
fn new_core_does_not_restore_transient_navigation() {
    let core = Core::<Yomoku>::new();
    let _ = core.process_event(Event::SelectDestination(Destination::Vocabulary));
    assert_eq!(
        Core::<Yomoku>::new().view().destination,
        Destination::Library
    );
    assert_eq!(core.view().destination, Destination::Vocabulary);
}

#[test]
fn settings_returns_to_each_selected_destination_and_is_not_restored() {
    let core = Core::<Yomoku>::new();
    for destination in [
        Destination::Library,
        Destination::Statistics,
        Destination::Vocabulary,
    ] {
        let _ = core.process_event(Event::SelectDestination(destination));
        for event in [
            Event::OpenSettings,
            Event::OpenSettings,
            Event::CloseSettings,
            Event::CloseSettings,
        ] {
            let effects = core.process_event(event.clone());
            assert!(matches!(effects.as_slice(), [Effect::Render(_)]));
            assert_eq!(core.view().destination, destination);
            assert_eq!(
                core.view().settings_open,
                matches!(event, Event::OpenSettings)
            );
        }
    }
    let _ = core.process_event(Event::OpenSettings);
    assert!(!Core::<Yomoku>::new().view().settings_open);
    let _ = core.process_event(Event::SelectDestination(Destination::Library));
    assert!(!core.view().settings_open);
}

#[test]
fn storage_commands_are_serialized_while_navigation_remains_available() {
    use yomoku_core::storage::{DocumentError, StorageOperation, StorageResult};
    let core = Core::<Yomoku>::new();
    let mut effects = core.process_event(Event::RefreshLibrary);
    assert!(core.view().storage_busy);
    assert!(core
        .process_event(Event::CreatePaste("duplicate".into()))
        .is_empty());
    let _ = core.process_event(Event::SelectDestination(Destination::Vocabulary));
    assert_eq!(core.view().destination, Destination::Vocabulary);
    let request = effects
        .iter_mut()
        .find_map(|effect| match effect {
            Effect::Storage(request) => Some(request),
            _ => None,
        })
        .unwrap();
    assert_eq!(request.operation, StorageOperation::List);
    core.resolve(request, StorageResult::Failed(DocumentError::Unavailable))
        .unwrap();
    assert!(!core.view().storage_busy);
    assert_eq!(core.view().document_error, Some(DocumentError::Unavailable));
    assert!(!core.process_event(Event::RefreshLibrary).is_empty());
    assert!(core.view().document_error.is_none());
}

#[test]
fn starts_in_library() {
    let core = Core::<Yomoku>::new();
    assert_eq!(
        core.view(),
        ViewModel {
            anki_added_notice: None,
            anki_settings: Default::default(),
            anki_setup: Default::default(),
            anki_entries: Vec::new(),
            anki_export: None,
            vocabulary: Default::default(),
            statistics: Default::default(),
            library_rename: None,
            library_word_distributions: None,
            library_word_error: None,
            library_delete_target: None,
            library_delete_error: None,

            completion_save_pending: false,
            completion_notice: None,
            book_completion_notice: None,
            destination: Destination::Library,
            settings_open: false,
            feedback_status: None,
            documents: vec![],
            library_sort: Default::default(),
            storage_busy: false,
            backup_storage_busy: false,
            document_error: None,
            content_route: yomoku_core::app::ContentRoute::Main,
            reader: None,
            reader_analysis: None,
            reader_word_marker: None,
            effective_reader_tokens: None,
            effective_reader_word: Some(Default::default()),
            effective_reader_status: Some(yomoku_core::effective_session::EffectiveStatusState {
                pending: false,
                busy: false,
                error: None
            }),
            dictionary_part_status: None,
            bookmark_write: None,
            reader_typography: None,
            page_length: None,
            import_summary: None,
        }
    );
}

#[test]
fn old_document_callback_cannot_release_a_newer_shared_storage_owner() {
    use yomoku_core::storage::{DocumentError, StorageResult};
    let core = Core::<Yomoku>::new();
    let mut first = core.process_event(Event::RefreshLibrary);
    let request = first
        .iter_mut()
        .find_map(|effect| match effect {
            Effect::Storage(request) => Some(request),
            _ => None,
        })
        .unwrap();
    core.resolve(request, StorageResult::Failed(DocumentError::Unavailable))
        .unwrap();
    let mut second = core.process_event(Event::RefreshLibrary);
    assert!(core.view().storage_busy);
    assert!(core
        .process_event(Event::StorageFinished(
            1,
            StorageResult::Failed(DocumentError::InvalidDocument)
        ))
        .is_empty());
    assert!(core.view().storage_busy);
    assert!(core.view().document_error.is_none());
    let request = second
        .iter_mut()
        .find_map(|effect| match effect {
            Effect::Storage(request) => Some(request),
            _ => None,
        })
        .unwrap();
    core.resolve(request, StorageResult::Failed(DocumentError::Unavailable))
        .unwrap();
    assert!(!core.view().storage_busy);
}
