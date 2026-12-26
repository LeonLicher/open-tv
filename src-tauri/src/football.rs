use crate::{guide, source_type, sql, types::Channel, variants};
use anyhow::{Context, Result};
use chrono::{Duration as Span, NaiveDateTime, Utc};
use futures::{StreamExt, stream};
use serde::Serialize;
use serde_json::Value;
use std::{
    collections::{HashMap, HashSet},
    sync::LazyLock,
    time::{Duration, Instant},
};
use tokio::sync::Mutex;

const LEAGUES: [&str; 5] = ["ger.1", "ger.2", "uefa.champions", "ger.dfb_pokal", "eng.1"];

#[derive(Clone, Serialize)]
struct Team {
    name: String,
    short: String,
    logo: Option<String>,
}

#[derive(Clone, Serialize)]
struct Fixture {
    id: String,
    league: &'static str,
    kickoff: i64,
    live: bool,
    #[serde(skip)]
    venue: Option<String>,
    home: Team,
    away: Team,
}

#[derive(Serialize, Default)]
pub(crate) struct Schedule {
    fixtures: Vec<Fixture>,
    unavailable: Vec<&'static str>,
}

fn team(teams: &[Value], side: &str) -> Option<Team> {
    let club = &teams.iter().find(|t| t["homeAway"] == side)?["team"];
    let name = club["displayName"].as_str()?.trim();
    if name.is_empty() || name == "TBD" {
        return None;
    }
    Some(Team {
        name: name.to_owned(),
        short: club["shortDisplayName"].as_str().unwrap_or(name).to_owned(),
        logo: club["logo"]
            .as_str()
            .filter(|url| url.starts_with("https://a.espncdn.com/i/teamlogos/"))
            .map(str::to_owned),
    })
}

fn parse_event(event: &Value, league: &'static str) -> Option<Fixture> {
    let status = &event["status"]["type"];
    let live = match status["state"].as_str()? {
        "in" => true,
        "pre" if status["name"] == "STATUS_SCHEDULED" => false,
        _ => return None,
    };
    let date = event["date"].as_str()?;
    let kickoff = NaiveDateTime::parse_from_str(date, "%Y-%m-%dT%H:%MZ")
        .map(|t| t.and_utc().timestamp())
        .or_else(|_| chrono::DateTime::parse_from_rfc3339(date).map(|t| t.timestamp()))
        .ok()?;
    let teams = event["competitions"][0]["competitors"].as_array()?;
    Some(Fixture {
        id: event["id"].as_str()?.to_owned(),
        league,
        kickoff,
        live,
        venue: event["competitions"][0]["venue"]["fullName"]
            .as_str()
            .map(str::to_owned),
        home: team(teams, "home")?,
        away: team(teams, "away")?,
    })
}

struct Day {
    loaded: Instant,
    fixtures: Vec<Fixture>,
}

type Calendar = HashMap<(&'static str, String), Day>;
static CACHE: LazyLock<Mutex<Calendar>> = LazyLock::new(Default::default);

async fn fetch(client: &reqwest::Client, league: &'static str, date: &str) -> Result<Day> {
    let url = format!("https://site.api.espn.com/apis/site/v2/sports/soccer/{league}/scoreboard");
    let data: Value = client
        .get(url)
        .query(&[("dates", date)])
        .send()
        .await?
        .error_for_status()?
        .json()
        .await?;
    let events = data["events"].as_array().context("missing events")?;
    let fixtures = events
        .iter()
        .filter_map(|e| parse_event(e, league))
        .collect();
    Ok(Day {
        loaded: Instant::now(),
        fixtures,
    })
}

fn near_kickoff(game: &Fixture, now: i64) -> bool {
    game.live || (now - 3 * 3600..=now + 600).contains(&game.kickoff)
}

#[tauri::command]
pub async fn football_schedule(manual: bool) -> Result<Schedule, String> {
    // All five competitions play in Europe. Keep late extra time on the same matchday.
    let now = Utc::now();
    let today = (now - Span::hours(4)).date_naive();
    let now = now.timestamp();
    let mut keys = vec![];
    for offset in 0..3 {
        let date = (today + Span::days(offset)).format("%Y%m%d").to_string();
        keys.extend(LEAGUES.map(|league| (league, date.clone())));
    }
    let mut cache = CACHE.lock().await;
    cache.retain(|key, _| keys.contains(key));
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(8))
        .build()
        .map_err(|_| "Could not load fixtures")?;
    let missing: Vec<_> = keys
        .iter()
        .filter(|key| {
            cache.get(*key).is_none_or(|day| {
                let active = day.fixtures.iter().any(|g| near_kickoff(g, now));
                day.loaded.elapsed().as_secs()
                    >= if manual {
                        15
                    } else if active {
                        50
                    } else {
                        900
                    }
            })
        })
        .cloned()
        .collect();
    let mut jobs = Vec::new();
    for (league, date) in missing {
        let client = &client;
        jobs.push(async move {
            let day = fetch(client, league, &date).await;
            ((league, date), day)
        });
    }
    let mut requests = stream::iter(jobs).buffer_unordered(5);
    let mut result = Schedule::default();
    while let Some((key, day)) = requests.next().await {
        match day {
            Ok(day) => {
                cache.insert(key, day);
            }
            Err(_) => {
                if !result.unavailable.contains(&key.0) {
                    result.unavailable.push(key.0);
                }
                // A failed refresh must never leave a stale live badge on screen.
                cache.remove(&key);
            }
        }
    }
    let mut seen = HashSet::new();
    for day in cache.values() {
        for game in &day.fixtures {
            if game.kickoff >= now - if game.live { 4 * 3600 } else { 600 } && seen.insert(&game.id)
            {
                result.fixtures.push(game.clone());
            }
        }
    }
    result.fixtures.sort_by(|a, b| {
        (!a.live, a.kickoff, a.league, &a.id).cmp(&(!b.live, b.kickoff, b.league, &b.id))
    });
    Ok(result)
}

// Pad whole words so short club names don't match substrings in other clubs.
fn normalized(text: &str) -> String {
    let text = text
        .to_lowercase()
        .replace('ä', "a")
        .replace('ö', "o")
        .replace('ü', "u")
        .replace('ß', "ss")
        .replace(['é', 'è'], "e")
        .replace('á', "a")
        .replace('í', "i")
        .replace('ó', "o");
    let parts: Vec<_> = text
        .split(|c: char| !c.is_alphanumeric())
        .filter(|s| !s.is_empty())
        .collect();
    format!(" {} ", parts.join(" "))
}

fn aliases(team: &Team) -> Vec<String> {
    let name = normalized(&team.name);
    let mut names = vec![name.clone(), normalized(&team.short)];
    for (english, local) in [
        ("hannover", "hannover"),
        ("heidenheim", "heidenheim"),
        ("darmstadt", "darmstadt"),
        ("bayern munich", "bayern munchen"),
        ("dortmund", "bvb"),
        ("cologne", "koln"),
        ("monchengladbach", "gladbach"),
        ("hamburg", "hsv"),
        ("schalke", "s04"),
        ("manchester united", "man utd"),
        ("manchester city", "man city"),
        ("paris saint germain", "psg"),
        ("internazionale", "inter mailand"),
        ("tottenham", "spurs"),
        ("atletico madrid", "atletico"),
    ] {
        if name.contains(english) {
            names.push(normalized(local));
        }
    }
    // "SC Freiburg" -> "freiburg", so venue descriptions ("in Freiburg") match.
    let mut words = name.split_whitespace().peekable();
    while words
        .next_if(|w| {
            matches!(
                *w,
                "1" | "sc"
                    | "sv"
                    | "vfb"
                    | "vfl"
                    | "tsg"
                    | "fsv"
                    | "rb"
                    | "bv"
                    | "tsv"
                    | "spvgg"
                    | "ssv"
                    | "fc"
            )
        })
        .is_some()
    {}
    let rest = words.collect::<Vec<_>>().join(" ");
    if rest.len() >= 4 && rest != name.trim() {
        names.push(normalized(&rest));
    }
    if let Some((_, city)) = name.trim().split_once("fc ") {
        if city.len() >= 4 {
            names.push(normalized(city));
        }
    }
    names.retain(|s| {
        s.trim().len() >= 3 && !matches!(s.trim(), "united" | "city" | "real" | "borussia")
    });
    names.sort();
    names.dedup();
    names
}

struct Pair {
    venue: Option<String>,
    home: Vec<String>,
    away: Vec<String>,
}

impl Pair {
    fn new(game: &Fixture) -> Self {
        Self {
            venue: game
                .venue
                .as_deref()
                .map(|name| normalized(name).replace(" stadium ", " stadion "))
                .filter(|name| {
                    name.trim().len() >= 4 && !matches!(name.trim(), "stadion" | "arena" | "park")
                }),
            home: aliases(&game.home),
            away: aliases(&game.away),
        }
    }

    fn matches(&self, text: &str) -> bool {
        self.home.iter().any(|h| text.contains(h)) && self.away.iter().any(|a| text.contains(a))
    }
}

fn excluded(text: &str) -> bool {
    [
        "highlights",
        "replay",
        "wiederholung",
        "zusammenfassung",
        "preview",
        "vorschau",
        "alle spiele alle tore",
        "highlight",
        "multiview",
        "multifeed",
        "simulcast",
        "classic",
        "magazin",
        "women",
        "frauen",
        "u19",
        "youth",
    ]
    .iter()
    .any(|word| text.contains(&format!(" {word} ")))
}

/// How far ahead the guide is searched, so upcoming games can be tuned early.
pub(crate) const LOOKAHEAD: i64 = 24 * 3600;

#[tauri::command]
pub async fn football_streams() -> Result<HashMap<String, variants::Hit>, String> {
    let now = Utc::now().timestamp();
    let games: Vec<_> = CACHE
        .lock()
        .await
        .values()
        .flat_map(|day| day.fixtures.iter())
        .filter(|f| f.live || (now - 600..=now + LOOKAHEAD).contains(&f.kickoff))
        .cloned()
        .collect();
    if games.is_empty() {
        return Ok(HashMap::new());
    }
    find_streams(&games)
        .await
        .map_err(|_| "Guide unavailable".to_owned())
}

fn broadcast_id(
    games: &[Fixture],
    pairs: &[Pair],
    title: &str,
    description: &str,
    start: i64,
    stop: i64,
) -> Option<String> {
    let title = normalized(title);
    if excluded(&title) {
        return None;
    }
    let league = if title.contains(" 2 bl ")
        || title.contains(" 2 bundesliga ")
        || title.contains(" zweite bundesliga ")
    {
        Some("ger.2")
    } else if title.contains(" bundesliga ") || title.contains(" bl ") {
        Some("ger.1")
    } else if title.contains(" champions league ") || title.contains(" ucl ") {
        Some("uefa.champions")
    } else if title.contains(" dfb pokal ") {
        Some("ger.dfb_pokal")
    } else if title.contains(" premier league ") || title.starts_with(" pl ") {
        Some("eng.1")
    } else {
        None
    };
    let eligible = || {
        games.iter().enumerate().filter(|(_, g)| {
            league.is_none_or(|l| l == g.league)
                // Later slots on the same day are replays, not the live broadcast.
                && start <= g.kickoff + 1800
                && stop >= g.kickoff - 5400
        })
    };
    if title.contains(" konferenz ")
        || title.contains(" conference ")
        || title.contains(" konferenzschaltung ")
    {
        let league = league?;
        let game = eligible().min_by_key(|(_, g)| (g.kickoff - start).abs())?.1;
        return Some(format!("conference:{league}:{}", game.kickoff));
    }
    let details = normalized(description);
    // Sky often lists simultaneous matches as just "PL" with the stadium in the
    // description. City alone is ambiguous (e.g. Liverpool hosts Everton too).
    if league == Some("eng.1") {
        let venue_text = details.replace(" stadium ", " stadion ");
        let mut venues = eligible().filter(|(i, _)| {
            pairs[*i]
                .venue
                .as_ref()
                .is_some_and(|venue| venue_text.contains(venue))
        });
        if let Some((_, game)) = venues.next() {
            return venues.next().is_none().then(|| game.id.clone());
        }
    }
    let mut matches = eligible().filter(|(i, _)| {
        let pair = &pairs[*i];
        pair.matches(&title)
            || (league.is_some() && pair.matches(&details))
            || (matches!(league, Some("ger.1" | "ger.2"))
                && details.contains(" aus ")
                && pair
                    .home
                    .iter()
                    .any(|name| details.contains(&format!(" in{name}"))))
    });
    match matches.by_ref().take(2).collect::<Vec<_>>().as_slice() {
        [(_, game)] => return Some(game.id.clone()),
        [] => {}
        _ => return None,
    }
    // Generic slots such as "Bundesliga 26/27" name no teams. Accept one only when it
    // spans a whole match and exactly one fixture of that league kicks off inside it.
    let league = league?;
    if stop - start < 105 * 60
        || title.contains(" alle tore ")
        || details.contains(" stadion")
        || details.contains(" stadium ")
        || details.contains(" arena")
    {
        return None;
    }
    let mut covering = games
        .iter()
        .filter(|g| g.league == league && start <= g.kickoff && stop >= g.kickoff + 105 * 60);
    let game = covering.next()?;
    let Some(other) = covering.next() else {
        return Some(game.id.clone());
    };
    // A generic Premier League listing may belong to any game in the slot.
    // Keep it separate from confirmed matches and their automatic retries.
    if league == "eng.1"
        && other.kickoff == game.kickoff
        && covering.all(|g| g.kickoff == game.kickoff)
        && matches!(
            title.trim(),
            "pl" | "premier league" | "fussball premier league" | "fussball england premier league"
        )
    {
        return Some(format!("unassigned:{league}:{}", game.kickoff));
    }
    None
}

async fn find_streams(games: &[Fixture]) -> Result<HashMap<String, variants::Hit>> {
    let pairs: Vec<_> = games.iter().map(Pair::new).collect();
    let mut candidates: HashMap<String, Vec<Channel>> = HashMap::new();
    for source in sql::get_enabled_sources()?
        .into_iter()
        .filter(|s| s.source_type == source_type::XTREAM)
    {
        let id = source.id.context("Missing source id")?;
        let now = Utc::now().timestamp();
        // A channel may carry one event now and others later today.
        let mut current: HashMap<u64, String> = HashMap::new();
        let mut later: HashMap<u64, HashMap<String, i64>> = HashMap::new();
        guide::football_listings(source, |stream, title, description, start, stop| {
            if let Some(key) = broadcast_id(games, &pairs, title, description, start, stop) {
                if start <= now {
                    current.insert(stream, key);
                } else {
                    let first = later.entry(stream).or_default().entry(key).or_insert(start);
                    *first = (*first).min(start);
                }
            }
        })
        .await?;
        let mut streams: HashMap<u64, Vec<String>> = HashMap::new();
        for (stream, key) in &current {
            streams.entry(*stream).or_default().push(key.clone());
        }
        for (stream, keys) in later {
            for (key, start) in keys {
                if current.get(&stream) != Some(&key) {
                    streams
                        .entry(stream)
                        .or_default()
                        .push(format!("upcoming:{start}:{key}"));
                }
            }
        }
        if !streams.is_empty() {
            let sql = sql::get_conn()?;
            append_channels(&sql, id, &streams, &mut candidates)?;
        }
    }
    Ok(rank(candidates))
}

fn append_channels(
    sql: &rusqlite::Connection,
    id: i64,
    streams: &HashMap<u64, Vec<String>>,
    candidates: &mut HashMap<String, Vec<Channel>>,
) -> Result<()> {
    let matched = variants::sports_channels(sql, id, &streams.keys().copied().collect::<Vec<_>>())?;
    // Numbered Sky feeds sometimes carry only the league name on one quality.
    // Share a match only when the exact numbered feed has one unambiguous event.
    static FEED: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(r"(?i)^DE: (?:VIP )?SKY SPORT BUNDESLIGA [0-9]+\b").unwrap()
    });
    let mut feeds: HashMap<String, HashSet<String>> = HashMap::new();
    for channel in matched {
        for key in channel
            .stream_id
            .and_then(|key| streams.get(&key))
            .into_iter()
            .flatten()
        {
            if let Some(feed) = FEED.find(&channel.name) {
                // Live and upcoming events share a feed independently.
                feeds
                    .entry(format!(
                        "{}|{}",
                        feed.as_str().to_uppercase(),
                        key.starts_with("upcoming:")
                    ))
                    .or_default()
                    .insert(key.clone());
            }
            candidates
                .entry(key.clone())
                .or_default()
                .push(channel.clone());
        }
    }
    if !feeds.is_empty() {
        let mut stmt = sql.prepare("SELECT * FROM channels WHERE source_id=? AND media_type=? AND hidden=0 AND url IS NOT NULL AND name LIKE 'DE:%SKY SPORT BUNDESLIGA %'")?;
        for row in stmt.query_map(
            rusqlite::params![id, crate::media_type::LIVESTREAM],
            sql::row_to_channel,
        )? {
            let channel = row?;
            if channel.stream_id.is_some_and(|s| streams.contains_key(&s)) {
                continue;
            }
            if let Some(feed) = FEED.find(&channel.name) {
                for upcoming in [false, true] {
                    let name = format!("{}|{upcoming}", feed.as_str().to_uppercase());
                    if let Some(keys) = feeds.get(&name).filter(|k| k.len() == 1) {
                        candidates
                            .get_mut(keys.iter().next().unwrap())
                            .unwrap()
                            .push(channel.clone());
                    }
                }
            }
        }
    }
    Ok(())
}

fn rank(candidates: HashMap<String, Vec<Channel>>) -> HashMap<String, variants::Hit> {
    candidates
        .into_iter()
        .map(|(id, channels)| (id, variants::rank_sports(channels)))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn reads_teams_and_status_without_scores() {
        let mut event = json!({
            "id": "91", "date": "2026-03-10T17:45Z",
            "status": {"type": {"state":"in","name":"STATUS_HALFTIME"}},
            "competitions": [{"competitors": [
                {"homeAway":"away","team":{"displayName":"Werder Bremen","shortDisplayName":"Bremen"},"score":"2"},
                {"homeAway":"home","team":{"displayName":"Bayern Munich","shortDisplayName":"Bayern"}}
            ]}]
        });
        let game = parse_event(&event, "ger.1").unwrap();
        assert_eq!(game.home.name, "Bayern Munich");
        assert!(game.live);
        assert!(!serde_json::to_string(&game).unwrap().contains("score"));
        let pair = Pair::new(&game);
        assert!(pair.matches(&normalized(
            "Bundesliga: FC Bayern München - SV Werder Bremen"
        )));
        assert!(!pair.matches(&normalized("FC Bayern München gegen Borussia Dortmund")));
        assert!(!pair.matches(&normalized("Bayern vs Bremerhaven")));
        assert!(excluded(&normalized("Bayern - Bremen: Highlights")));
        event["status"]["type"] = json!({"state":"pre", "name":"STATUS_SCHEDULED"});
        assert!(!parse_event(&event, "ger.1").unwrap().live);
        event["status"]["type"]["name"] = json!("STATUS_POSTPONED");
        assert!(parse_event(&event, "ger.1").is_none());
        event["status"]["type"]["state"] = json!("post");
        assert!(parse_event(&event, "ger.1").is_none());
    }

    #[test]
    fn offers_only_enabled_matching_streams_in_quality_order() -> Result<()> {
        let db = rusqlite::Connection::open_in_memory()?;
        db.execute_batch("CREATE TABLE channels(id INTEGER PRIMARY KEY, name TEXT, source_id INTEGER,
            media_type INTEGER DEFAULT 0, favorite INTEGER DEFAULT 0, group_id, image, url DEFAULT 'test',
            episode_num, stream_id INTEGER, tv_archive, season_id, hidden INTEGER DEFAULT 0);
            INSERT INTO channels(name, source_id, stream_id, hidden) VALUES
            ('DE: DAZN 1 HD',1,1,0), ('DE: DAZN 1 QHD',1,2,0), ('Hidden',1,2,1),
            ('Other provider',2,2,0), ('Other game',1,3,0), ('EN: Sport UHD',1,4,0)")?;
        let mut candidates = HashMap::new();
        let streams = [1, 2, 4].map(|id| (id, vec!["7".to_owned()])).into();
        append_channels(&db, 1, &streams, &mut candidates)?;
        let results = rank(candidates);
        assert_eq!(results["7"].channel.stream_id, Some(2));
        let retries: Vec<_> = results["7"]
            .alternatives
            .iter()
            .map(|c| c.stream_id)
            .collect();
        assert_eq!(retries, vec![Some(1), Some(4)]);
        Ok(())
    }

    #[test]
    fn venue_and_conference_are_distinct() {
        let club = |name: &str| Team {
            name: name.into(),
            short: name.into(),
            logo: None,
        };
        let games = [Fixture {
            id: "7".into(),
            league: "ger.2",
            kickoff: 10000,
            live: false,
            venue: None,
            home: club("Hannover 96"),
            away: club("Kaiserslautern"),
        }];
        let pairs = games.each_ref().map(Pair::new);
        let id = |title, details| broadcast_id(&games, &pairs, title, details, 8000, 10000);
        assert_eq!(
            id("2. BL", "Aus der Arena in Hannover, Deutschland.").as_deref(),
            Some("7")
        );
        assert_eq!(
            id("2. BL: Sonntags-Konferenz", "").as_deref(),
            Some("conference:ger.2:10000")
        );
        assert_eq!(id("2. BL: Highlights", "Aus der Arena in Hannover"), None);
        assert_eq!(id("Bundesliga", "Aus der Arena in Hannover"), None);
    }

    #[test]
    fn generic_slots_need_one_covered_kickoff_and_replays_are_ignored() {
        let club = |name: &str| Team {
            name: name.into(),
            short: name.into(),
            logo: None,
        };
        let game = |id: &str, kickoff, home: &str| Fixture {
            id: id.into(),
            league: "ger.1",
            kickoff,
            live: false,
            venue: None,
            home: club(home),
            away: club("VfB Stuttgart"),
        };
        let games = [
            game("1", 10000, "SC Freiburg"),
            game("2", 17200, "Union Berlin"),
        ];
        let pairs = games.each_ref().map(Pair::new);
        let id =
            |title, details, start, stop| broadcast_id(&games, &pairs, title, details, start, stop);
        // DAZN: pre-match show through full time, no team names.
        assert_eq!(
            id("Bundesliga 26/27", "", 7300, 16300).as_deref(),
            Some("1")
        );
        assert_eq!(id("Bundesliga 26/27", "", 7300, 8800), None);
        assert_eq!(id("Frauen Bundesliga 26/27", "", 7300, 16300), None);
        // A slot two hours after kickoff naming the first venue is a replay, not game 2.
        assert_eq!(
            id(
                "BL",
                "Aus dem Europa-Park Stadion in Freiburg.",
                17200,
                24400
            ),
            None
        );
        assert_eq!(
            id(
                "BL",
                "Aus dem Europa-Park Stadion in Freiburg.",
                7300,
                16300
            )
            .as_deref(),
            Some("1")
        );
    }

    #[test]
    fn concurrent_premier_league_matches_use_stadium_instead_of_city() {
        let fixture = |home: &str, venue: &str| {
            parse_event(
                &json!({
                    "id": home, "date": "2026-12-26T15:00Z", "status":{"type":{"state":"in"}},
                    "competitions":[{"venue":{"fullName":venue}, "competitors":[
                        {"homeAway":"home","team":{"displayName":home}},
                        {"homeAway":"away","team":{"displayName":"Visitors"}}
                    ]}]
                }),
                "eng.1",
            )
            .unwrap()
        };
        let games = [
            fixture("Tottenham", "Tottenham Hotspur Stadium"),
            fixture("Everton", "Hill Dickinson Stadium"),
            fixture("Ipswich", "Portman Road"),
            fixture("Fulham", "Craven Cottage"),
        ];
        let pairs = games.each_ref().map(Pair::new);
        let start = games[0].kickoff;
        let id = |title, details| {
            broadcast_id(&games, &pairs, title, details, start - 600, start + 7200)
        };
        assert_eq!(
            id("PL", "Aus dem Tottenham Hotspur Stadion in London.").as_deref(),
            Some("Tottenham")
        );
        assert_eq!(
            id("PL", "Aus dem Hill Dickinson Stadium in Liverpool.").as_deref(),
            Some("Everton")
        );
        assert_eq!(
            id("PL", "Aus dem Portman Road Stadium in Ipswich.").as_deref(),
            Some("Ipswich")
        );
        assert_eq!(id("PL", "Aus dem anderen Stadion in London."), None);
        assert_eq!(id("PL: Highlights", "Craven Cottage"), None);
        assert_eq!(
            id("Fußball: England, Premier League", ""),
            Some(format!("unassigned:eng.1:{start}"))
        );
        assert_eq!(
            broadcast_id(
                &games[..1],
                &pairs[..1],
                "Premier League",
                "",
                start,
                start + 7200
            )
            .as_deref(),
            Some("Tottenham")
        );
    }

    #[tokio::test]
    #[ignore = "requires ESPN network access"]
    async fn live_feed() {
        let schedule = football_schedule(false).await.unwrap();
        println!(
            "{} fixtures, unavailable: {:?}",
            schedule.fixtures.len(),
            schedule.unavailable
        );
        assert!(schedule.unavailable.is_empty());
    }
}
