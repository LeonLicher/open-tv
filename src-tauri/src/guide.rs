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
    parse_stream(data, now)
}

fn parse_stream<'a>(data: impl Read + 'a, now: i64) -> Result<HashMap<String, Vec<Programme>>> {
    use std::io::BufRead;
    let mut data = BufReader::new(data);
    let input: Box<dyn Read + 'a> = if data.fill_buf()?.starts_with(&[0x1f, 0x8b]) {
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
                        if current.as_ref().is_some_and(|(_, start, _)| {
                            *start <= now + 7200
                                || (*start <= now + crate::football::LOOKAHEAD
                                    && is_football(&title))
                        }) =>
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
                        // Keep the longer schedule only for darts and football, without loading days of descriptions.
                        if start > now + 7200
                            && !is_darts(&title)
                            && !(start <= now + crate::football::LOOKAHEAD && is_football(&title))
                        {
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

/// Feeds downloaded chunks to the blocking XML parser as they arrive.
struct ChunkReader {
    chunks: std::sync::mpsc::Receiver<bytes::Bytes>,
    current: bytes::Bytes,
}

impl Read for ChunkReader {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        while self.current.is_empty() {
            match self.chunks.recv() {
                Ok(chunk) => self.current = chunk,
                Err(_) => return Ok(0),
            }
        }
        let n = out.len().min(self.current.len());
        out[..n].copy_from_slice(&self.current.split_to(n));
        Ok(n)
    }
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
    let streams = async {
        Ok::<Vec<Mapping>, anyhow::Error>(
            client
                .get(api)
                .send()
                .await?
                .error_for_status()?
                .json()
                .await?,
        )
    };
    let listings = async {
        let mut response = client.get(xml).send().await?.error_for_status()?;
        let (tx, rx) = std::sync::mpsc::channel();
        let parser = tokio::task::spawn_blocking(move || {
            let reader = ChunkReader {
                chunks: rx,
                current: bytes::Bytes::new(),
            };
            parse_stream(reader, Utc::now().timestamp())
        });
        let mut total = 0;
        while let Some(chunk) = response.chunk().await? {
            total += chunk.len();
            ensure!(total <= 256 * 1024 * 1024, "Guide too large");
            if tx.send(chunk).is_err() {
                break;
            }
        }
        drop(tx);
        parser.await?
    };
    let (streams, listings) = tokio::try_join!(streams, listings)?;
    Ok(map_streams(streams, listings))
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

const TTL: u64 = 3600;
/// Guides older than this get the sports channels' schedules fetched directly first.
const QUICK_AFTER: u64 = 6 * 3600;

// Sources that already got a quick sports top-up since their last full guide.
static QUICKED: std::sync::LazyLock<std::sync::Mutex<std::collections::HashSet<i64>>> =
    std::sync::LazyLock::new(Default::default);

/// Short schedules for German sports channels via the Xtream API, one request per
/// channel (quality variants share a schedule).
/// `reach`: stop trying variants once one covers this many seconds ahead.
async fn quick_sports(
    id: i64,
    mut source: Source,
    reach: i64,
) -> Result<HashMap<u64, Vec<Programme>>> {
    use futures::StreamExt;
    use regex::Regex;
    use std::sync::LazyLock;
    static SPORTS: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"(?i)^(?:DE\s*[:|]|\[(?:[^\]]+ )?DE\])[^-]*\b(?:SKY SPORT|DAZN|SPORT ?1|EUROSPORT|MAGENTA SPORT|RTL\+? SPORT|DYN|SPORTDIGITAL)\b").unwrap()
    });
    static TAGS: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"(?i)\b(?:VIP|\|?WOW\|?)\s*").unwrap());
    let mut groups: HashMap<String, Vec<u64>> = HashMap::new();
    {
        let sql = sql::get_conn()?;
        let mut stmt = sql.prepare(
            "SELECT stream_id, name FROM channels WHERE source_id = ? AND media_type = ?
                 AND hidden = 0 AND stream_id IS NOT NULL",
        )?;
        let rows = stmt.query_map(rusqlite::params![id, media_type::LIVESTREAM], |r| {
            Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))
        })?;
        for row in rows {
            let (stream, name) = row?;
            if SPORTS.is_match(&name) {
                let base = TAGS
                    .replace_all(variants::split_name(&name).0, "")
                    .to_lowercase();
                groups.entry(base).or_default().push(stream as u64);
            }
        }
    }
    let client = reqwest::Client::builder()
        .user_agent(utils::get_user_agent_from_source(&source)?)
        .timeout(Duration::from_secs(4))
        .build()?;
    let api = xtream::build_xtream_url(&mut source)?;
    let decode = |value: Option<&serde_json::Value>| {
        use base64::Engine;
        let text = value.and_then(|v| v.as_str()).unwrap_or_default();
        base64::engine::general_purpose::STANDARD
            .decode(text)
            .ok()
            .and_then(|b| String::from_utf8(b).ok())
            .unwrap_or_else(|| text.to_owned())
    };
    let number = |value: Option<&serde_json::Value>| {
        value.and_then(|v| v.as_i64().or_else(|| v.as_str()?.parse().ok()))
    };
    let now = Utc::now().timestamp();
    let results: Vec<_> = futures::stream::iter(groups.into_values().take(300))
        .map(|streams| {
            let client = &client;
            let api = &api;
            async move {
                // Variants of one channel carry schedules of different lengths (one to
                // seven days). Take the first that reaches well into the future.
                let mut best: Option<(i64, serde_json::Value)> = None;
                for stream in streams.iter().take(if reach > 86400 { 12 } else { 3 }) {
                    let mut url = api.clone();
                    url.query_pairs_mut()
                        .append_pair("action", "get_simple_data_table")
                        .append_pair("stream_id", &stream.to_string());
                    let Some(body) = async {
                        client
                            .get(url)
                            .send()
                            .await
                            .ok()?
                            .error_for_status()
                            .ok()?
                            .json::<serde_json::Value>()
                            .await
                            .ok()
                    }
                    .await
                    else {
                        continue;
                    };
                    let last = body
                        .get("epg_listings")
                        .and_then(|l| l.as_array())
                        .and_then(|l| {
                            l.iter()
                                .filter_map(|i| number(i.get("stop_timestamp")))
                                .max()
                        })
                        .unwrap_or(0);
                    if best.as_ref().is_none_or(|(b, _)| last > *b) {
                        best = Some((last, body));
                    }
                    if last >= now + reach {
                        break;
                    }
                }
                let (_, body) = best?;
                let items: Vec<Programme> = body
                    .get("epg_listings")?
                    .as_array()?
                    .iter()
                    .filter_map(|item| {
                        let title = decode(item.get("title")).trim().to_owned();
                        let start = number(item.get("start_timestamp"))?;
                        let stop = number(item.get("stop_timestamp"))?;
                        (stop > now && start < now + 8 * 86400 && !title.is_empty()).then(|| {
                            Programme {
                                searchable: format!("{title} {}", decode(item.get("description")))
                                    .to_lowercase(),
                                title,
                                start,
                                stop,
                            }
                        })
                    })
                    .collect();
                Some((streams, items))
            }
        })
        .buffer_unordered(8)
        .collect()
        .await;
    let mut programmes = HashMap::new();
    for (streams, items) in results.into_iter().flatten() {
        if !items.is_empty() {
            for stream in streams {
                programmes.insert(stream, items.clone());
            }
        }
    }
    Ok(programmes)
}
const RETRY: u64 = 60;

// Sources whose guide is being downloaded in the background.
static REFRESHING: std::sync::LazyLock<std::sync::Mutex<std::collections::HashSet<i64>>> =
    std::sync::LazyLock::new(Default::default);

/// Returns the cached guide immediately. A stale guide is refreshed in the background;
/// only the very first load (nothing in memory or on disk) waits for the download.
async fn cached_guide(cache: &mut HashMap<i64, Guide>, source: Source) -> Result<&Guide> {
    let id = source.id.context("Missing source id")?;
    if !cache.contains_key(&id) {
        if let Some(guide) = tokio::task::spawn_blocking(move || load_disk(id))
            .await
            .ok()
            .flatten()
        {
            cache.insert(id, guide);
        }
    }
    let age = cache.get(&id).map(|g| g.loaded.elapsed().as_secs());
    // An old (or missing) guide no longer covers today's broadcasts. Fetch the
    // sports channels' schedules directly, which takes about a second, and let the
    // full guide follow in the background.
    if age.is_none_or(|age| age >= QUICK_AFTER) && QUICKED.lock().unwrap().insert(id) {
        let quick = quick_sports(id, source.clone(), 12 * 3600)
            .await
            .unwrap_or_default();
        if !quick.is_empty() {
            let guide = cache.entry(id).or_insert_with(|| Guide {
                source_updated: source.last_updated,
                loaded: Instant::now()
                    .checked_sub(Duration::from_secs(TTL))
                    .unwrap_or_else(Instant::now),
                programmes: HashMap::new(),
            });
            guide.programmes.extend(quick);
        }
    }
    match cache.get(&id) {
        None => {
            let source_updated = source.last_updated;
            let programmes = download_all(id, source).await.unwrap_or_default();
            save_disk(id, source_updated, &programmes);
            QUICKED.lock().unwrap().remove(&id);
            cache.insert(
                id,
                Guide {
                    source_updated,
                    loaded: Instant::now(),
                    programmes,
                },
            );
        }
        Some(guide) => {
            let ttl = if guide.programmes.is_empty() {
                RETRY
            } else {
                TTL
            };
            if guide.source_updated != source.last_updated
                || guide.loaded.elapsed().as_secs() >= ttl
            {
                refresh_in_background(id, source);
            }
        }
    }
    Ok(&cache[&id])
}

/// Long sports schedules change rarely; fetching them hourly would mean hundreds of
/// extra provider requests per hour.
const LONG_EVERY: i64 = 6 * 3600;

// When each source last fetched the sports channels' week-long schedules.
static LAST_LONG: std::sync::LazyLock<std::sync::Mutex<HashMap<i64, i64>>> =
    std::sync::LazyLock::new(Default::default);

/// Set once at startup so background refreshes can tell the webview.
pub(crate) static APP: std::sync::OnceLock<tauri::AppHandle> = std::sync::OnceLock::new();

/// Full guide (about a day ahead) plus, every few hours, the sports channels' longer
/// schedules, so a guide saved days earlier still lists the coming weekend.
async fn download_all(id: i64, source: Source) -> Result<HashMap<u64, Vec<Programme>>> {
    let now = Utc::now().timestamp();
    let long_due = LAST_LONG
        .lock()
        .unwrap()
        .get(&id)
        .is_none_or(|last| now - last >= LONG_EVERY);
    let sports = async {
        if long_due {
            Some(quick_sports(id, source.clone(), 5 * 86400).await)
        } else {
            None
        }
    };
    let (full, sports) = tokio::join!(download(source.clone()), sports);
    let mut programmes = full?;
    if !programmes.is_empty() {
        if let Some(Ok(sports)) = sports {
            if !sports.is_empty() {
                LAST_LONG.lock().unwrap().insert(id, now);
            }
            programmes.extend(sports);
        }
    }
    Ok(programmes)
}

/// Keeps listings from the previous guide that reach beyond the new one, such as the
/// week-long sports schedules between their (less frequent) refreshes.
fn carry_over(old: &HashMap<u64, Vec<Programme>>, new: &mut HashMap<u64, Vec<Programme>>) {
    let now = Utc::now().timestamp();
    for (stream, items) in old {
        let horizon = new
            .get(stream)
            .and_then(|n| n.iter().map(|p| p.stop).max())
            .unwrap_or(now);
        let later: Vec<_> = items
            .iter()
            .filter(|p| p.start >= horizon && p.stop > now)
            .cloned()
            .collect();
        if !later.is_empty() {
            new.entry(*stream).or_default().extend(later);
        }
    }
}

fn notify_updated() {
    use tauri::Emitter;
    if let Some(app) = APP.get() {
        let _ = app.emit("guide-updated", ());
    }
}

fn refresh_in_background(id: i64, source: Source) {
    if !REFRESHING.lock().unwrap().insert(id) {
        return;
    }
    tauri::async_runtime::spawn(async move {
        let source_updated = source.last_updated;
        let result = download_all(id, source).await;
        let mut cache = CACHE.lock().await;
        match result {
            Ok(mut programmes) if !programmes.is_empty() => {
                if let Some(old) = cache.get(&id) {
                    carry_over(&old.programmes, &mut programmes);
                }
                save_disk(id, source_updated, &programmes);
                QUICKED.lock().unwrap().remove(&id);
                cache.insert(
                    id,
                    Guide {
                        source_updated,
                        loaded: Instant::now(),
                        programmes,
                    },
                );
            }
            // Keep serving the old guide and try again shortly.
            _ => {
                if let Some(guide) = cache.get_mut(&id) {
                    guide.source_updated = source_updated;
                    guide.loaded = Instant::now()
                        .checked_sub(Duration::from_secs(TTL - RETRY))
                        .unwrap_or_else(Instant::now);
                }
            }
        }
        let updated = cache
            .get(&id)
            .is_some_and(|g| g.loaded.elapsed().as_secs() < 5);
        drop(cache);
        REFRESHING.lock().unwrap().remove(&id);
        if updated {
            notify_updated();
        }
    });
}

#[derive(Serialize, Deserialize)]
struct Stored {
    source_updated: Option<i64>,
    saved: i64,
    programmes: HashMap<u64, Vec<(String, i64, i64, String)>>,
}

fn disk_path(id: i64) -> Option<std::path::PathBuf> {
    let dirs = directories::ProjectDirs::from("dev", "fredol", "open-tv")?;
    Some(dirs.cache_dir().join(format!("guide-{id}.json.gz")))
}

fn load_disk(id: i64) -> Option<Guide> {
    let file = std::fs::File::open(disk_path(id)?).ok()?;
    let stored: Stored = serde_json::from_reader(GzDecoder::new(BufReader::new(file))).ok()?;
    let now = Utc::now().timestamp();
    let age = Duration::from_secs((now - stored.saved).max(0) as u64);
    Some(Guide {
        source_updated: stored.source_updated,
        loaded: Instant::now().checked_sub(age).unwrap_or_else(Instant::now),
        programmes: stored
            .programmes
            .into_iter()
            .map(|(stream, items)| {
                let items = items
                    .into_iter()
                    .filter(|(_, _, stop, _)| *stop > now)
                    .map(|(title, start, stop, searchable)| Programme {
                        title,
                        start,
                        stop,
                        searchable,
                    })
                    .collect();
                (stream, items)
            })
            .collect(),
    })
}

fn save_disk(id: i64, source_updated: Option<i64>, programmes: &HashMap<u64, Vec<Programme>>) {
    if programmes.is_empty() {
        return;
    }
    let stored = Stored {
        source_updated,
        saved: Utc::now().timestamp(),
        programmes: programmes
            .iter()
            .map(|(stream, items)| {
                let items = items
                    .iter()
                    .map(|p| (p.title.clone(), p.start, p.stop, p.searchable.clone()))
                    .collect();
                (*stream, items)
            })
            .collect(),
    };
    // The guide is only a cache: a failed write just means a slower next start.
    tokio::task::spawn_blocking(move || -> Option<()> {
        let path = disk_path(id)?;
        std::fs::create_dir_all(path.parent()?).ok()?;
        let tmp = path.with_extension("tmp");
        let file = std::fs::File::create(&tmp).ok()?;
        let mut gz = flate2::write::GzEncoder::new(
            std::io::BufWriter::new(file),
            flate2::Compression::fast(),
        );
        serde_json::to_writer(&mut gz, &stored).ok()?;
        gz.finish().ok()?.into_inner().ok()?;
        std::fs::rename(&tmp, &path).ok()
    });
}

pub(crate) async fn football_listings(
    source: Source,
    mut visit: impl FnMut(u64, &str, &str, i64, i64),
) -> Result<()> {
    let mut cache = CACHE.lock().await;
    let guide = cached_guide(&mut cache, source).await?;
    let now = Utc::now().timestamp();
    for (&id, listings) in &guide.programmes {
        for item in listings
            .iter()
            .filter(|p| now < p.stop && p.start <= now + crate::football::LOOKAHEAD)
        {
            visit(id, &item.title, &item.searchable, item.start, item.stop);
        }
    }
    Ok(())
}

fn is_football(title: &str) -> bool {
    use regex::Regex;
    use std::sync::LazyLock;
    static FOOTBALL: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"(?i)\b(?:pl|bl|bundesliga|konferenz|fu(?:ß|ss)ball|football|soccer|champions league|ucl|dfb-pokal|premier league)\b").unwrap()
    });
    FOOTBALL.is_match(title)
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
    fn refresh_keeps_longer_schedules_from_the_previous_guide() {
        let now = Utc::now().timestamp();
        let item = |title: &str, start: i64| Programme {
            title: title.into(),
            start,
            stop: start + 3600,
            searchable: String::new(),
        };
        let old = HashMap::from([
            (
                1,
                vec![item("Today", now), item("Saturday", now + 4 * 86400)],
            ),
            (2, vec![item("Gone", now - 7200)]),
        ]);
        let mut new = HashMap::from([(1, vec![item("Today", now), item("Tonight", now + 7200)])]);
        carry_over(&old, &mut new);
        let titles: Vec<_> = new[&1].iter().map(|p| p.title.as_str()).collect();
        assert_eq!(titles, ["Today", "Tonight", "Saturday"]);
        assert!(!new.contains_key(&2));
    }

    #[tokio::test]
    async fn guide_survives_restart_without_expired_programmes() {
        let id = -4242;
        let now = Utc::now().timestamp();
        let item = |title: &str, stop| Programme {
            title: title.into(),
            start: now - 60,
            stop,
            searchable: title.to_lowercase(),
        };
        let programmes = HashMap::from([(7, vec![item("Old", now - 1), item("Darts", now + 600)])]);
        save_disk(id, Some(3), &programmes);
        let mut guide = None;
        for _ in 0..50 {
            tokio::time::sleep(Duration::from_millis(20)).await;
            guide = load_disk(id);
            if guide.is_some() {
                break;
            }
        }
        let guide = guide.expect("guide saved");
        std::fs::remove_file(disk_path(id).unwrap()).unwrap();
        assert_eq!(guide.source_updated, Some(3));
        assert_eq!(guide.programmes[&7].len(), 1);
        assert_eq!(guide.programmes[&7][0].searchable, "darts");
    }

    #[test]
    fn darts_sessions_group_variants_and_retain_upcoming_broadcasts() -> Result<()> {
        let now = timestamp("20261218200000 +0000").unwrap();
        let data = br#"<tv>
          <programme channel="a" start="20261218190000 +0000" stop="20261218210000 +0000"><title>Darts-WM</title></programme>
          <programme channel="a" start="20261219130000 +0000" stop="20261219170000 +0000"><title>Sport</title><sub-title>PDC World Championship</sub-title></programme>
          <programme channel="a" start="20261218210000 +0000" stop="20261218220000 +0000"><title>Darts Highlights</title></programme>
          <programme channel="a" start="20261219110000 +0000" stop="20261219120000 +0000"><title>Gardening</title></programme>
          <programme channel="a" start="20261220110000 +0000" stop="20261220120000 +0000"><title>Football</title></programme>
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
