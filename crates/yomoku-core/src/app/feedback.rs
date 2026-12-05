use super::*;
use crate::feedback::{
    FeedbackCategory, FeedbackResult, FeedbackStatus, PublishFeedback, MAX_FEEDBACK_BODY_BYTES,
    MAX_FEEDBACK_TITLE_BYTES,
};

impl Yomoku {
    pub(super) fn update_feedback(
        &self,
        event: &Event,
        model: &mut Model,
    ) -> Option<Command<Effect, Event>> {
        let open = !matches!(model.feedback_status, None | Some(FeedbackStatus::Sent));
        match event {
            Event::OpenFeedback => {
                if !model.settings_open || open {
                    return Some(Command::done());
                }
                model.feedback_status = Some(FeedbackStatus::Editing);
            }
            Event::CloseFeedback | Event::CloseSettings if open => {
                if model.feedback_status == Some(FeedbackStatus::Sending) {
                    return Some(Command::done());
                }
                model.feedback_status = None;
                model.feedback_attempt = None;
                model.settings_open = true;
            }
            Event::CloseFeedback => return Some(Command::done()),
            Event::EditFeedback => {
                if !matches!(
                    model.feedback_status,
                    Some(FeedbackStatus::DeliveryFailed | FeedbackStatus::SigningFailed)
                ) {
                    return Some(Command::done());
                }
                model.feedback_status = Some(FeedbackStatus::Editing);
            }
            Event::SendFeedback { draft, created_at } => {
                if !matches!(
                    model.feedback_status,
                    Some(
                        FeedbackStatus::Editing
                            | FeedbackStatus::DeliveryFailed
                            | FeedbackStatus::SigningFailed
                    )
                ) || draft.title.len() > MAX_FEEDBACK_TITLE_BYTES
                    || draft.body.len() > MAX_FEEDBACK_BODY_BYTES
                    || draft.title.trim().is_empty()
                    || draft.title.contains(['\n', '\r'])
                    || draft.body.trim().is_empty()
                    || (draft.category == FeedbackCategory::BugReport) != draft.versions.is_some()
                {
                    return Some(Command::done());
                }
                let mut draft = draft.clone();
                draft.title = draft.title.trim().to_owned();
                let created_at = model
                    .feedback_attempt
                    .as_ref()
                    .filter(|attempt| attempt.draft == draft)
                    .map_or(*created_at, |attempt| attempt.created_at);
                let operation = PublishFeedback { draft, created_at };
                model.feedback_attempt = Some(operation.clone());
                model.feedback_status = Some(FeedbackStatus::Sending);
                return Some(render::render().and(
                    Command::request_from_shell(operation).then_send(Event::FeedbackFinished),
                ));
            }
            Event::FeedbackFinished(result) => {
                if model.feedback_status != Some(FeedbackStatus::Sending) {
                    return Some(Command::done());
                }
                model.feedback_status = match result {
                    FeedbackResult::Sent => {
                        model.feedback_attempt = None;
                        model.settings_open = true;
                        Some(FeedbackStatus::Sent)
                    }
                    FeedbackResult::DeliveryFailed => Some(FeedbackStatus::DeliveryFailed),
                    FeedbackResult::SigningFailed => Some(FeedbackStatus::SigningFailed),
                };
            }
            Event::DismissFeedbackSent => {
                if model.feedback_status != Some(FeedbackStatus::Sent) {
                    return Some(Command::done());
                }
                model.feedback_status = None;
            }
            _ => return None,
        }
        Some(render::render())
    }
}
