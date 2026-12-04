use crux_core::capability::Operation;
use serde::{Deserialize, Serialize};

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
