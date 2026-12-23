use crux_core::capability::Operation;
use serde::{Deserialize, Serialize};

// Match the Android form. Count Unicode scalar values.
pub(crate) const MAX_FEEDBACK_TITLE_CHARACTERS: usize = 256;
pub(crate) const MAX_FEEDBACK_BODY_CHARACTERS: usize = 2048;

#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[repr(C)]
pub enum FeedbackCategory {
    BugReport,
    FeatureRequest,
    Feedback,
}

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct FeedbackVersions {
    pub yomoku: String,
    pub android: String,
}

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
pub struct FeedbackDraft {
    pub category: FeedbackCategory,
    pub title: String,
    pub body: String,
    pub versions: Option<FeedbackVersions>,
}

#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[cfg_attr(feature = "facet_typegen", derive(facet::Facet))]
#[repr(C)]
pub enum FeedbackStatus {
    Editing,
    Sending,
    DeliveryFailed,
    SigningFailed,
    Sent,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RefreshFeedbackRepository;

impl Operation for RefreshFeedbackRepository {
    type Output = ();
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PublishFeedback {
    pub draft: FeedbackDraft,
    pub created_at: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FeedbackResult {
    Sent,
    DeliveryFailed,
    SigningFailed,
}

impl Operation for PublishFeedback {
    type Output = FeedbackResult;
}
