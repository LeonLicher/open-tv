use crate::{guide, media_type, source_type, sql, types::Channel, variants};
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
    home: Vec<String>,
    away: Vec<String>,
}

impl Pair {
    fn new(game: &Fixture) -> Self {
        Self {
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
        "konferenz",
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

#[tauri::command]
pub async fn football_streams() -> Result<HashMap<String, variants::Hit>, String> {
    let games: Vec<_> = CACHE
        .lock()
        .await
        .values()
        .flat_map(|day| day.fixtures.iter())
        .filter(|f| f.live)
        .cloned()
        .collect();
    if games.is_empty() {
        return Ok(HashMap::new());
    }
    find_streams(&games)
        .await
        .map_err(|_| "Guide unavailable".to_owned())
}

async fn find_streams(games: &[Fixture]) -> Result<HashMap<String, variants::Hit>> {
    let pairs: Vec<_> = games.iter().map(Pair::new).collect();
    let mut candidates: HashMap<String, Vec<Channel>> = HashMap::new();
    for source in sql::get_enabled_sources()?
        .into_iter()
        .filter(|s| s.source_type == source_type::XTREAM)
    {
        let id = source.id.context("Missing source id")?;
        let mut streams = HashMap::new();
        guide::current_titles(source, |stream, title| {
            let text = normalized(title);
            if excluded(&text) {
                return;
            }
            let mut matching = pairs
                .iter()
                .enumerate()
                .filter(|(_, pair)| pair.matches(&text));
            if let Some((index, _)) = matching.next() {
                if matching.next().is_none() {
                    streams.insert(stream, index);
                }
            }
        })
        .await?;
        if streams.is_empty() {
            continue;
        }
        let sql = sql::get_conn()?;
        append_channels(&sql, id, &streams, games, &mut candidates)?;
    }
    Ok(rank(candidates))
}

fn append_channels(
    sql: &rusqlite::Connection,
    id: i64,
    streams: &HashMap<u64, usize>,
    games: &[Fixture],
    candidates: &mut HashMap<String, Vec<Channel>>,
) -> Result<()> {
    let mut stmt = sql.prepare(
        "SELECT * FROM channels WHERE source_id = ? AND media_type = ? AND hidden = 0
             AND url IS NOT NULL AND stream_id IN (SELECT value FROM json_each(?)) ORDER BY id",
    )?;
    let ids = serde_json::to_string(&streams.keys().collect::<Vec<_>>())?;
    let rows = stmt.query_map(
        rusqlite::params![id, media_type::LIVESTREAM, ids],
        sql::row_to_channel,
    )?;
    for row in rows {
        let channel = row?;
        if let Some(&index) = channel.stream_id.and_then(|key| streams.get(&key)) {
            candidates
                .entry(games[index].id.clone())
                .or_default()
                .push(channel);
        }
    }
    Ok(())
}

fn rank(candidates: HashMap<String, Vec<Channel>>) -> HashMap<String, variants::Hit> {
    candidates
        .into_iter()
        .map(|(id, mut channels)| {
            channels.sort_by_cached_key(|c| {
                std::cmp::Reverse((
                    c.name.to_ascii_uppercase().starts_with("DE:"),
                    variants::split_name(&c.name).1,
                    c.favorite,
                    c.tv_archive.unwrap_or(false),
                ))
            });
            let mut hit = variants::Hit::from(channels.remove(0));
            hit.alternatives = channels;
            (id, hit)
        })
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
        let club = |name: &str| Team {
            name: name.into(),
            short: name.into(),
            logo: None,
        };
        let game = Fixture {
            id: "7".into(),
            league: "ger.1",
            kickoff: 0,
            live: true,
            home: club("Bayern"),
            away: club("Bremen"),
        };
        let mut candidates = HashMap::new();
        let streams = HashMap::from([(1, 0), (2, 0), (4, 0)]);
        append_channels(&db, 1, &streams, &[game], &mut candidates)?;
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
