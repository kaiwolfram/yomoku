use std::{collections::BTreeSet, future::ready, sync::mpsc::Sender, time::Duration};

use crux_core::middleware::{EffectMiddleware, EffectResolver};
use futures::{
    future::{BoxFuture, Shared},
    stream::FuturesUnordered,
    FutureExt, StreamExt,
};
use nostr_sdk::prelude::*;
use tokio::time::{timeout, timeout_at, Instant};
use yomoku_core::feedback::{
    FeedbackCategory, FeedbackResult, PublishFeedback, RefreshFeedbackRepository,
};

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

pub struct RepositoryEffects(pub(crate) Sender<Job>);

impl EffectMiddleware for RepositoryEffects {
    type Op = RefreshFeedbackRepository;

    fn try_process_effect(&self, _: Self::Op, _: EffectResolver<()>) {
        assert!(
            self.0.send(Job::RefreshFeedbackRepository).is_ok(),
            "storage worker exited unexpectedly"
        );
    }
}

type Discovery = Shared<BoxFuture<'static, Option<Event>>>;

pub(crate) struct FeedbackRuntime {
    runtime: tokio::runtime::Runtime,
    discovery: Option<Discovery>,
}

impl FeedbackRuntime {
    pub(crate) fn new() -> std::io::Result<Self> {
        Ok(Self {
            runtime: tokio::runtime::Builder::new_multi_thread()
                .worker_threads(1)
                .thread_name("yomoku-feedback")
                .enable_all()
                .build()?,
            discovery: None,
        })
    }

    pub(crate) fn refresh(&mut self) {
        let cached = match &self.discovery {
            Some(discovery) => match discovery.peek() {
                Some(cached) => cached.clone(),
                None => return,
            },
            None => None,
        };
        let owner = PublicKey::from_hex(OWNER).expect("Yomoku owner public key");
        let bootstrap = RelayUrl::parse(BOOTSTRAP_RELAY).expect("ngit relay URL");
        let discovery = async move { refresh_announcement(owner, &bootstrap, cached).await }
            .boxed()
            .shared();
        self.runtime.spawn(discovery.clone());
        self.discovery = Some(discovery);
    }

    pub(crate) fn publish(
        &mut self,
        operation: PublishFeedback,
        keys: Keys,
        resolver: EffectResolver<FeedbackResult>,
    ) {
        if self.discovery.is_none() {
            self.refresh();
        }
        let discovery = self.discovery.clone().expect("started discovery");
        self.runtime
            .spawn(publish(operation, keys, discovery, resolver));
    }
}

async fn publish(
    operation: PublishFeedback,
    keys: Keys,
    discovery: Discovery,
    mut resolver: EffectResolver<FeedbackResult>,
) {
    let owner = PublicKey::from_hex(OWNER).expect("Yomoku owner public key");
    let bootstrap = RelayUrl::parse(BOOTSTRAP_RELAY).expect("ngit relay URL");
    let Some(event) = issue(&operation, owner, &keys) else {
        resolver.resolve(FeedbackResult::SigningFailed);
        return;
    };
    let announcement = discovery.await;
    deliver_to_targets(&event, &bootstrap, announcement.as_ref(), |result| {
        resolver.resolve(result)
    })
    .await;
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
            Tag::custom("client", ["yomoku"]),
        ])
        .custom_created_at(Timestamp::from_secs(operation.created_at))
        .finalize(keys)
        .ok()
}

#[cfg(test)]
async fn deliver(
    event: &Event,
    owner: PublicKey,
    bootstrap: &RelayUrl,
    report: impl FnOnce(FeedbackResult),
) {
    let client = Client::new();
    let announcement = discover(&client, owner, bootstrap, None).await;
    send_to_targets(&client, event, bootstrap, announcement.as_ref(), report).await;
}

async fn deliver_to_targets(
    event: &Event,
    bootstrap: &RelayUrl,
    announcement: Option<&Event>,
    report: impl FnOnce(FeedbackResult),
) {
    let client = Client::new();
    send_to_targets(&client, event, bootstrap, announcement, report).await;
}

async fn send_to_targets(
    client: &Client,
    event: &Event,
    bootstrap: &RelayUrl,
    announcement: Option<&Event>,
    report: impl FnOnce(FeedbackResult),
) {
    let targets = publication_targets(bootstrap, announcement);
    let mut sends: FuturesUnordered<_> = targets
        .iter()
        .map(|target| timeout(PUBLISH_TIMEOUT, publish_to(client, target, event)))
        .collect();
    let acknowledged = (&mut sends)
        .any(|result| ready(matches!(result, Ok(true))))
        .await;
    report(if acknowledged {
        FeedbackResult::Sent
    } else {
        FeedbackResult::DeliveryFailed
    });

    // Keep polling the other attempts on the runtime after reporting success.
    while sends.next().await.is_some() {}
    client.shutdown().await;
}

async fn refresh_announcement(
    owner: PublicKey,
    bootstrap: &RelayUrl,
    cached: Option<Event>,
) -> Option<Event> {
    let client = Client::new();
    let latest = discover(&client, owner, bootstrap, cached.as_ref()).await;
    client.shutdown().await;
    latest.or(cached)
}

async fn discover(
    client: &Client,
    owner: PublicKey,
    bootstrap: &RelayUrl,
    cached: Option<&Event>,
) -> Option<Event> {
    let since = match cached {
        Some(event) => Some(Timestamp::from_secs(
            event.created_at.as_secs().checked_add(1)?,
        )),
        None => None,
    };
    let deadline = Instant::now() + DISCOVERY_TIMEOUT;
    let relay = match timeout_at(deadline, connect(client, bootstrap, DISCOVERY_TIMEOUT)).await {
        Ok(relay) => relay?,
        Err(_) => {
            // A cancelled handshake can leave the SDK relay marked as connecting.
            // Start the fallback with a fresh connection in that case.
            let _ = client.remove_relay(bootstrap).force().await;
            return None;
        }
    };
    let mut filter = Filter::new()
        .kind(Kind::GitRepoAnnouncement)
        .author(owner)
        .identifier(REPOSITORY)
        .limit(1);
    if let Some(since) = since {
        filter = filter.since(since);
    }
    let mut latest = None;
    let _ = timeout_at(deadline, async {
        let Ok(mut events) = relay.stream_events(filter).await else {
            return;
        };
        while let Some(Ok(event)) = events.next().await {
            if event.kind == Kind::GitRepoAnnouncement
                && event.pubkey == owner
                && event.tags.identifier().as_deref() == Some(REPOSITORY)
                && since.is_none_or(|since| event.created_at >= since)
                && event.verify().is_ok()
                // The SDK orders newest first and breaks ties by lowest ID.
                && latest.as_ref().is_none_or(|previous| event < *previous)
            {
                latest = Some(event);
            }
        }
    })
    .await;
    latest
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

    use crux_core::Core;
    use futures::SinkExt;
    use nostr_sdk::local_relay::{LocalRelay, MockRelay, WritePolicy, WritePolicyResult};
    use tokio::{
        net::{TcpListener, TcpStream},
        sync::oneshot,
        time::sleep,
    };
    use tokio_tungstenite::{accept_async, tungstenite::Message, WebSocketStream};
    use yomoku_core::{
        app::{Effect, Event as AppEvent, Yomoku},
        feedback::{FeedbackDraft, FeedbackStatus, FeedbackVersions},
    };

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
                ["client", "yomoku"],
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

    async fn delivery_result(
        event: &Event,
        owner: PublicKey,
        bootstrap: &RelayUrl,
    ) -> FeedbackResult {
        let mut result = None;
        deliver(event, owner, bootstrap, |outcome| result = Some(outcome)).await;
        result.unwrap()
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

        assert_eq!(
            delivery_result(&event, owner.public_key(), &bootstrap_url).await,
            FeedbackResult::DeliveryFailed
        );
        let announcement = announcement(
            &owner,
            [
                advertised_url.as_str(),
                advertised_url.as_str(),
                "https://invalid-relay.example",
            ],
        );
        let client = Client::new();
        assert!(publish_to(&client, &bootstrap_url, &announcement).await);
        assert_eq!(
            publication_targets(&bootstrap_url, Some(&announcement)),
            [bootstrap_url.clone(), advertised_url.clone()]
                .into_iter()
                .collect()
        );
        assert_eq!(
            delivery_result(&event, owner.public_key(), &bootstrap_url).await,
            FeedbackResult::Sent
        );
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
        assert_eq!(
            delivery_result(&event, owner, &url).await,
            FeedbackResult::Sent
        );
        assert_eq!(
            delivery_result(&event, owner, &url).await,
            FeedbackResult::Sent
        );
    }

    fn announcement<'a>(owner: &Keys, relays: impl IntoIterator<Item = &'a str>) -> Event {
        EventBuilder::new(Kind::GitRepoAnnouncement, "")
            .tags([Tag::identifier(REPOSITORY), Tag::custom("relays", relays)])
            .finalize(owner)
            .unwrap()
    }

    async fn relay_listener() -> (TcpListener, RelayUrl) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = RelayUrl::parse(&format!("ws://{}", listener.local_addr().unwrap())).unwrap();
        (listener, url)
    }

    async fn accept_relay(listener: TcpListener) -> WebSocketStream<TcpStream> {
        let (socket, _) = listener.accept().await.unwrap();
        accept_async(socket).await.unwrap()
    }

    async fn next_relay_request(socket: &mut WebSocketStream<TcpStream>) -> ClientMessage<'static> {
        while let Some(frame) = socket.next().await {
            if let Message::Text(json) = frame.unwrap() {
                return ClientMessage::from_json(json.as_bytes()).unwrap();
            }
        }
        panic!("client disconnected before sending a request");
    }

    async fn send_relay_message(
        socket: &mut WebSocketStream<TcpStream>,
        message: RelayMessage<'_>,
    ) {
        socket
            .send(Message::Text(message.as_json().into()))
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn cached_announcement_requests_only_newer_events_and_survives_empty_refresh() {
        let owner = Keys::generate();
        let cached = announcement(&owner, ["wss://old.example"]);
        let (listener, bootstrap_url) = relay_listener().await;
        let expected = cached.created_at.as_secs() + 1;
        let old = cached.clone();
        let server = tokio::spawn(async move {
            let mut socket = accept_relay(listener).await;
            let ClientMessage::Req {
                subscription_id,
                filters,
                ..
            } = next_relay_request(&mut socket).await
            else {
                panic!("expected announcement request");
            };
            assert_eq!(filters[0].since, Some(Timestamp::from_secs(expected)));
            let subscription_id = subscription_id.into_owned();
            send_relay_message(
                &mut socket,
                RelayMessage::event(subscription_id.clone(), old),
            )
            .await;
            send_relay_message(&mut socket, RelayMessage::eose(subscription_id)).await;
        });
        let result =
            refresh_announcement(owner.public_key(), &bootstrap_url, Some(cached.clone())).await;
        assert_eq!(result.unwrap().id, cached.id);
        server.await.unwrap();
    }

    #[tokio::test]
    async fn newer_announcement_replaces_cached_relays_for_publication() {
        let owner = Keys::generate();
        let cached = announcement(&owner, ["wss://old.example"]);
        let bootstrap = LocalRelay::builder().write_policy(RejectIssues).build();
        bootstrap.run().await.unwrap();
        let bootstrap_url = bootstrap.url().await;
        let advertised = MockRelay::run().await.unwrap();
        let advertised_url = advertised.url().await;
        let newer = EventBuilder::new(Kind::GitRepoAnnouncement, "")
            .tags([
                Tag::identifier(REPOSITORY),
                Tag::custom("relays", [advertised_url.as_str()]),
            ])
            .custom_created_at(Timestamp::from_secs(cached.created_at.as_secs() + 1))
            .finalize(&owner)
            .unwrap();
        let client = Client::new();
        assert!(publish_to(&client, &bootstrap_url, &newer).await);
        let refreshed = refresh_announcement(owner.public_key(), &bootstrap_url, Some(cached))
            .await
            .unwrap();
        assert_eq!(refreshed.id, newer.id);
        let event = issue(
            &draft(FeedbackCategory::Feedback),
            owner.public_key(),
            &Keys::generate(),
        )
        .unwrap();
        let mut result = None;
        deliver_to_targets(&event, &bootstrap_url, Some(&refreshed), |outcome| {
            result = Some(outcome)
        })
        .await;
        assert_eq!(result, Some(FeedbackResult::Sent));
        client.shutdown().await;
    }

    #[tokio::test]
    async fn discovery_keeps_the_announcement_when_eose_arrives_after_the_deadline() {
        let (listener, bootstrap_url) = relay_listener().await;
        let advertised = MockRelay::run().await.unwrap();
        let advertised_url = advertised.url().await;
        let owner = Keys::generate();
        let announcement = announcement(&owner, [advertised_url.as_str()]);
        let bootstrap = tokio::spawn(async move {
            let mut socket = accept_relay(listener).await;
            let ClientMessage::Req {
                subscription_id, ..
            } = next_relay_request(&mut socket).await
            else {
                panic!("expected announcement request");
            };
            let subscription_id = subscription_id.into_owned();
            send_relay_message(
                &mut socket,
                RelayMessage::event(subscription_id.clone(), announcement),
            )
            .await;
            sleep(DISCOVERY_TIMEOUT + Duration::from_millis(100)).await;
            send_relay_message(&mut socket, RelayMessage::eose(subscription_id)).await;
            loop {
                if let ClientMessage::Event(published) = next_relay_request(&mut socket).await {
                    send_relay_message(
                        &mut socket,
                        RelayMessage::ok(published.id, false, "blocked: test rejection"),
                    )
                    .await;
                    return published.id;
                }
            }
        });
        let event = issue(
            &draft(FeedbackCategory::Feedback),
            owner.public_key(),
            &Keys::generate(),
        )
        .unwrap();

        assert_eq!(
            delivery_result(&event, owner.public_key(), &bootstrap_url).await,
            FeedbackResult::Sent
        );
        assert_eq!(bootstrap.await.unwrap(), event.id);
        let client = Client::new();
        let relay = connect(&client, &advertised_url, PUBLISH_TIMEOUT)
            .await
            .unwrap();
        let events = relay
            .fetch_events(Filter::new().id(event.id))
            .timeout(DISCOVERY_TIMEOUT)
            .await
            .unwrap();
        assert_eq!(events.first().unwrap().id, event.id);
        client.shutdown().await;
    }

    #[tokio::test]
    async fn first_acknowledgment_reaches_the_core_while_a_stalled_send_remains_bounded() {
        let bootstrap = MockRelay::run().await.unwrap();
        let bootstrap_url = bootstrap.url().await;
        let (listener, stalled_url) = relay_listener().await;
        let owner = Keys::generate();
        bootstrap
            .add_event(announcement(&owner, [stalled_url.as_str()]))
            .await
            .unwrap();
        let (received_tx, received_rx) = oneshot::channel();
        let stalled = tokio::spawn(async move {
            let mut socket = accept_relay(listener).await;
            let ClientMessage::Event(event) = next_relay_request(&mut socket).await else {
                panic!("expected issue publication");
            };
            received_tx.send(event.id).unwrap();
            while let Some(frame) = socket.next().await {
                if matches!(frame, Ok(Message::Close(_)) | Err(_)) {
                    break;
                }
            }
        });

        let core = Core::<Yomoku>::new();
        core.process_event(AppEvent::OpenSettings);
        core.process_event(AppEvent::OpenFeedback);
        let operation = draft(FeedbackCategory::Feedback);
        let mut request = core
            .process_event(AppEvent::SendFeedback {
                draft: operation.draft,
                created_at: operation.created_at,
            })
            .into_iter()
            .find_map(|effect| match effect {
                Effect::PublishFeedback(request) => Some(request),
                _ => None,
            })
            .unwrap();
        assert_eq!(core.view().feedback_status, Some(FeedbackStatus::Sending));
        let owner = owner.public_key();
        let event = issue(&request.operation, owner, &Keys::generate()).unwrap();
        let event_id = event.id;
        let (status_tx, status_rx) = oneshot::channel();
        let delivery = tokio::spawn(async move {
            deliver(&event, owner, &bootstrap_url, |result| {
                core.resolve(&mut request, result).unwrap();
                status_tx.send(core.view().feedback_status).unwrap();
            })
            .await;
        });

        timeout(PUBLISH_TIMEOUT / 2, async {
            assert_eq!(received_rx.await.unwrap(), event_id);
            assert_eq!(status_rx.await.unwrap(), Some(FeedbackStatus::Sent));
        })
        .await
        .expect("core should receive success before the stalled relay times out");
        assert!(!delivery.is_finished());
        timeout(PUBLISH_TIMEOUT + Duration::from_secs(2), async {
            delivery.await.unwrap();
            stalled.await.unwrap();
        })
        .await
        .expect("the stalled send and its connection should be cleaned up");
    }
}
