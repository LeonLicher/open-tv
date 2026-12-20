use crate::{media_type, types::Channel};
use regex::Regex;
use serde::Serialize;
use std::{collections::HashMap, sync::LazyLock};

// Only strip complete trailing tokens. Country prefixes, channel numbers,
// language tags, time shifts and names like "Sport+" are part of the identity.
static SUFFIX: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(?ix)
        (?:\s+|\s*[-_|/]\s*|\s*[\[(]\s*)
        (2160p?|4k|uhd|1440p?|qhd|1080[pi]?|fhd\+{0,2}|fh\+\+|spielzeit|full\s*hd|hd\+\+|hd\+|720p?|hd|
         576[pi]?|480p?|sd|hevc|avc|[hx]\.?26[45]|(?:24|25|30|50|60)\s*fps)
        \s*[\])]?$",
    )
    .unwrap()
});

pub(crate) fn split_name(name: &str) -> (&str, u8) {
    let mut base = name.trim();
    let mut quality = 0;
    while let Some(caps) = SUFFIX.captures(base) {
        let next = base[..caps.get(0).unwrap().start()].trim_end();
        if next.is_empty() {
            break;
        }
        let score = match caps[1].to_ascii_uppercase().as_str() {
            "2160P" | "2160" | "4K" | "UHD" => 80,
            "1440P" | "1440" | "QHD" => 70,
            "FHD++" | "FH++" => 66,
            "FHD+" => 63,
            "1080" | "1080P" | "1080I" | "FHD" => 60,
            tag if tag.starts_with("FULL") => 60,
            "HD++" => 50,
            "HD+" => 40,
            "HD" | "720" | "720P" => 30,
            "SD" | "576" | "576P" | "576I" | "480" | "480P" => 10,
            _ => 0, // A codec or frame rate alone doesn't specify resolution.
        };
        quality = quality.max(score);
        base = next;
    }
    (base, if quality == 0 { 20 } else { quality })
}

#[derive(Serialize)]
pub struct Hit {
    #[serde(flatten)]
    pub channel: Channel,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub base_name: Option<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub alternatives: Vec<Channel>,
}

impl From<Channel> for Hit {
    fn from(channel: Channel) -> Self {
        Self {
            channel,
            base_name: None,
            alternatives: vec![],
        }
    }
}

// Sports cards only offer channels the user can actually select.
pub(crate) fn sports_channels(
    sql: &rusqlite::Connection,
    id: i64,
    ids: &[u64],
) -> anyhow::Result<Vec<Channel>> {
    let mut stmt = sql.prepare(
        "SELECT * FROM channels WHERE source_id = ? AND media_type = ? AND hidden = 0
             AND url IS NOT NULL AND stream_id IN (SELECT value FROM json_each(?)) ORDER BY id",
    )?;
    let ids = serde_json::to_string(&ids)?;
    let rows = stmt.query_map(
        rusqlite::params![id, media_type::LIVESTREAM, ids],
        crate::sql::row_to_channel,
    )?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

pub(crate) fn rank_sports(mut channels: Vec<Channel>) -> Hit {
    channels.sort_by_cached_key(|c| {
        std::cmp::Reverse((
            c.name.to_ascii_uppercase().starts_with("DE:"),
            split_name(&c.name).1,
            c.favorite,
            c.tv_archive.unwrap_or(false),
        ))
    });
    let mut hit = Hit::from(channels.remove(0));
    hit.alternatives = channels;
    hit
}

// Keep provider/sort order by the first occurrence, even if the best stream
// appears on a much later raw page. Only hold full records for this page.
pub fn page(
    rows: &mut rusqlite::Rows<'_>,
    offset: usize,
    limit: usize,
) -> rusqlite::Result<Vec<Hit>> {
    let mut groups: HashMap<_, usize> = HashMap::new();
    let mut hits: Vec<Hit> = Vec::new();
    let mut position = 0;
    let mut has_live = false;
    while let Some(row) = rows.next()? {
        if row.get::<_, u8>("media_type")? != media_type::LIVESTREAM {
            if position >= offset && hits.len() < limit {
                hits.push(crate::sql::row_to_channel(row)?.into());
            }
            position += 1;
            if hits.len() == limit && !has_live {
                break;
            }
            continue;
        }
        let name: String = row.get("name")?;
        let (base, _) = split_name(&name);
        let key = (row.get::<_, i64>("source_id")?, base.to_lowercase());
        if let Some(&first) = groups.get(&key) {
            if first >= offset {
                let hit = &mut hits[first - offset];
                hit.base_name
                    .get_or_insert_with(|| split_name(&hit.channel.name).0.to_owned());
                hit.alternatives.push(crate::sql::row_to_channel(row)?);
            }
        } else if hits.len() < limit {
            groups.insert(key, position);
            if position >= offset {
                has_live = true;
                hits.push(crate::sql::row_to_channel(row)?.into());
            }
            position += 1;
        }
    }
    for hit in &mut hits {
        if hit.alternatives.is_empty() {
            continue;
        }
        let mut streams = std::mem::take(&mut hit.alternatives);
        streams.insert(0, hit.channel.clone());
        streams.sort_by_cached_key(|ch| {
            std::cmp::Reverse((
                split_name(&ch.name).1,
                ch.favorite,
                ch.tv_archive.unwrap_or(false),
            ))
        });
        hit.channel = streams.remove(0);
        hit.alternatives = streams;
    }
    Ok(hits)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rusqlite::{Connection, params};

    #[test]
    fn suffixes_are_conservative_and_rank_resolution() {
        assert_eq!(
            split_name("DE: DAZN 1 [FHD] (HEVC) 50fps"),
            ("DE: DAZN 1", 60)
        );
        assert_eq!(split_name("DE: Sky 2 FHD+ (SPIELZEIT)"), ("DE: Sky 2", 63));
        assert_eq!(split_name("Sport+ HD"), ("Sport+", 30));
        for name in [
            "Sport+1",
            "DAZN 2 DE",
            "News UHD West",
            "NewsHD",
            "HD",
            "HD+ 1",
        ] {
            assert_eq!(split_name(name).0, name);
        }
        let scores = ["SD", "HEVC", "HD", "HD+", "HD++", "FHD", "QHD", "4K"]
            .map(|s| split_name(&format!("Sport {s}")).1);
        assert!(scores.windows(2).all(|s| s[0] < s[1]));
    }

    #[test]
    fn groups_across_pages_without_mixing_channels_sources_or_movies() -> anyhow::Result<()> {
        let db = Connection::open_in_memory()?;
        db.execute_batch(
            "CREATE TABLE channels(id INTEGER PRIMARY KEY, name TEXT, source_id INTEGER,
            media_type INTEGER, favorite INTEGER DEFAULT 0, group_id, image, url, episode_num,
            stream_id, tv_archive, season_id, hidden INTEGER DEFAULT 0)",
        )?;
        for suffix in ["HEVC", "SD", "HD", "HD+", "HD++", "FHD", "QHD"] {
            for number in [1, 2] {
                db.execute(
                    "INSERT INTO channels(name, source_id, media_type) VALUES (?,1,0)",
                    params![format!("DE: DAZN {number} {suffix}")],
                )?;
            }
        }
        db.execute_batch(
            "INSERT INTO channels(name, source_id, media_type) VALUES
            ('DE: DAZN 1 HD',2,0), ('AT: DAZN 1 HD',1,0), ('DE: DAZN 1 FHD',1,1),
            ('DE: DAZN 1 HD',1,1)",
        )?;
        let mut stmt = db.prepare("SELECT * FROM channels ORDER BY id")?;
        let hits = page(&mut stmt.query([])?, 0, 2)?;
        assert_eq!(hits.len(), 2);
        for (i, hit) in hits.iter().enumerate() {
            assert_eq!(hit.channel.name, format!("DE: DAZN {} QHD", i + 1));
            assert_eq!(hit.alternatives.len(), 6);
            assert!(hit.alternatives[0].name.ends_with(" FHD"));
        }
        let rest = page(&mut stmt.query([])?, 2, 36)?;
        assert_eq!(rest.len(), 4);
        assert_eq!(rest[0].channel.source_id, Some(2));
        assert!(rest.iter().all(|h| h.alternatives.is_empty()));
        Ok(())
    }
}
