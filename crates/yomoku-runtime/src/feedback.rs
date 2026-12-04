use std::{collections::BTreeSet, sync::mpsc::Sender, time::Duration};

use crux_core::middleware::{EffectMiddleware, EffectResolver};
use futures::future::join_all;
use nostr_sdk::prelude::*;
use tokio::time::timeout;
use yomoku_core::feedback::{FeedbackCategory, FeedbackResult, PublishFeedback};

use crate::storage::Job;

const OWNER: &str = "580f0316cb7f0057825e0915c0a3328b21fa8ff9bdc84be91c6b09f48b8d7e9e";
const REPOSITORY: &str = "yomoku";
const BOOTSTRAP_RELAY: &str = "wss://relay.ngit.dev";
const DISCOVERY_TIMEOUT: Duration = Duration::from_secs(5);
const PUBLISH_TIMEOUT: Duration = Duration::from_secs(10);

pub struct FeedbackEffects(pub(crate) Sender<Job>);

impl EffectMiddleware for FeedbackEffects {
    type Op = PublishFeedback;

    fn try_process_effect(&self, operation: Self::Op, resolver: EffectResolver<FeedbackResult>) {
        assert!(
            self.0.send(Job::Feedback(operation, resolver)).is_ok(),
            "storage worker exited unexpectedly"
        );
    }
}

pub(crate) async fn publish(operation: PublishFeedback, keys: Keys) -> FeedbackResult {
    let owner = PublicKey::from_hex(OWNER).expect("Yomoku owner public key");
    let bootstrap = RelayUrl::parse(BOOTSTRAP_RELAY).expect("ngit relay URL");
    let Some(event) = issue(&operation, owner, &keys) else {
        return FeedbackResult::SigningFailed;
    };
    if deliver(&event, owner, &bootstrap).await {
        FeedbackResult::Sent
    } else {
        FeedbackResult::DeliveryFailed
    }
}

fn issue(operation: &PublishFeedback, owner: PublicKey, keys: &Keys) -> Option<Event> {
    let draft = &operation.draft;
    let (label, body) = match draft.category {
        FeedbackCategory::BugReport => {
            let versions = draft.versions.as_ref()?;
            (
                "bug",
                format!(
                    "{}\n\nYomoku version: {}\nAndroid version: {}",
                    draft.body, versions.yomoku, versions.android
                ),
            )
        }
        FeedbackCategory::FeatureRequest => ("feature-request", draft.body.clone()),
        FeedbackCategory::Feedback => ("feedback", draft.body.clone()),
    };
    let address = format!(
        "{}:{owner}:{REPOSITORY}",
        Kind::GitRepoAnnouncement.as_u16()
    );
    EventBuilder::new(Kind::GitIssue, body)
        .tags([
            Tag::custom("a", [address]),
            Tag::public_key(owner),
            Tag::custom("subject", [draft.title.as_str()]),
            Tag::hashtag(label),
        ])
        .custom_created_at(Timestamp::from_secs(operation.created_at))
        .finalize(keys)
        .ok()
}

async fn deliver(event: &Event, owner: PublicKey, bootstrap: &RelayUrl) -> bool {
    let client = Client::new();
    let announcement = match timeout(DISCOVERY_TIMEOUT, discover(&client, owner, bootstrap)).await {
        Ok(announcement) => announcement,
        Err(_) => {
            // A cancelled handshake can leave the SDK relay marked as connecting.
            // Start the fallback with a fresh connection in that case.
            let _ = client.remove_all_relays().force().await;
            None
        }
    };
    let targets = publication_targets(bootstrap, announcement.as_ref());
    let results = join_all(
        targets
            .iter()
            .map(|target| timeout(PUBLISH_TIMEOUT, publish_to(&client, target, event))),
    )
    .await;
    client.shutdown().await;
    results.into_iter().any(|result| matches!(result, Ok(true)))
}

async fn discover(client: &Client, owner: PublicKey, bootstrap: &RelayUrl) -> Option<Event> {
    connect(client, bootstrap, DISCOVERY_TIMEOUT).await?;
    let filter = Filter::new()
        .kind(Kind::GitRepoAnnouncement)
        .author(owner)
        .identifier(REPOSITORY)
        .limit(1);
    let events = client
        .fetch_events(vec![(bootstrap, vec![filter])])
        .timeout(DISCOVERY_TIMEOUT)
        .await
        .ok()?;
    events
        .into_iter()
        .filter(|event| {
            event.kind == Kind::GitRepoAnnouncement
                && event.pubkey == owner
                && event.tags.identifier().as_deref() == Some(REPOSITORY)
                && event.verify().is_ok()
        })
        .max_by(|a, b| {
            a.created_at
                .cmp(&b.created_at)
                .then_with(|| b.id.cmp(&a.id))
        })
}

fn publication_targets(bootstrap: &RelayUrl, announcement: Option<&Event>) -> BTreeSet<RelayUrl> {
    std::iter::once(bootstrap.clone())
        .chain(announcement.into_iter().flat_map(|event| {
            event
                .tags
                .iter()
                .filter_map(|tag| tag.as_slice().split_first())
                .filter(|(name, _)| name.as_str() == "relays")
                .flat_map(|(_, urls)| urls.iter().filter_map(|url| RelayUrl::parse(url).ok()))
        }))
        .collect()
}

async fn connect(client: &Client, url: &RelayUrl, deadline: Duration) -> Option<Relay> {
    client.add_relay(url).reconnect(false).await.ok()?;
    let relay = client.relay(url).await.ok()??;
    relay.try_connect().timeout(deadline).await.ok()?;
    Some(relay)
}

async fn publish_to(client: &Client, url: &RelayUrl, event: &Event) -> bool {
    let Some(relay) = connect(client, url, PUBLISH_TIMEOUT).await else {
        return false;
    };
    relay
        .send_event(event)
        .ok_timeout(PUBLISH_TIMEOUT)
        .await
        .is_ok_and(|output| output.status().is_ack())
}

#[cfg(test)]
mod tests {
    use std::{future::Future, net::SocketAddr, pin::Pin};

    use nostr_sdk::local_relay::{LocalRelay, MockRelay, WritePolicy, WritePolicyResult};
    use yomoku_core::feedback::{FeedbackDraft, FeedbackVersions};

    use super::*;

    fn draft(category: FeedbackCategory) -> PublishFeedback {
        PublishFeedback {
            draft: FeedbackDraft {
                category,
                title: "読み込み".into(),
                body: "Some details\n\n- second paragraph".into(),
                versions: (category == FeedbackCategory::BugReport).then(|| FeedbackVersions {
                    yomoku: "1.2.3".into(),
                    android: "17".into(),
                }),
            },
            created_at: Timestamp::now().as_secs(),
        }
    }

    #[test]
    fn issue_contains_the_repository_category_title_and_bug_versions() {
        let owner = PublicKey::from_hex(OWNER).unwrap();
        let keys = Keys::generate();
        let operation = draft(FeedbackCategory::BugReport);
        let event = issue(&operation, owner, &keys).unwrap();
        assert_eq!(event.kind, Kind::GitIssue);
        assert_eq!(event.pubkey, keys.public_key());
        event.verify().unwrap();
        let tags: Vec<_> = event.tags.iter().map(|tag| tag.as_slice()).collect();
        let address = format!("30617:{OWNER}:yomoku");
        assert_eq!(
            tags,
            [
                ["a", address.as_str()],
                ["p", OWNER],
                ["subject", "読み込み"],
                ["t", "bug"],
            ]
        );
        assert_eq!(
            event.content,
            "Some details\n\n- second paragraph\n\nYomoku version: 1.2.3\nAndroid version: 17"
        );
        assert_eq!(issue(&operation, owner, &keys).unwrap().id, event.id);
        for (category, label) in [
            (FeedbackCategory::FeatureRequest, "feature-request"),
            (FeedbackCategory::Feedback, "feedback"),
        ] {
            let operation = draft(category);
            let event = issue(&operation, owner, &keys).unwrap();
            assert_eq!(event.content, operation.draft.body);
            assert!(event.tags.iter().any(|tag| tag.as_slice() == ["t", label]));
        }
    }

    #[derive(Debug)]
    struct RejectIssues;

    impl WritePolicy for RejectIssues {
        fn admit_event<'a>(
            &'a self,
            event: &'a Event,
            _addr: &'a SocketAddr,
        ) -> Pin<Box<dyn Future<Output = WritePolicyResult> + Send + 'a>> {
            Box::pin(async {
                if event.kind == Kind::GitIssue {
                    WritePolicyResult::reject(MachineReadablePrefix::Blocked, "test rejection")
                } else {
                    WritePolicyResult::Accept
                }
            })
        }
    }

    #[tokio::test]
    async fn publish_uses_the_advertised_relay_even_when_the_bootstrap_rejects_the_issue() {
        let bootstrap = LocalRelay::builder().write_policy(RejectIssues).build();
        bootstrap.run().await.unwrap();
        let advertised = MockRelay::run().await.unwrap();
        let bootstrap_url = bootstrap.url().await;
        let advertised_url = advertised.url().await;
        let owner = Keys::generate();
        let event = issue(
            &draft(FeedbackCategory::Feedback),
            owner.public_key(),
            &Keys::generate(),
        )
        .unwrap();

        assert!(!deliver(&event, owner.public_key(), &bootstrap_url).await);
        let announcement = EventBuilder::new(Kind::GitRepoAnnouncement, "")
            .tags([
                Tag::identifier(REPOSITORY),
                Tag::custom(
                    "relays",
                    [
                        advertised_url.as_str(),
                        advertised_url.as_str(),
                        "https://invalid-relay.example",
                    ],
                ),
            ])
            .finalize(&owner)
            .unwrap();
        let client = Client::new();
        assert!(publish_to(&client, &bootstrap_url, &announcement).await);
        assert_eq!(
            publication_targets(&bootstrap_url, Some(&announcement)),
            [bootstrap_url.clone(), advertised_url.clone()]
                .into_iter()
                .collect()
        );
        assert!(deliver(&event, owner.public_key(), &bootstrap_url).await);
        connect(&client, &advertised_url, PUBLISH_TIMEOUT)
            .await
            .unwrap();
        let events = client
            .fetch_events(vec![(&advertised_url, vec![Filter::new().id(event.id)])])
            .timeout(DISCOVERY_TIMEOUT)
            .await
            .unwrap();
        assert_eq!(events.into_iter().next().unwrap().id, event.id);
        client.shutdown().await;
    }

    #[tokio::test]
    async fn missing_announcement_falls_back_to_the_bootstrap_and_retries_the_same_event() {
        let relay = MockRelay::run().await.unwrap();
        let url = relay.url().await;
        let owner = Keys::generate().public_key();
        let event = issue(
            &draft(FeedbackCategory::FeatureRequest),
            owner,
            &Keys::generate(),
        )
        .unwrap();
        assert!(deliver(&event, owner, &url).await);
        assert!(deliver(&event, owner, &url).await);
    }
}
