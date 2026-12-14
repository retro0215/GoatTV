Saved ESPN scoreboard responses for offline unit tests only (never loaded at runtime, never fetched by tests).
Copied from the sports backend's test fixtures (captured 2026-10-01, heavy fields trimmed; see its fixtures README):
- scoreboard_ncaab_2026-02-14.json  mens-college-basketball groups=50: 3 finals + 1 POSTPONED (state "post")
- scoreboard_nfl_scheduled.json     NFL scheduled games
- scoreboard_mlb_final.json         MLB postseason final
Live (in-progress) states are derived inside the tests from these files and are labelled as derived.

Captured 2026-12-06 from site.api.espn.com (authorized device feed testing), whitespace removed:
- board_<league>_<yyyymmdd>.json  one ESPN day per league, exactly as the device asks it (dates=<day>, groups for college):
  ncaaf 20261205 (5 finals), ncaab 20261207 (20 scheduled), nfl 20261207 (1), nba 20261205 (2 finals),
  nhl 20261207 (4), wnba 20261205 (0, off season), mlb 20261205 (0, off season)
- summary_<league>_final.json     summary?event=<id> of one final game per league, trimmed: news/odds/standings/
  videos/etc. dropped, rosters/playsMap/atBats dropped (soccer-only or unused), plays reduced to scoring plays
  plus the last two, football drives reduced to the current drive.
  ncaaf 401869545 TEX-UGA, ncaab 401925704 TXST@HOU, nfl 401873096 KC@LAR, nba 401909452 BOS@DET,
  wnba 401857186 MIN@ATL, nhl 401892859 DET@BOS, mlb 401817106 NYM@WSH

backend/: copied verbatim on 14 Dec 2026 from the Sports backend's own test fixtures (sports-service/test/fixtures,
genuine ESPN captures; see its fixtures README), for the ESPN parity tests (SportsEspnParityRecordingsTest,
SportsCompletedGamesFlowTest). summary_<x>.json = gamecenter/<x>.json there.
- espn_ufc_final.json, espn_scoreboard_ufc.json, espn_ufc_contender_tba.json  UFC scoreboards (final, scheduled, TBA-only)
- soccer_friendly_live.json, soccer_concacaf_pens.json, soccer_epl_matchday_final.json, soccer_por_matchday_final.json
- summary_live_ncaaf(_scoring), summary_live_nhl(_goal)  live captures 2026-10-02
- summary_epl_post, summary_ucl_post (shoot-out), summary_mls_post, summary_liga-mx_post  soccer finals
- summary_mlb_pre  MLB pre-game summary (probable starting pitcher; copied 14 Dec 2026 for the restored-fields tests)
