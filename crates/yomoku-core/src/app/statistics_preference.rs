//! Coalesced preference writes use an independent slot on the existing storage FIFO.
use super::*;
use crate::vocabulary::VocabularyStatus;

impl Yomoku {
    pub(super) fn update_statistics_preference(
        &self,
        event: &Event,
        model: &mut Model,
    ) -> Option<Command<Effect, Event>> {
        match event {
            Event::LoadStatisticsPreferences => {
                if model.statistics_preference_loaded || model.statistics_preference_error.is_some()
                {
                    return Some(Command::done());
                }
                Some(self.dispatch_statistics_preference(model))
            }
            Event::ToggleStatisticsStatus(status) => {
                if !model.statistics_visible() || model.statistics.data.is_none() {
                    return Some(Command::done());
                }
                // Flip one status and keep the order used by storage.
                let hidden_statuses = VocabularyStatus::ALL
                    .into_iter()
                    .filter(|value| {
                        (value == status) != model.statistics.hidden_statuses.contains(value)
                    })
                    .collect::<Vec<_>>();
                model.statistics.hidden_statuses = hidden_statuses.clone();
                model.statistics_preference_dirty.hidden_statuses = Some(hidden_statuses);
                model.statistics_preference_error = None;
                Some(if model.statistics_preference_request.is_some() {
                    render::render()
                } else {
                    self.dispatch_statistics_preference(model)
                })
            }
            Event::RetryStatistics
                if model.statistics_visible() && model.statistics_preference_error.is_some() =>
            {
                model.statistics_preference_error = None;
                let save = self.dispatch_statistics_preference(model);
                let query = self
                    .update_statistics(event, model)
                    .unwrap_or_else(Command::done);
                Some(save.and(query))
            }
            Event::StatisticsPreferencesFinished(id, result) => {
                let Some((pending_id, requested)) = model.statistics_preference_request.as_ref()
                else {
                    return Some(Command::done());
                };
                if id != pending_id {
                    return Some(Command::done());
                }
                let requested = requested.clone();
                model.statistics_preference_request = None;
                let value = match result {
                    StorageResult::StatisticsPreferences(value) if requested.matches(value) => {
                        Ok(value)
                    }
                    StorageResult::Failed(error) => Err(*error),
                    _ => Err(DocumentError::InvalidSettings),
                };
                match value {
                    Ok(value) => {
                        model.statistics_preference_loaded = true;
                        let dirty = &mut model.statistics_preference_dirty;
                        if dirty.timeframe == requested.timeframe {
                            dirty.timeframe = None;
                        }
                        if dirty.hidden_statuses == requested.hidden_statuses {
                            dirty.hidden_statuses = None;
                        }
                        if dirty.hidden_statuses.is_none() {
                            model.statistics.hidden_statuses = value.hidden_statuses.clone();
                        }
                        if dirty.timeframe.is_none()
                            && model.statistics.timeframe != value.timeframe
                        {
                            model.statistics.timeframe = value.timeframe;
                            model.invalidate_statistics();
                        }
                        model.statistics_preference_error = None;
                    }
                    Err(error) => model.statistics_preference_error = Some(error),
                }
                // The latest accepted choice must finish even if Statistics is now hidden.
                let dirty = &model.statistics_preference_dirty;
                Some(if !dirty.is_empty() && *dirty != requested {
                    model.statistics_preference_error = None;
                    self.dispatch_statistics_preference(model)
                } else {
                    render::render()
                })
            }
            _ => None,
        }
    }

    pub(super) fn dispatch_statistics_preference(
        &self,
        model: &mut Model,
    ) -> Command<Effect, Event> {
        if model.statistics_preference_request.is_some() {
            return Command::done();
        }
        let Some(id) = model.statistics_preference_sequence.checked_add(1) else {
            model.statistics_preference_error = Some(DocumentError::Unavailable);
            return render::render();
        };
        let desired = model.statistics_preference_dirty.clone();
        model.statistics_preference_sequence = id;
        model.statistics_preference_request = Some((id, desired.clone()));
        let operation = if desired.is_empty() {
            StorageOperation::LoadStatisticsPreferences
        } else {
            StorageOperation::SaveStatisticsPreferences(desired)
        };
        render::render().and(
            Command::request_from_shell(operation)
                .then_send(move |result| Event::StatisticsPreferencesFinished(id, result)),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::statistics::{
        StatisticsPreferenceUpdate, StatisticsPreferences, StatisticsTimeframe,
        StatisticsTimeframe::*,
    };

    fn preferences(timeframe: StatisticsTimeframe) -> StorageResult {
        StorageResult::StatisticsPreferences(StatisticsPreferences {
            timeframe,
            hidden_statuses: vec![],
        })
    }

    fn save_timeframe(timeframe: StatisticsTimeframe) -> StorageOperation {
        StorageOperation::SaveStatisticsPreferences(StatisticsPreferenceUpdate {
            timeframe: Some(timeframe),
            hidden_statuses: None,
        })
    }

    fn update(model: &mut Model, event: Event) -> Vec<StorageOperation> {
        Yomoku
            .update(event, model)
            .effects()
            .filter_map(|effect| match effect {
                Effect::Storage(request) => Some(request.operation),
                _ => None,
            })
            .collect()
    }
    fn choose(
        model: &mut Model,
        timeframe: crate::statistics::StatisticsTimeframe,
    ) -> Vec<StorageOperation> {
        update(
            model,
            Event::SetStatisticsTimeframe {
                timeframe,
                as_of_unix_ms: 1_800_000_000_123,
            },
        )
    }
    fn finish(model: &mut Model, id: u64, result: StorageResult) -> Vec<StorageOperation> {
        update(model, Event::StatisticsPreferencesFinished(id, result))
    }
    #[test]
    fn startup_restores_once_and_does_not_override_an_accepted_selection() {
        let mut model = Model::default();
        assert_eq!(
            update(&mut model, Event::LoadStatisticsPreferences),
            [StorageOperation::LoadStatisticsPreferences]
        );
        assert!(update(&mut model, Event::LoadStatisticsPreferences).is_empty());
        finish(&mut model, 1, preferences(LastYear));
        assert_eq!(model.statistics.timeframe, LastYear);
        assert!(update(&mut model, Event::LoadStatisticsPreferences).is_empty());

        let mut model = Model::default();
        update(&mut model, Event::LoadStatisticsPreferences);
        update(
            &mut model,
            Event::SelectDestination(Destination::Statistics),
        );
        choose(&mut model, AllTime);
        assert_eq!(
            finish(&mut model, 1, preferences(LastMonth)),
            [save_timeframe(AllTime)]
        );
        assert_eq!(model.statistics.timeframe, AllTime);
    }
    #[test]
    fn rapid_selections_coalesce_and_finish_latest_after_navigation_even_when_old_save_fails() {
        for failed in [false, true] {
            let mut model = Model::default();
            update(
                &mut model,
                Event::SelectDestination(Destination::Statistics),
            );
            let first = choose(&mut model, LastWeek);
            assert!(first.contains(&save_timeframe(LastWeek)));
            assert!(choose(&mut model, LastMonth).is_empty());
            assert!(choose(&mut model, AllTime).is_empty());
            update(&mut model, Event::SelectDestination(Destination::Library));
            let result = if failed {
                StorageResult::Failed(DocumentError::Unavailable)
            } else {
                preferences(LastWeek)
            };
            assert_eq!(finish(&mut model, 1, result), [save_timeframe(AllTime)]);
            assert!(finish(&mut model, 1, preferences(LastWeek)).is_empty());
            assert!(model.statistics_preference_request.is_some());
            finish(&mut model, 2, preferences(AllTime));
            assert!(model.statistics_preference_dirty.is_empty());
            assert_eq!(model.statistics_preference_error, None);
            assert_eq!(model.statistics.timeframe, AllTime);
        }
    }
    #[test]
    fn preference_errors_require_explicit_retry_and_do_not_touch_reader_errors() {
        let mut model = Model::default();
        update(&mut model, Event::LoadStatisticsPreferences);
        finish(
            &mut model,
            1,
            StorageResult::Failed(DocumentError::Unavailable),
        );
        assert_eq!(
            Yomoku.view(&model).statistics.error,
            Some(DocumentError::Unavailable)
        );
        assert!(update(&mut model, Event::LoadStatisticsPreferences).is_empty());
        update(
            &mut model,
            Event::SelectDestination(Destination::Statistics),
        );
        assert_eq!(
            update(&mut model, Event::RetryStatistics),
            [StorageOperation::LoadStatisticsPreferences]
        );
        finish(&mut model, 2, preferences(LastYear));
        choose(&mut model, LastWeek);
        finish(
            &mut model,
            3,
            StorageResult::Failed(DocumentError::Unavailable),
        );
        assert_eq!(model.statistics_preference_dirty.timeframe, Some(LastWeek));
        // Finish the independent chart read so Retry may also retry chart failures.
        model.pending_storage = PendingStorage::Idle;
        assert_eq!(
            update(&mut model, Event::RetryStatistics),
            [save_timeframe(LastWeek)]
        );
        finish(&mut model, 4, preferences(LastWeek));
        assert_eq!(Yomoku.view(&model).statistics.error, None);
        assert_eq!(model.document_error, None);
    }

    #[test]
    fn visibility_changes_keep_loaded_data_and_coalesce_with_a_timeframe_choice() {
        use crate::statistics::{statistics_buckets, StatisticsQuery};
        use VocabularyStatus::{Known, New};

        let mut model = Model::default();
        update(&mut model, Event::LoadStatisticsPreferences);
        update(
            &mut model,
            Event::SelectDestination(Destination::Statistics),
        );
        let cutoff = 1_800_000_000_123;
        let query = StatisticsQuery {
            timeframe: AllTime,
            as_of_unix_ms: cutoff,
        };
        let data = statistics_buckets(AllTime, cutoff, &[], &[]).unwrap();
        assert_eq!(
            update(
                &mut model,
                Event::LoadStatistics {
                    as_of_unix_ms: cutoff
                }
            ),
            [StorageOperation::LoadStatistics(query)]
        );
        update(
            &mut model,
            Event::StatisticsFinished(1, StorageResult::StatisticsLoaded(Box::new(data.clone()))),
        );

        assert!(update(&mut model, Event::ToggleStatisticsStatus(Known)).is_empty());
        assert_eq!(model.statistics.hidden_statuses, [Known]);
        assert_eq!(model.statistics.query, Some(query));
        assert_eq!(model.statistics.data.as_ref(), Some(&data));
        assert_eq!(model.statistics.error, None);
        assert!(!model.statistics.loading);
        assert!(Yomoku.view(&model).statistics.saving_preferences);

        choose(&mut model, LastWeek);
        assert_eq!(
            finish(
                &mut model,
                1,
                StorageResult::StatisticsPreferences(StatisticsPreferences {
                    timeframe: LastYear,
                    hidden_statuses: vec![New],
                })
            ),
            [StorageOperation::SaveStatisticsPreferences(
                StatisticsPreferenceUpdate {
                    timeframe: Some(LastWeek),
                    hidden_statuses: Some(vec![Known]),
                }
            )]
        );
        assert_eq!(model.statistics.timeframe, LastWeek);
        assert_eq!(model.statistics.hidden_statuses, [Known]);

        assert!(update(&mut model, Event::ToggleStatisticsStatus(Known)).is_empty());
        let latest = StatisticsPreferenceUpdate {
            timeframe: None,
            hidden_statuses: Some(vec![]),
        };
        assert_eq!(
            finish(
                &mut model,
                2,
                StorageResult::StatisticsPreferences(StatisticsPreferences {
                    timeframe: LastWeek,
                    hidden_statuses: vec![Known],
                })
            ),
            [StorageOperation::SaveStatisticsPreferences(latest.clone())]
        );
        assert!(model.statistics.hidden_statuses.is_empty());
        assert!(Yomoku.view(&model).statistics.saving_preferences);
        assert!(finish(
            &mut model,
            3,
            StorageResult::Failed(DocumentError::Unavailable)
        )
        .is_empty());
        assert!(!Yomoku.view(&model).statistics.saving_preferences);
        assert_eq!(
            update(&mut model, Event::RetryStatistics),
            [StorageOperation::SaveStatisticsPreferences(latest)]
        );
        assert!(finish(&mut model, 4, preferences(LastWeek)).is_empty());
        assert!(model.statistics_preference_dirty.is_empty());
        assert!(!Yomoku.view(&model).statistics.saving_preferences);
        assert_eq!(Yomoku.view(&model).statistics.error, None);
    }

    #[test]
    fn explicit_default_choice_wins_over_late_startup_restore() {
        let mut model = Model::default();
        drop(Yomoku.update(Event::LoadStatisticsPreferences, &mut model));
        drop(Yomoku.update(
            Event::SelectDestination(Destination::Statistics),
            &mut model,
        ));
        drop(Yomoku.update(
            Event::SetStatisticsTimeframe {
                timeframe: AllTime,
                as_of_unix_ms: 100,
            },
            &mut model,
        ));
        drop(Yomoku.update(
            Event::StatisticsPreferencesFinished(1, preferences(LastYear)),
            &mut model,
        ));
        assert_eq!(model.statistics.timeframe, AllTime);
        assert_eq!(
            model.statistics_preference_request,
            Some((
                2,
                StatisticsPreferenceUpdate {
                    timeframe: Some(AllTime),
                    hidden_statuses: None
                }
            ))
        );
    }
}
