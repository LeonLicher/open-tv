use crate::{
    media_type, source_type, sql,
    types::Source,
    utils,
    variants::{self, Hit},
    xtream,
};
use anyhow::{Context, Result, ensure};
use chrono::{DateTime, NaiveDateTime, Utc};
use flate2::read::GzDecoder;
use quick_xml::{Reader, events::Event};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    io::{BufReader, Read},
    time::{Duration, Instant},
};
use tokio::sync::Mutex;

#[derive(Clone, Serialize)]
struct Programme {
    title: String,
    start: i64,
    stop: i64,
    #[serde(skip)]
    searchable: String,
}

struct Guide {
    source_updated: Option<i64>,
    loaded: Instant,
    programmes: HashMap<u64, Vec<Programme>>,
}

// Share downloads between successive keystrokes, including failed attempts.
static CACHE: std::sync::LazyLock<Mutex<HashMap<i64, Guide>>> =
    std::sync::LazyLock::new(Default::default);

#[derive(Deserialize)]
struct Mapping {
    stream_id: serde_json::Value,
    epg_channel_id: Option<serde_json::Value>,
    name: Option<String>,
}

fn timestamp(value: &str) -> Option<i64> {
    DateTime::parse_from_str(value, "%Y%m%d%H%M%S %z")
        .map(|dt| dt.timestamp())
        .ok()
        .or_else(|| {
            NaiveDateTime::parse_from_str(value, "%Y%m%d%H%M%S")
                .ok()
                .map(|dt| dt.and_utc().timestamp())
        })
}

fn parse_xml(data: &[u8], now: i64) -> Result<HashMap<String, Vec<Programme>>> {
    let input: Box<dyn Read> = if data.starts_with(&[0x1f, 0x8b]) {
        Box::new(GzDecoder::new(data))
    } else {
        Box::new(data)
    };
    let mut reader = Reader::from_reader(BufReader::new(input.take(512 * 1024 * 1024)));
    let mut buf = Vec::new();
    let mut listings: HashMap<String, Vec<Programme>> = HashMap::new();
    let mut current = None;
    let mut title = String::new();
    let mut subtitle = String::new();
    let mut description = String::new();
    enum Field {
        Title,
        Subtitle,
        Description,
    }
    let mut field = None;
    loop {
        match reader.read_event_into(&mut buf)? {
            Event::Start(tag) if tag.name().as_ref() == b"programme" => {
                let mut id = String::new();
                let mut start = None;
                let mut stop = None;
                for attr in tag.attributes().flatten() {
                    let value = attr.unescape_value()?;
                    match attr.key.as_ref() {
                        b"channel" => id = value.into_owned(),
                        b"start" => start = timestamp(&value),
                        b"stop" => stop = timestamp(&value),
                        _ => {}
                    }
                }
                current = start
                    .zip(stop)
                    .filter(|&(a, b)| !id.is_empty() && a < b && b > now && a <= now + 72 * 3600)
                    .map(|(a, b)| (id, a, b));
                title.clear();
                subtitle.clear();
                description.clear();
            }
            Event::Start(tag) if current.is_some() => {
                field = match tag.name().as_ref() {
                    b"title" if title.is_empty() => Some(Field::Title),
                    b"sub-title" if subtitle.is_empty() => Some(Field::Subtitle),
                    b"desc"
                        if current
                            .as_ref()
                            .is_some_and(|(_, start, _)| *start <= now + 7200) =>
                    {
                        Some(Field::Description)
                    }
                    _ => None,
                };
            }
            event @ (Event::Text(_) | Event::CData(_)) if field.is_some() => {
                let value = match event {
                    Event::Text(text) => text.unescape()?.into_owned(),
                    Event::CData(text) => String::from_utf8_lossy(&text).into_owned(),
                    _ => unreachable!(),
                };
                match field {
                    Some(Field::Title) => title.push_str(&value),
                    Some(Field::Subtitle) => subtitle.push_str(&value),
                    Some(Field::Description) => {
                        description.push(' ');
                        description.push_str(&value);
                    }
                    None => {}
                }
            }
            Event::End(tag) => {
                field = None;
                if tag.name().as_ref() == b"programme" {
                    if let Some((id, start, stop)) =
                        current.take().filter(|_| !title.trim().is_empty())
                    {
                        // Sports guides often put the fixture in <sub-title>.
                        let mut title = title.trim().to_owned();
                        let subtitle = subtitle.trim();
                        if !subtitle.is_empty() && !title.contains(subtitle) {
                            title = format!("{title} – {subtitle}");
                        }
                        // Keep the longer schedule only for darts, without loading days of descriptions.
                        if start > now + 7200 && !is_darts(&title) {
                            buf.clear();
                            continue;
                        }
                        listings.entry(id).or_default().push(Programme {
                            title: title.clone(),
                            start,
                            stop,
                            searchable: format!("{title} {description}").to_lowercase(),
                        });
                    }
                }
            }
            Event::Eof => break,
            _ => {}
        }
        buf.clear();
    }
    Ok(listings)
}

fn map_streams(
    streams: Vec<Mapping>,
    listings: HashMap<String, Vec<Programme>>,
) -> HashMap<u64, Vec<Programme>> {
    let mut programmes = HashMap::new();
    let mut aliases = HashMap::new();
    let mut missing = vec![];
    for stream in streams {
        let Some(id) = stream
            .stream_id
            .as_u64()
            .or_else(|| stream.stream_id.as_str()?.parse().ok())
        else {
            continue;
        };
        let name = stream.name.unwrap_or_default();
        let base = variants::split_name(&name).0.to_lowercase();
        let key = stream
            .epg_channel_id
            .and_then(|v| {
                v.as_str()
                    .map(str::to_owned)
                    .or_else(|| v.as_u64().map(|n| n.to_string()))
            })
            .unwrap_or_default();
        if let Some(items) = listings.get(key.trim()) {
            if !base.is_empty() {
                aliases.insert(base, items);
            }
            programmes.insert(id, items.clone());
        } else if key.trim().is_empty() {
            missing.push((id, base));
        }
    }
    for (id, base) in missing {
        if let Some(&items) = aliases.get(&base) {
            programmes.insert(id, items.clone());
        }
    }
    programmes
}

async fn download(mut source: Source) -> Result<HashMap<u64, Vec<Programme>>> {
    let client = reqwest::Client::builder()
        .user_agent(utils::get_user_agent_from_source(&source)?)
        .timeout(Duration::from_secs(60))
        .build()?;
    let mut api = xtream::build_xtream_url(&mut source)?;
    let mut xml = api.clone();
    xml.set_path("/xmltv.php");
    api.query_pairs_mut()
        .append_pair("action", "get_live_streams");
    let streams: Vec<Mapping> = client
        .get(api)
        .send()
        .await?
        .error_for_status()?
        .json()
        .await?;
    let mut response = client.get(xml).send().await?.error_for_status()?;
    let mut data = Vec::new();
    while let Some(chunk) = response.chunk().await? {
        ensure!(
            data.len() + chunk.len() <= 128 * 1024 * 1024,
            "Guide too large"
        );
        data.extend_from_slice(&chunk);
    }
    tokio::task::spawn_blocking(move || {
        let listings = parse_xml(&data, Utc::now().timestamp())?;
        Ok(map_streams(streams, listings))
    })
    .await?
}

#[derive(Deserialize)]
pub(crate) struct GuideTile {
    id: i64,
    source_id: i64,
    stream_ids: Vec<u64>,
}

#[derive(Serialize, Default)]
pub(crate) struct Results {
    channels: Vec<LiveHit>,
    now_playing: HashMap<i64, Programme>,
    unavailable: bool,
}

#[derive(Serialize)]
pub(crate) struct LiveHit {
    #[serde(flatten)]
    hit: Hit,
    programme: Programme,
}

#[tauri::command]
pub async fn search_programmes(
    query: String,
    group_streams: bool,
    tiles: Vec<GuideTile>,
) -> Result<Results, String> {
    // HTTP errors may contain provider credentials. Keep them out of the webview.
    search(&query, group_streams, &tiles)
        .await
        .map_err(|_| "TV guide unavailable".to_owned())
}

async fn cached_guide(cache: &mut HashMap<i64, Guide>, source: Source) -> Result<&Guide> {
    let id = source.id.context("Missing source id")?;
    let source_updated = source.last_updated;
    if cache.get(&id).is_none_or(|g| {
        g.source_updated != source_updated
            || g.loaded.elapsed().as_secs() >= if g.programmes.is_empty() { 60 } else { 3600 }
    }) {
        let programmes = download(source).await.unwrap_or_default();
        cache.insert(
            id,
            Guide {
                source_updated,
                loaded: Instant::now(),
                programmes,
            },
        );
    }
    Ok(&cache[&id])
}

pub(crate) async fn current_titles(source: Source, mut visit: impl FnMut(u64, &str)) -> Result<()> {
    let mut cache = CACHE.lock().await;
    let guide = cached_guide(&mut cache, source).await?;
    let now = Utc::now().timestamp();
    for (&id, listings) in &guide.programmes {
        if let Some(item) = listings.iter().find(|p| p.start <= now && now < p.stop) {
            visit(id, &item.title);
        }
    }
    Ok(())
}

fn is_darts(title: &str) -> bool {
    use regex::Regex;
    use std::sync::LazyLock;
    static SPORT: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(
        r"(?i)\b(?:darts(?:wm|weltmeisterschaft)?|dart(?:s)?[- ](?:wm|weltmeisterschaft)|pdc|steeldarts|softdarts)\b"
    ).unwrap()
    });
    static REPLAY: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(
        r"(?i)\b(?:highlights?|replay|repeat|rerun|wiederholung|wdh|zusammenfassung|rückblick|preview|vorschau|documentary|doku|magazin)\b"
    ).unwrap()
    });
    SPORT.is_match(title) && !REPLAY.is_match(title)
}

type Sessions = std::collections::BTreeMap<(i64, String), (Programme, Vec<crate::types::Channel>)>;

fn append_darts(
    sql: &rusqlite::Connection,
    id: i64,
    guide: &Guide,
    now: i64,
    sessions: &mut Sessions,
) -> Result<()> {
    let mut listings = HashMap::new();
    for (&stream, programmes) in &guide.programmes {
        for p in programmes {
            if p.stop > now && is_darts(&p.title) {
                listings.entry(stream).or_insert_with(Vec::new).push(p);
            }
        }
    }
    if listings.is_empty() {
        return Ok(());
    }
    let ids = listings.keys().copied().collect::<Vec<_>>();
    for channel in variants::sports_channels(sql, id, &ids)? {
        let Some(items) = channel.stream_id.and_then(|stream| listings.get(&stream)) else {
            continue;
        };
        for &p in items {
            let key = (p.start, p.title.to_lowercase());
            let (_, channels) = sessions.entry(key).or_insert_with(|| (p.clone(), vec![]));
            if channels.last().is_none_or(|last| last.id != channel.id) {
                channels.push(channel.clone());
            }
        }
    }
    Ok(())
}

#[tauri::command]
pub async fn darts_schedule() -> Result<Vec<LiveHit>, String> {
    darts()
        .await
        .map_err(|_| "Darts guide unavailable".to_owned())
}

async fn darts() -> Result<Vec<LiveHit>> {
    let mut sessions = Sessions::new();
    let mut available = false;
    for source in sql::get_enabled_sources()?
        .into_iter()
        .filter(|s| s.source_type == source_type::XTREAM)
    {
        let id = source.id.context("Missing source id")?;
        let mut cache = CACHE.lock().await;
        let guide = cached_guide(&mut cache, source).await?;
        if !guide.programmes.is_empty() {
            available = true;
            let db = sql::get_conn()?;
            append_darts(&db, id, guide, Utc::now().timestamp(), &mut sessions)?;
        }
    }
    ensure!(available, "No TV guide");
    Ok(sessions
        .into_values()
        .map(|(programme, channels)| LiveHit {
            programme,
            hit: variants::rank_sports(channels),
        })
        .collect())
}

async fn search(query: &str, grouped: bool, tiles: &[GuideTile]) -> Result<Results> {
    let query = query.to_lowercase();
    let words: Vec<_> = query.split_whitespace().collect();
    let mut results = Results::default();
    if words.is_empty() && tiles.is_empty() {
        return Ok(results);
    }
    let sources = sql::get_enabled_sources()?;
    let mut cache = CACHE.lock().await;
    cache.retain(|id, _| sources.iter().any(|source| source.id == Some(*id)));
    for source in sources
        .into_iter()
        .filter(|s| s.source_type == source_type::XTREAM)
    {
        let id = source.id.context("Missing source id")?;
        if words.is_empty() && !tiles.iter().any(|tile| tile.source_id == id) {
            continue;
        }
        let guide = cached_guide(&mut cache, source).await?;
        results.unavailable |= guide.programmes.is_empty();
        let now = Utc::now().timestamp();
        append_now_playing(id, guide, tiles, now, &mut results.now_playing);
        if !words.is_empty() {
            let sql = sql::get_conn()?;
            append_matches(&sql, id, guide, &words, now, grouped, &mut results.channels)?;
        }
    }
    results
        .channels
        .sort_by_key(|h| !h.programme.title.to_lowercase().contains(query.trim()));
    Ok(results)
}

fn append_now_playing(
    source_id: i64,
    guide: &Guide,
    tiles: &[GuideTile],
    now: i64,
    output: &mut HashMap<i64, Programme>,
) {
    for tile in tiles.iter().filter(|t| t.source_id == source_id) {
        // Prefer the selected quality's guide, then a sibling with coverage.
        let current = tile.stream_ids.iter().find_map(|stream| {
            guide
                .programmes
                .get(stream)?
                .iter()
                .find(|p| p.start <= now && now < p.stop)
        });
        if let Some(programme) = current {
            output.insert(tile.id, programme.clone());
        }
    }
}

fn append_matches(
    sql: &rusqlite::Connection,
    id: i64,
    guide: &Guide,
    words: &[&str],
    now: i64,
    grouped: bool,
    channels: &mut Vec<LiveHit>,
) -> Result<()> {
    let matches: HashMap<_, _> = guide
        .programmes
        .iter()
        .filter_map(|(&stream, items)| {
            items
                .iter()
                .find(|p| {
                    p.start <= now
                        && now < p.stop
                        && words.iter().all(|word| p.searchable.contains(word))
                })
                .map(|p| (stream, p))
        })
        .collect();
    if matches.is_empty() {
        return Ok(());
    }
    let mut stmt = sql.prepare(
        "SELECT * FROM channels WHERE source_id = ? AND media_type = ? AND hidden = 0
             AND url IS NOT NULL AND stream_id IN (SELECT value FROM json_each(?)) ORDER BY id",
    )?;
    let ids = serde_json::to_string(&matches.keys().collect::<Vec<_>>())?;
    let mut rows = stmt.query(rusqlite::params![id, media_type::LIVESTREAM, ids])?;
    let mut hits = vec![];
    if grouped {
        hits = variants::page(&mut rows, 0, usize::MAX)?;
    } else {
        while let Some(row) = rows.next()? {
            hits.push(sql::row_to_channel(row)?.into());
        }
    }
    for hit in hits {
        if let Some(programme) = hit.channel.stream_id.and_then(|key| matches.get(&key)) {
            channels.push(LiveHit {
                hit,
                programme: (*programme).clone(),
            });
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn darts_sessions_group_variants_and_retain_upcoming_broadcasts() -> Result<()> {
        let now = timestamp("20261218200000 +0000").unwrap();
        let data = br#"<tv>
          <programme channel="a" start="20261218190000 +0000" stop="20261218210000 +0000"><title>Darts-WM</title></programme>
          <programme channel="a" start="20261219130000 +0000" stop="20261219170000 +0000"><title>Sport</title><sub-title>PDC World Championship</sub-title></programme>
          <programme channel="a" start="20261218210000 +0000" stop="20261218220000 +0000"><title>Darts Highlights</title></programme>
          <programme channel="a" start="20261219110000 +0000" stop="20261219120000 +0000"><title>Football</title></programme>
        </tv>"#;
        let items = parse_xml(data, now)?.remove("a").unwrap();
        assert_eq!(items.len(), 3);
        assert!(is_darts("Premier League Darts"));
        assert!(!is_darts("Darts - Wiederholung"));
        let guide = Guide {
            loaded: Instant::now(),
            source_updated: None,
            programmes: HashMap::from([(1, items.clone()), (2, items)]),
        };
        let db = rusqlite::Connection::open_in_memory()?;
        db.execute_batch("CREATE TABLE channels(id INTEGER PRIMARY KEY, name TEXT, source_id INTEGER,
            media_type INTEGER DEFAULT 0, favorite INTEGER DEFAULT 0, group_id, image, url DEFAULT 'test',
            episode_num, stream_id INTEGER, tv_archive, season_id, hidden INTEGER DEFAULT 0);
            INSERT INTO channels(name, source_id, stream_id, hidden) VALUES
            ('DE: Sport HD',1,1,0), ('DE: Sport FHD',1,2,0), ('Hidden',1,2,1)")?;
        let mut sessions = Sessions::new();
        append_darts(&db, 1, &guide, now, &mut sessions)?;
        assert_eq!(sessions.len(), 2);
        let (p, channels) = sessions.pop_first().unwrap().1;
        assert_eq!(p.title, "Darts-WM");
        assert_eq!(channels.len(), 2);
        assert_eq!(variants::rank_sports(channels).channel.stream_id, Some(2));
        let mut after = Sessions::new();
        append_darts(&db, 1, &guide, p.stop, &mut after)?;
        assert_eq!(after.len(), 1);
        Ok(())
    }

    #[test]
    fn current_tiles_use_source_and_variants_and_change_at_the_boundary() -> Result<()> {
        let data = br#"<tv>
          <programme channel="a" start="20260501200000 +0000" stop="20260501210000 +0000">
            <title>Bundesliga</title><sub-title>Munich vs Dortmund</sub-title>
          </programme>
          <programme channel="a" start="20260501210000 +0000" stop="20260501220000 +0000">
            <title>Highlights</title>
          </programme>
          <programme channel="b" start="20260501200000 +0000" stop="20260501210000 +0000">
            <title>Studio</title>
          </programme>
        </tv>"#;
        let now = timestamp("20260501200000 +0000").unwrap();
        let mut listings = parse_xml(data, now)?;
        let guide = Guide {
            loaded: Instant::now(),
            source_updated: None,
            programmes: HashMap::from([
                (1, listings.remove("a").unwrap()),
                (2, listings.remove("b").unwrap()),
            ]),
        };
        let tiles = [
            GuideTile {
                id: 11,
                source_id: 7,
                stream_ids: vec![99, 1],
            },
            GuideTile {
                id: 12,
                source_id: 7,
                stream_ids: vec![2, 1],
            },
            GuideTile {
                id: 13,
                source_id: 8,
                stream_ids: vec![1],
            },
            GuideTile {
                id: 14,
                source_id: 7,
                stream_ids: vec![77],
            },
        ];
        let lookup = |time| {
            let mut output = HashMap::new();
            append_now_playing(7, &guide, &tiles, time, &mut output);
            output
        };
        assert_eq!(lookup(now).len(), 2);
        assert!(lookup(now)[&11].title.contains("Munich vs Dortmund"));
        assert_eq!(lookup(now)[&12].title, "Studio");
        assert_eq!(lookup(now + 3600)[&11].title, "Highlights");
        assert!(lookup(now + 7200).is_empty());
        Ok(())
    }

    #[test]
    fn xmltv_handles_offsets_entities_and_missing_variant_ids() -> Result<()> {
        let data = br#"<tv>
          <programme channel="sport" start="20260501220000 +0200" stop="20260501230000 +0200">
            <title>Live &amp; Direct</title><desc><![CDATA[Munich vs Dortmund]]></desc>
          </programme>
          <programme channel="sport" start="20260501180000 +0000" stop="20260501200000 +0000">
            <title>Over</title>
          </programme>
          <programme channel="sport" start="bad" stop="bad"><title>Bad</title></programme>
          <programme channel="sport" start="20260502040000 +0000" stop="20260502050000 +0000">
            <title>Later</title>
          </programme>
        </tv>"#;
        let now = timestamp("20260501200000 +0000").unwrap();
        let listings = parse_xml(data, now)?;
        assert_eq!(listings["sport"].len(), 1);
        let streams = serde_json::from_str(
            r#"[
            {"stream_id":1,"epg_channel_id":"sport","name":"DE: DAZN 1 HD"},
            {"stream_id":"2","name":"DE: DAZN 1 QHD"},
            {"stream_id":3,"name":"DE: DAZN 2 QHD"}]"#,
        )?;
        let mapped = map_streams(streams, listings);
        assert_eq!(mapped.len(), 2);
        assert_eq!(mapped[&2][0].title, "Live & Direct");
        assert_eq!(mapped[&2][0].start, now);
        assert!(mapped[&2][0].searchable.contains("dortmund"));
        let db = rusqlite::Connection::open_in_memory()?;
        db.execute_batch("CREATE TABLE channels(id INTEGER PRIMARY KEY, name TEXT, source_id INTEGER,
            media_type INTEGER DEFAULT 0, favorite INTEGER DEFAULT 0, group_id, image, url DEFAULT 'test',
            episode_num, stream_id INTEGER, tv_archive, season_id, hidden INTEGER DEFAULT 0);
            INSERT INTO channels(name, source_id, stream_id, hidden) VALUES
            ('DE: DAZN 1 HD',1,1,0), ('DE: DAZN 1 QHD',1,2,0), ('Hidden',1,2,1), ('Other',2,2,0)")?;
        let guide = Guide {
            loaded: Instant::now(),
            source_updated: None,
            programmes: mapped,
        };
        let mut hits = vec![];
        append_matches(
            &db,
            1,
            &guide,
            &["dortmund", "munich"],
            now,
            true,
            &mut hits,
        )?;
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].hit.channel.stream_id, Some(2));
        assert_eq!(hits[0].hit.alternatives.len(), 1);
        let wire = serde_json::to_value(&hits[0])?;
        assert_eq!(wire["programme"]["title"], "Live & Direct");
        assert_eq!(wire["base_name"], "DE: DAZN 1");
        hits.clear();
        append_matches(&db, 1, &guide, &["munich"], now + 3600, true, &mut hits)?;
        assert!(hits.is_empty());
        Ok(())
    }
}
