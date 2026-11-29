CREATE TABLE statistics_settings_new (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    timeframe TEXT NOT NULL CHECK (timeframe IN ('last_week', 'last_month', 'last_quarter', 'last_year', 'all_time', 'today'))
) STRICT;

INSERT INTO statistics_settings_new (id, timeframe)
SELECT id, timeframe FROM statistics_settings;

DROP TABLE statistics_settings;
ALTER TABLE statistics_settings_new RENAME TO statistics_settings;
