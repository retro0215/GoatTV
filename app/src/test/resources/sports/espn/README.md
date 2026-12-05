Saved ESPN scoreboard responses for offline unit tests only (never loaded at runtime, never fetched by tests).
Copied from the sports backend's test fixtures (captured 2026-10-01, heavy fields trimmed; see its fixtures README):
- scoreboard_ncaab_2026-02-14.json  mens-college-basketball groups=50: 3 finals + 1 POSTPONED (state "post")
- scoreboard_nfl_scheduled.json     NFL scheduled games
- scoreboard_mlb_final.json         MLB postseason final
Live (in-progress) states are derived inside the tests from these files and are labelled as derived.
