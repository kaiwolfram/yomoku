use yomoku_core::{
    library::WordStatusCounts,
    statistics::{
        statistics_buckets, LifetimeReadingTotals, ReadingTimelinePoint,
        StatisticsGrouping::{Daily, Hourly, Monthly, Quarterly, Weekly, Yearly},
        StatisticsTimeframe::{self, *},
        StatusTimelinePoint,
    },
};

const HOUR: i64 = 3_600_000;
const DAY: i64 = 24 * HOUR;

// Independent UTC fixtures, generated with Python datetime, not the projection's
// Gregorian conversion. Keeping them literal also tests the Unix epoch mapping.
fn date(iso: &str) -> i64 {
    match iso {
        "2023-03-31" => 1_680_220_800_000,
        "2023-12-31" => 1_703_980_800_000,
        "2024-05-31" => 1_717_113_600_000,
        "2023-05-31" => 1_685_491_200_000,
        "2024-02-29" => 1_709_164_800_000,
        "2024-03-01" => 1_709_251_200_000,
        "2024-03-04" => 1_709_510_400_000,
        "2024-03-30" => 1_711_756_800_000,
        "2024-03-31" => 1_711_843_200_000,
        "2024-10-03" => 1_727_913_600_000,
        "2024-10-07" => 1_728_259_200_000,
        "2024-12-30" => 1_735_516_800_000,
        "2024-12-31" => 1_735_603_200_000,
        "2025-01-01" => 1_735_689_600_000,
        "2025-01-03" => 1_735_862_400_000,
        "2023-02-28" => 1_677_542_400_000,
        "2000-02-29" => 951_782_400_000,
        "2000-03-31" => 954_460_800_000,
        "2100-02-28" => 4_107_456_000_000,
        "2100-03-31" => 4_110_134_400_000,
        "2024-01-01" => 1_704_067_200_000,
        "2024-02-01" => 1_706_745_600_000,
        "2024-04-01" => 1_711_929_600_000,
        "2000-01-01" => 946_684_800_000,
        "2000-01-03" => 946_857_600_000,
        "2004-05-01" => 1_083_369_600_000,
        "2013-01-01" => 1_356_998_400_000,
        "2052-01-01" => 2_587_680_000_000,
        _ => panic!("missing date fixture: {iso}"),
    }
}

fn reading(timestamp: i64, occurrences: u64) -> ReadingTimelinePoint {
    ReadingTimelinePoint {
        completed_at_unix_ms: timestamp,
        totals: LifetimeReadingTotals {
            japanese_occurrences: occurrences,
        },
    }
}

fn status(timestamp: i64, counts: [u64; 5]) -> StatusTimelinePoint {
    let [new, learning, familiar, known, ignored] = counts;
    StatusTimelinePoint {
        occurred_at_unix_ms: timestamp,
        counts: WordStatusCounts {
            new,
            learning,
            familiar,
            known,
            ignored,
        },
    }
}

#[test]
fn defaults_rolling_calendar_months_and_partial_today() {
    assert_eq!(StatisticsTimeframe::default(), AllTime);
    let now = date("2024-03-31") + DAY / 2;
    for (frame, start, grouping) in [
        (LastMonth, "2024-02-29", Daily),
        (LastQuarter, "2023-12-31", Weekly),
        (LastYear, "2023-03-31", Weekly),
    ] {
        let result = statistics_buckets(frame, now, &[], &[]).unwrap();
        assert_eq!(result.timeframe, frame);
        assert_eq!(result.grouping, grouping);
        assert_eq!(result.start_unix_ms, date(start));
        assert_eq!(result.end_exclusive_unix_ms, now + 1);
        assert_eq!(result.buckets.first().unwrap().start_unix_ms, date(start));
        assert_eq!(
            result.buckets.last().unwrap().end_exclusive_unix_ms,
            now + 1
        );
        assert!(result
            .buckets
            .iter()
            .all(|b| b.values == Default::default()));
        for pair in result.buckets.windows(2) {
            assert_eq!(pair[0].end_exclusive_unix_ms, pair[1].start_unix_ms);
        }
        if frame == LastMonth {
            assert_eq!(result.buckets.len(), 32);
            assert!(result.buckets[..31]
                .iter()
                .all(|b| b.end_exclusive_unix_ms - b.start_unix_ms == DAY));
        }
    }
}

#[test]
fn weekly_buckets_use_mondays_across_iso_year_boundary_and_clip_edges() {
    let result = statistics_buckets(LastQuarter, date("2025-01-03"), &[], &[]).unwrap();
    assert_eq!(result.buckets[0].start_unix_ms, date("2024-10-03"));
    assert_eq!(result.buckets[0].end_exclusive_unix_ms, date("2024-10-07"));
    assert_eq!(
        result.buckets.last().unwrap().start_unix_ms,
        date("2024-12-30")
    );
    for bucket in &result.buckets[1..result.buckets.len() - 1] {
        assert_eq!((bucket.start_unix_ms / DAY + 3) % 7, 0);
        assert_eq!(bucket.end_exclusive_unix_ms - bucket.start_unix_ms, 7 * DAY);
    }
    let monday = statistics_buckets(LastYear, date("2024-03-04"), &[], &[]).unwrap();
    assert_eq!(
        monday.buckets.last().unwrap().start_unix_ms,
        date("2024-03-04")
    );
    assert_eq!(
        monday.buckets.last().unwrap().end_exclusive_unix_ms - date("2024-03-04"),
        1
    );
}

#[test]
fn sunday_and_monday_events_belong_to_different_weekly_end_values() {
    let monday = date("2024-12-30");
    let result = statistics_buckets(
        LastQuarter,
        date("2025-01-03"),
        &[reading(monday - 1, 5), reading(monday, 11)],
        &[
            status(monday - 1, [1, 2, 3, 4, 5]),
            status(monday, [2, 3, 4, 5, 6]),
        ],
    )
    .unwrap();
    let previous = result.buckets[result.buckets.len() - 2];
    let current = result.buckets.last().unwrap();
    assert_eq!(previous.end_exclusive_unix_ms, monday);
    assert_eq!(
        previous.values.reading,
        LifetimeReadingTotals {
            japanese_occurrences: 5,
        }
    );
    assert_eq!(previous.values.statuses.known, 4);

    assert_eq!(
        current.values.reading,
        LifetimeReadingTotals {
            japanese_occurrences: 16,
        }
    );
    assert_eq!(current.values.statuses.known, 5);
}

#[test]
fn leap_days_centuries_and_calendar_year_clamping() {
    for (frame, now, expected) in [
        (LastYear, "2024-02-29", "2023-02-28"),
        (LastQuarter, "2024-05-31", "2024-02-29"),
        (LastQuarter, "2023-05-31", "2023-02-28"),
        (LastQuarter, "2025-01-03", "2024-10-03"),
        (LastMonth, "2000-03-31", "2000-02-29"),
        (LastMonth, "2100-03-31", "2100-02-28"),
    ] {
        assert_eq!(
            statistics_buckets(frame, date(now), &[], &[])
                .unwrap()
                .start_unix_ms,
            date(expected)
        );
    }
}

#[test]
fn daily_all_time_buckets_carry_totals_across_a_year_boundary() {
    let result = statistics_buckets(
        AllTime,
        date("2025-01-03"),
        &[
            reading(date("2024-12-31"), 2),
            reading(date("2025-01-01"), 5),
        ],
        &[],
    )
    .unwrap();
    assert_eq!(result.grouping, Daily);
    assert_eq!(result.buckets.len(), 4);
    assert_eq!(result.buckets[0].end_exclusive_unix_ms, date("2025-01-01"));
    assert_eq!(result.buckets[0].values.reading.japanese_occurrences, 2);
    assert_eq!(result.buckets[1].values.reading.japanese_occurrences, 7);
    assert_eq!(result.buckets[3].values, result.buckets[1].values);
}

#[test]
fn filters_preserve_lifetime_origin_and_absolute_lines_with_exact_endpoint_ownership() {
    let start = date("2024-02-29");
    let now = date("2024-03-31");
    let readings = [
        reading(start - 1, 85_000),
        reading(start, 1_000),
        reading(now - 1, 13_000),
        reading(now, 1_000),
        reading(now + 1, 999),
    ];
    let statuses = [
        status(start - 1, [4, 5, 6, 3, 2]),
        status(start, [3, 5, 6, 4, 2]),
        status(now, [1, 2, 3, 10, 4]),
        status(now + 1, [0, 0, 0, 20, 0]),
    ];
    let result = statistics_buckets(LastMonth, now, &readings, &statuses).unwrap();
    assert_eq!(result.opening.reading.japanese_occurrences, 85_000);
    assert_eq!(result.opening.statuses.known, 3);

    assert_eq!(
        result.buckets[0].values.reading.japanese_occurrences,
        86_000
    );
    assert_eq!(result.buckets[0].values.statuses.known, 4);
    assert_eq!(result.buckets[1].values, result.buckets[0].values);
    let last = result.buckets.last().unwrap().values;
    assert_eq!(
        last.reading,
        LifetimeReadingTotals {
            japanese_occurrences: 100_000,
        }
    );
    assert_eq!(last.statuses, statuses[2].counts);

    for frame in [LastQuarter, LastYear, AllTime] {
        assert_eq!(
            statistics_buckets(frame, now, &readings, &statuses)
                .unwrap()
                .buckets
                .last()
                .unwrap()
                .values,
            last
        );
    }
}

#[test]
fn monthly_gaps_carry_values_and_earliest_status_can_precede_reading() {
    let now = date("2025-01-03");
    let result = statistics_buckets(
        AllTime,
        now,
        &[reading(date("2024-03-01"), 3)],
        &[status(date("2024-01-01"), [4, 0, 0, 0, 0])],
    )
    .unwrap();
    assert_eq!(result.grouping, Monthly);
    assert_eq!(result.buckets.len(), 13);
    assert_eq!(result.start_unix_ms, date("2024-01-01"));
    assert_eq!(result.buckets[0].end_exclusive_unix_ms, date("2024-02-01"));
    assert_eq!(result.buckets[1].end_exclusive_unix_ms, date("2024-03-01"));
    assert_eq!(result.buckets[0].values, result.buckets[1].values);
    assert_eq!(result.buckets[1].values.reading.japanese_occurrences, 0);
    assert_eq!(result.buckets[2].values.reading.japanese_occurrences, 3);
    assert!(result.buckets[3..]
        .iter()
        .all(|bucket| bucket.values == result.buckets[2].values));
    assert_eq!(result.buckets[12].values.statuses.new, 4);
}

#[test]
fn all_time_uses_the_finest_grouping_that_fits_52_buckets() {
    let monday = date("2000-01-03");
    let january = date("2000-01-01");
    let first = monday + HOUR / 2;
    for (grouping, start, boundary, next_grouping) in [
        (Hourly, monday, monday + 52 * HOUR, Daily),
        (Daily, monday, monday + 52 * DAY, Weekly),
        (Weekly, monday, monday + 52 * 7 * DAY, Monthly),
        (Monthly, january, date("2004-05-01"), Quarterly),
        (Quarterly, january, date("2013-01-01"), Yearly),
        (Yearly, january, date("2052-01-01"), Yearly),
    ] {
        let readings = [reading(first, 3), reading(boundary, 2)];
        let statuses = [
            status(first, [3, 0, 0, 0, 0]),
            status(boundary, [1, 0, 0, 2, 0]),
        ];
        let fits = statistics_buckets(AllTime, boundary - 1, &readings, &statuses).unwrap();
        assert_eq!(fits.grouping, grouping);
        assert_eq!(fits.start_unix_ms, start);
        assert_eq!(fits.end_exclusive_unix_ms, boundary);
        assert_eq!(fits.opening, Default::default());
        assert_eq!(fits.buckets.len(), 52);
        assert!(fits.buckets.iter().all(|bucket| {
            bucket.values.reading.japanese_occurrences == 3
                && bucket.values.statuses == statuses[0].counts
        }));

        let next = statistics_buckets(AllTime, boundary, &readings, &statuses).unwrap();
        assert_eq!(next.grouping, next_grouping);
        if grouping == Yearly {
            assert_eq!(next.buckets.len(), 53);
        } else {
            assert!(next.buckets.len() <= 52);
        }
        let last = next.buckets.last().unwrap();
        assert_eq!(last.end_exclusive_unix_ms, boundary + 1);
        assert_eq!(last.values.reading.japanese_occurrences, 5);
        assert_eq!(last.values.statuses, statuses[1].counts);
    }
}

#[test]
fn epoch_empty_future_only_and_upper_calendar_limit_are_bounded() {
    for frame in [LastMonth, LastQuarter, LastYear, AllTime] {
        let result = statistics_buckets(frame, 0, &[reading(1, 99)], &[]).unwrap();
        assert_eq!(result.start_unix_ms, 0);
        assert_eq!(result.buckets.len(), 1);
        assert_eq!(result.buckets[0].end_exclusive_unix_ms, 1);
        assert_eq!(result.buckets[0].values, Default::default());
    }
    let now = date("2024-03-31") + HOUR / 2;
    let empty = statistics_buckets(AllTime, now, &[], &[]).unwrap();
    assert_eq!(empty.grouping, Hourly);
    assert_eq!(empty.start_unix_ms, date("2024-03-31"));
    assert_eq!(empty.buckets.len(), 1);
    assert_eq!(empty.buckets[0].end_exclusive_unix_ms, now + 1);
    assert_eq!(empty.buckets[0].values, Default::default());
    assert_eq!(
        statistics_buckets(
            AllTime,
            now,
            &[reading(now + 1, 1)],
            &[status(now + 2, [1; 5])]
        )
        .unwrap(),
        empty
    );

    let weekly = statistics_buckets(AllTime, 52 * DAY, &[reading(0, 1)], &[]).unwrap();
    assert_eq!(weekly.grouping, Weekly);
    assert_eq!(weekly.buckets[0].start_unix_ms, 0);
    assert_eq!(weekly.buckets[0].end_exclusive_unix_ms, 4 * DAY);

    let max = 253_402_300_799_999;
    let result = statistics_buckets(AllTime, max, &[reading(max, 1)], &[]).unwrap();
    assert_eq!(result.grouping, Hourly);
    assert_eq!(result.buckets.len(), 1);
    assert_eq!(result.buckets[0].end_exclusive_unix_ms, max + 1);

    let result = statistics_buckets(AllTime, max, &[reading(0, 1), reading(max, 2)], &[]).unwrap();
    assert_eq!(result.grouping, Yearly);
    assert_eq!(result.buckets.len(), 8030);
    let last = result.buckets.last().unwrap();
    assert_eq!(last.end_exclusive_unix_ms, max + 1);
    assert_eq!(last.values.reading.japanese_occurrences, 3);
}

#[test]
fn invalid_dates_order_and_overflow_fail_without_partial_values() {
    for now in [-1, 253_402_300_800_000, i64::MAX] {
        assert!(statistics_buckets(LastYear, now, &[], &[]).is_err());
    }
    for invalid in [
        vec![reading(-1, 1)],
        vec![reading(i64::MAX, 1)],
        vec![reading(1, 1), reading(0, 1)],
        vec![reading(0, 1), reading(0, 1)],
    ] {
        assert!(statistics_buckets(LastYear, 2, &invalid, &[]).is_err());
    }
    for dates in [[-1, 1], [1, 0], [0, 0], [0, i64::MAX]] {
        let points = dates.map(|d| status(d, [0; 5]));
        assert!(statistics_buckets(LastYear, 2, &[], &points).is_err());
    }
    for increments in [[reading(0, u64::MAX), reading(1, 1)]] {
        for now in [2, date("2024-03-31")] {
            assert!(statistics_buckets(LastMonth, now, &increments, &[]).is_err());
        }
    }
}

#[test]
fn last_week_is_seven_utc_dates_with_lifetime_opening_and_inclusive_cutoff() {
    for now in [
        date("2024-03-01") + DAY / 2,
        date("2025-01-03"),
        date("2024-01-01") + DAY - 1,
    ] {
        let start = (now / DAY - 6) * DAY;
        let result = statistics_buckets(
            LastWeek,
            now,
            &[
                reading(start - 1, 4),
                reading(start, 2),
                reading(now, 3),
                reading(now + 1, 99),
            ],
            &[
                status(start - 1, [1, 2, 3, 4, 5]),
                status(now, [0, 2, 3, 5, 5]),
            ],
        )
        .unwrap();
        assert_eq!(result.start_unix_ms, start);
        assert_eq!(result.end_exclusive_unix_ms, now + 1);
        assert_eq!(result.buckets.len(), 7);
        assert_eq!(result.grouping, Daily);
        assert_eq!(result.opening.reading.japanese_occurrences, 4);
        assert_eq!(result.opening.statuses.new, 1);
        assert_eq!(result.buckets[0].values.reading.japanese_occurrences, 6);
        assert_eq!(result.buckets[6].values.reading.japanese_occurrences, 9);
        assert_eq!(result.buckets[6].values.statuses.known, 5);
        for (index, bucket) in result.buckets.iter().enumerate() {
            assert_eq!(bucket.start_unix_ms, start + index as i64 * DAY);
            assert_eq!(
                bucket.end_exclusive_unix_ms,
                (start + (index + 1) as i64 * DAY).min(now + 1)
            );
        }
    }
    assert_eq!(
        statistics_buckets(LastWeek, 0, &[], &[])
            .unwrap()
            .buckets
            .len(),
        1
    );
}

#[test]
fn today_keeps_a_full_day_across_midnight_with_clipped_utc_hours() {
    let midnight = date("2024-03-01");
    let cutoff = midnight + 30 * 60_000 + 123;
    let start = date("2024-02-29") + 30 * 60_000 + 123;
    let first_hour = date("2024-02-29") + HOUR;
    let times = [start - 1, start, first_hour, midnight, cutoff, cutoff + 1];
    let reading = std::array::from_fn::<_, 6, _>(|i| reading(times[i], 1 << i));
    let statuses = std::array::from_fn::<_, 6, _>(|i| status(times[i], [i as u64 + 1, 2, 3, 4, 5]));
    let result = statistics_buckets(Today, cutoff, &reading, &statuses).unwrap();
    assert_eq!(result.timeframe, Today);
    assert_eq!(result.grouping, Hourly);
    assert_eq!(result.start_unix_ms, start);
    assert_eq!(result.end_exclusive_unix_ms, cutoff + 1);
    assert_eq!(result.end_exclusive_unix_ms - 1 - result.start_unix_ms, DAY);
    assert_eq!(result.opening.reading.japanese_occurrences, 1);
    assert_eq!(result.opening.statuses, statuses[0].counts);
    assert_eq!(result.buckets.len(), 25);
    let mut lower = start;
    for (index, bucket) in result.buckets.iter().enumerate() {
        let upper = (first_hour + index as i64 * HOUR).min(cutoff + 1);
        assert_eq!(
            (bucket.start_unix_ms, bucket.end_exclusive_unix_ms),
            (lower, upper)
        );
        let (occurrences, status_index) = match index {
            0 => (3, 1),
            1..=23 => (7, 2),
            24 => (31, 4),
            _ => unreachable!(),
        };
        assert_eq!(bucket.values.reading.japanese_occurrences, occurrences);
        assert_eq!(bucket.values.statuses, statuses[status_index].counts);
        lower = upper;
    }
}

#[test]
fn today_at_an_exact_hour_includes_the_cutoff_in_the_new_hour() {
    let cutoff = date("2024-03-01");
    let result = statistics_buckets(
        Today,
        cutoff,
        &[reading(cutoff, 3)],
        &[status(cutoff, [1, 0, 0, 0, 0])],
    )
    .unwrap();
    let [prior, last] = &result.buckets[23..] else {
        panic!("expected two final buckets");
    };
    assert_eq!(prior.end_exclusive_unix_ms, cutoff);
    assert_eq!(prior.values, Default::default());
    assert_eq!(last.start_unix_ms, cutoff);
    assert_eq!(last.end_exclusive_unix_ms, cutoff + 1);
    assert_eq!(last.values.reading.japanese_occurrences, 3);
    assert_eq!(last.values.statuses.new, 1);
}
