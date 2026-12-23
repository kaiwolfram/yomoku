use crux_core::Core;
use yomoku_core::{
    app::{Effect, Event, Yomoku},
    feedback::{FeedbackCategory, FeedbackDraft, FeedbackResult, FeedbackStatus},
};

#[test]
fn feedback_checks_unicode_character_limits_before_publishing() {
    let core = Core::<Yomoku>::new();
    core.process_event(Event::OpenSettings);
    assert!(core
        .process_event(Event::OpenFeedback)
        .iter()
        .any(|effect| matches!(effect, Effect::RefreshFeedbackRepository(_))));

    let draft = FeedbackDraft {
        category: FeedbackCategory::Feedback,
        title: "あ".repeat(255) + "a",
        body: "🙂".repeat(2048),
        versions: None,
    };
    let send = |draft| Event::SendFeedback {
        draft,
        created_at: 42,
    };
    for oversized in [
        FeedbackDraft {
            title: draft.title.clone() + " ",
            ..draft.clone()
        },
        FeedbackDraft {
            body: draft.body.clone() + "a",
            ..draft.clone()
        },
    ] {
        assert!(core.process_event(send(oversized)).is_empty());
        assert_eq!(core.view().feedback_status, Some(FeedbackStatus::Editing));
    }

    let effects = core.process_event(send(draft.clone()));
    assert!(effects.iter().any(|effect| matches!(
        effect,
        Effect::PublishFeedback(request) if request.operation.draft == draft
    )));
}

#[test]
fn feedback_requires_settings_and_retains_the_original_event_time_on_retry() {
    let core = Core::<Yomoku>::new();
    let draft = FeedbackDraft {
        category: FeedbackCategory::Feedback,
        title: "Short title".into(),
        body: "A useful detail".into(),
        versions: None,
    };
    let send = |draft, created_at| Event::SendFeedback { draft, created_at };
    assert!(core.process_event(Event::OpenFeedback).is_empty());
    assert!(core.process_event(send(draft.clone(), 42)).is_empty());
    core.process_event(Event::OpenSettings);
    assert!(core
        .process_event(Event::OpenFeedback)
        .iter()
        .any(|effect| matches!(effect, Effect::RefreshFeedbackRepository(_))));
    let mut blank = draft.clone();
    blank.body = "  ".into();
    assert!(core.process_event(send(blank, 42)).is_empty());

    let mut first = core.process_event(send(draft.clone(), 42));
    let request = first
        .iter_mut()
        .find_map(|effect| match effect {
            Effect::PublishFeedback(request) => Some(request),
            _ => None,
        })
        .unwrap();
    assert_eq!(request.operation.created_at, 42);
    assert_eq!(core.view().feedback_status, Some(FeedbackStatus::Sending));
    assert!(core.process_event(send(draft.clone(), 43)).is_empty());
    assert!(core.process_event(Event::CloseFeedback).is_empty());
    core.resolve(request, FeedbackResult::DeliveryFailed)
        .unwrap();
    assert_eq!(
        core.view().feedback_status,
        Some(FeedbackStatus::DeliveryFailed)
    );

    let mut retry = core.process_event(send(draft, 44));
    let request = retry
        .iter_mut()
        .find_map(|effect| match effect {
            Effect::PublishFeedback(request) => Some(request),
            _ => None,
        })
        .unwrap();
    assert_eq!(request.operation.created_at, 42);
    core.resolve(request, FeedbackResult::Sent).unwrap();
    assert_eq!(core.view().feedback_status, Some(FeedbackStatus::Sent));
    assert!(core.view().settings_open);
    core.process_event(Event::DismissFeedbackSent);
    assert!(core.view().feedback_status.is_none());
}
