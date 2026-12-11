//! Recently played history: Pathfinder `recents` query on `spotify:list:recents:page`,
//! with fallback to `/recently-played/v3` + `fetchEntitiesForRecentlyPlayed`.
use crate::{
    collection_session::{self, CollectionSession},
    home, native_request, pathfinder,
};
use http::Method;
use librespot_core::{Error, Session};
use serde::Serialize;
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};

const RECENTS_LIST_URI: &str = "spotify:list:recents:page";
const DEFAULT_LIMIT: u32 = 100;
const FALLBACK_LIMIT: u32 = 50;

#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct RecentItem {
    pub uri: String,
    /// album | playlist | artist | track | show | episode | audiobook | collection | your-episodes
    pub kind: String,
    pub title: String,
    pub subtitle: String,
    pub image_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_uri: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub date_iso: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub activity: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub content_type: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub children: Vec<RecentItem>,
    pub explicit: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub duration_ms: Option<u64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RecentsPage {
    pub session: CollectionSession,
    pub total_count: usize,
    pub offset: usize,
    pub next_offset: Option<usize>,
    pub items: Vec<RecentItem>,
    pub source: &'static str,
}

pub async fn fetch(
    session: &Session,
    expected: Option<CollectionSession>,
    offset: u32,
    limit: u32,
) -> Result<RecentsPage, Error> {
    let expected = match expected {
        Some(expected) => {
            if collection_session::identity(session)? != expected {
                return Err(Error::unavailable(
                    "Recents belongs to a different playback login",
                ));
            }
            expected
        }
        None => collection_session::identity(session)?,
    };
    collection_session::ensure_current(&expected)?;
    let clamped_limit = if limit == 0 {
        DEFAULT_LIMIT
    } else {
        limit.min(DEFAULT_LIMIT)
    };

    match fetch_pathfinder(session, &expected, offset, clamped_limit).await {
        Ok(page) if offset > 0 || !page.items.is_empty() => Ok(page),
        Ok(empty_page) => match fetch_v3_fallback(session, &expected, offset, clamped_limit).await {
            Ok(fallback) if !fallback.items.is_empty() => Ok(fallback),
            _ => Ok(empty_page),
        },
        Err(err) => {
            log::warn!("recents: pathfinder query failed ({err}), falling back to recently-played/v3");
            fetch_v3_fallback(session, &expected, offset, clamped_limit).await
        }
    }
}

async fn fetch_pathfinder(
    session: &Session,
    expected: &CollectionSession,
    offset: u32,
    limit: u32,
) -> Result<RecentsPage, Error> {
    let data = pathfinder::query(
        session,
        expected,
        "recents",
        json!({
            "uris": [RECENTS_LIST_URI],
            "offset": offset,
            "limit": limit,
        }),
    )
    .await?;
    parse_recents_list(expected.clone(), &data)
}

async fn fetch_v3_fallback(
    session: &Session,
    expected: &CollectionSession,
    offset: u32,
    limit: u32,
) -> Result<RecentsPage, Error> {
    let clamped = limit.min(FALLBACK_LIMIT).max(1);
    let path = format!(
        "/recently-played/v3/user/{}/recently-played?format=json&offset={offset}&limit={clamped}&filter=default,collection-new-episodes",
        native_request::component(&expected.account_id),
    );
    let raw =
        native_request::request(session, expected, Method::GET, &path, "application/json", &[])
            .await?;
    let history: Value = serde_json::from_slice(&raw)?;
    let contexts = parse_v3_contexts(&history);
    let mut lookup: Vec<String> = contexts
        .iter()
        .filter(|(uri, _)| home::collection_kind(uri).is_none())
        .map(|(uri, _)| uri.clone())
        .collect();
    let mut seen_lookup = HashSet::new();
    lookup.retain(|u| seen_lookup.insert(u.clone()));

    let entities = if lookup.is_empty() {
        HashMap::new()
    } else {
        let data = pathfinder::query(
            session,
            expected,
            "fetchEntitiesForRecentlyPlayed",
            json!({ "uris": lookup }),
        )
        .await?;
        data.get("lookup")
            .and_then(Value::as_array)
            .map(|items| {
                items
                    .iter()
                    .filter_map(home::item)
                    .map(|item| (item.uri.clone(), item))
                    .collect()
            })
            .unwrap_or_default()
    };

    let items: Vec<RecentItem> = contexts
        .into_iter()
        .filter_map(|(uri, date_iso)| {
            if let Some(kind) = home::collection_kind(&uri) {
                let title = if kind == "your-episodes" {
                    "Your Episodes"
                } else {
                    "Liked Songs"
                };
                return Some(RecentItem {
                    uri,
                    kind: kind.to_owned(),
                    title: title.to_owned(),
                    subtitle: "Collection".to_owned(),
                    image_url: None,
                    parent_uri: None,
                    parent_title: None,
                    date_iso,
                    activity: Some("played".to_owned()),
                    content_type: Some(if kind == "your-episodes" {
                        "podcasts".to_owned()
                    } else {
                        "music".to_owned()
                    }),
                    children: Vec::new(),
                    explicit: false,
                    duration_ms: None,
                });
            }
            let item = entities.get(&uri)?;
            let kind = item.kind.to_owned();
            Some(RecentItem {
                uri: item.uri.clone(),
                kind: kind.clone(),
                title: item.title.clone(),
                subtitle: if item.subtitle.is_empty() {
                    kind_label(&kind).to_owned()
                } else {
                    item.subtitle.clone()
                },
                image_url: item.image_url.clone(),
                parent_uri: item.parent_uri.clone(),
                parent_title: None,
                date_iso,
                activity: Some("played".to_owned()),
                content_type: content_type_for_kind(&kind).map(str::to_owned),
                children: Vec::new(),
                explicit: false,
                duration_ms: None,
            })
        })
        .collect();

    let total_count = items.len();
    let next_offset = (total_count as u32 >= clamped).then(|| offset as usize + total_count);
    Ok(RecentsPage {
        session: expected.clone(),
        total_count,
        offset: offset as usize,
        next_offset,
        items,
        source: "history",
    })
}

fn parse_v3_contexts(history: &Value) -> Vec<(String, Option<String>)> {
    let mut seen = HashSet::new();
    history
        .get("playContexts")
        .and_then(Value::as_array)
        .map(|contexts| {
            contexts
                .iter()
                .filter_map(|c| {
                    let uri = home::normalize_uri(c.get("uri").and_then(Value::as_str)?);
                    if !seen.insert(uri.clone()) {
                        return None;
                    }
                    let date_iso = c
                        .get("lastPlayedTime")
                        .and_then(Value::as_i64)
                        .and_then(millis_to_iso_date);
                    Some((uri, date_iso))
                })
                .collect()
        })
        .unwrap_or_default()
}

fn parse_recents_list(session: CollectionSession, data: &Value) -> Result<RecentsPage, Error> {
    let list = data
        .pointer("/lists/0")
        .filter(|list| !list.is_null())
        .ok_or_else(|| Error::data_loss("recents response has no list"))?;
    let typename = list
        .get("__typename")
        .and_then(Value::as_str)
        .unwrap_or("");
    if !typename.is_empty() && typename != "List" {
        return Err(Error::data_loss("recents response did not return a List"));
    }

    let total_count = list
        .pointer("/items/totalCount")
        .and_then(Value::as_u64)
        .unwrap_or(0) as usize;
    let offset = list
        .pointer("/items/pagingInfo/offset")
        .and_then(Value::as_u64)
        .unwrap_or(0) as usize;
    let next_offset = list
        .pointer("/items/pagingInfo/nextOffset")
        .and_then(Value::as_u64)
        .map(|v| v as usize);

    let raw_items = list
        .pointer("/items/items")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);

    // Spotify groups track/episode sub-rows (`group_id_<id>`) under a preceding group header
    // whose `children_group_id` attribute matches `<id>`, within the same date bucket.
    struct PendingGroup {
        date_iso: Option<String>,
        children_group_id: Option<String>,
        item: RecentItem,
    }

    let mut groups: Vec<PendingGroup> = Vec::new();
    for entry in raw_items {
        let Some((mut parsed, group_id, children_group_id)) = parse_recents_entry(entry) else {
            continue;
        };
        if let Some(gid) = group_id.filter(|id| id != "0") {
            if let Some(parent) = groups.iter_mut().rev().find(|g| {
                g.date_iso == parsed.date_iso && g.children_group_id.as_deref() == Some(&gid)
            }) {
                parent.item.children.push(parsed);
                continue;
            }
        }
        if parsed.title.is_empty() && parsed.parent_title.is_none() {
            // Anonymous rollup headers get finalized once children are attached.
            groups.push(PendingGroup {
                date_iso: parsed.date_iso.clone(),
                children_group_id,
                item: parsed,
            });
        } else {
            if parsed.title.is_empty() {
                if let Some(parent_title) = &parsed.parent_title {
                    parsed.title = parent_title.clone();
                }
            }
            groups.push(PendingGroup {
                date_iso: parsed.date_iso.clone(),
                children_group_id,
                item: parsed,
            });
        }
    }

    let items: Vec<RecentItem> = groups
        .into_iter()
        .filter_map(|mut g| {
            if g.item.title.is_empty() {
                let first_child = g.item.children.first()?;
                g.item.title = first_child
                    .parent_title
                    .clone()
                    .unwrap_or_else(|| first_child.title.clone());
                if g.item.image_url.is_none() {
                    g.item.image_url = first_child.image_url.clone();
                }
            }
            if !g.item.children.is_empty() && g.item.subtitle.is_empty() {
                let count = g.item.children.len();
                g.item.subtitle = if count == 1 {
                    "1 item".to_owned()
                } else {
                    format!("{count} items")
                };
            }
            Some(g.item)
        })
        .collect();

    Ok(RecentsPage {
        session,
        total_count,
        offset,
        next_offset,
        items,
        source: "recents",
    })
}

fn parse_recents_entry(entry: &Value) -> Option<(RecentItem, Option<String>, Option<String>)> {
    let entity_wrap = entry.get("entity")?;
    let raw_uri = entity_wrap
        .get("_uri")
        .or_else(|| entry.pointer("/entity/data/uri"))
        .and_then(Value::as_str)?;
    let uri = home::normalize_uri(raw_uri);
    let data = entity_wrap.get("data").unwrap_or(entity_wrap);
    if matches!(
        data.get("__typename").and_then(Value::as_str),
        Some("NotFound" | "RestrictedContent" | "GenericError")
    ) {
        return None;
    }

    let identity = data.get("identityTrait").unwrap_or(&Value::Null);
    let entity_type = data
        .pointer("/entityTypeTrait/type")
        .and_then(Value::as_str)
        .unwrap_or("");
    let kind = resolve_kind(&uri, entity_type)?;

    let title = home::text_at(identity, &["/name"])
        .map(plain_text)
        .unwrap_or_default();
    let contributors = home::names(identity, "/contributors/items");
    let parent_uri = home::text_at(identity, &["/contentHierarchyParent/uri"])
        .map(home::normalize_uri);
    let parent_title = home::text_at(
        identity,
        &[
            "/contentHierarchyParent/identityTrait/name",
            "/contentHierarchyParent/name",
        ],
    )
    .map(plain_text);

    let attrs = entry
        .get("formatListAttributes")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);

    let mut group_id = None;
    let mut children_group_id = None;
    let mut activity = None;
    let mut content_type = None;
    for attr in attrs {
        let key = attr.get("key").and_then(Value::as_str).unwrap_or("");
        let val = attr.get("value").and_then(Value::as_str).unwrap_or("");
        if let Some(gid) = key.strip_prefix("group_id_") {
            group_id = Some(gid.to_owned());
        } else if key == "children_group_id" && !val.is_empty() {
            children_group_id = Some(val.to_owned());
        } else if let Some(act) = key.strip_prefix("recent_type_") {
            activity = Some(act.to_owned());
        } else if let Some(ct) = key.strip_prefix("content_type_") {
            content_type = Some(ct.to_owned());
        }
    }
    if content_type.is_none() {
        content_type = content_type_for_kind(&kind).map(str::to_owned);
    }

    let subtitle = match kind.as_str() {
        "track" | "album" | "audiobook" => {
            if contributors.is_empty() {
                kind_label(&kind).to_owned()
            } else {
                contributors
            }
        }
        "episode" => parent_title
            .clone()
            .filter(|s| !s.is_empty())
            .or_else(|| (!contributors.is_empty()).then_some(contributors))
            .unwrap_or_else(|| "Podcast Episode".to_owned()),
        "show" => {
            if contributors.is_empty() {
                "Podcast".to_owned()
            } else {
                contributors
            }
        }
        "artist" => "Artist".to_owned(),
        "collection" => String::new(),
        "your-episodes" => String::new(),
        _ => {
            if !contributors.is_empty() {
                contributors
            } else {
                kind_label(&kind).to_owned()
            }
        }
    };

    let explicit = data
        .pointer("/consumptionExperienceTrait/contentRatings")
        .and_then(Value::as_array)
        .map(|ratings| {
            ratings
                .iter()
                .filter_map(Value::as_str)
                .any(|r| r == "CONTENT_RATING_EXPLICIT" || r == "Explicit")
        })
        .unwrap_or(false);

    let duration_ms = data
        .pointer("/consumptionExperienceTrait/duration")
        .and_then(|d| {
            let secs = d.get("seconds").and_then(Value::as_u64).unwrap_or(0);
            let nanos = d.get("nanoSeconds").and_then(Value::as_u64).unwrap_or(0);
            let ms = secs.saturating_mul(1000).saturating_add(nanos / 1_000_000);
            (ms > 0).then_some(ms)
        });

    let date_iso = parse_added_at(entry.get("addedAt"));
    let image_url = home::image(data);

    let resolved_title = if title.is_empty() {
        match kind.as_str() {
            "collection" => "Liked Songs".to_owned(),
            "your-episodes" => "Your Episodes".to_owned(),
            _ => String::new(),
        }
    } else {
        title
    };

    Some((
        RecentItem {
            uri,
            kind,
            title: resolved_title,
            subtitle,
            image_url,
            parent_uri,
            parent_title,
            date_iso,
            activity,
            content_type,
            children: Vec::new(),
            explicit,
            duration_ms,
        },
        group_id,
        children_group_id,
    ))
}

fn resolve_kind(uri: &str, entity_type: &str) -> Option<String> {
    if let Some(collection) = home::collection_kind(uri) {
        return Some(collection.to_owned());
    }
    match entity_type {
        "EntityTypeTrack" => return Some("track".to_owned()),
        "EntityTypeAlbum" => return Some("album".to_owned()),
        "EntityTypeArtist" => return Some("artist".to_owned()),
        "EntityTypePlaylist" => return Some("playlist".to_owned()),
        "EntityTypePodcastShow" => return Some("show".to_owned()),
        "EntityTypePodcastEpisode" => return Some("episode".to_owned()),
        "EntityTypeAudiobook" => return Some("audiobook".to_owned()),
        _ => {}
    }
    let parts: Vec<&str> = uri.split(':').collect();
    match parts.as_slice() {
        ["spotify", kind @ ("album" | "playlist" | "artist" | "track" | "show" | "episode" | "audiobook"), _] => {
            Some((*kind).to_owned())
        }
        _ => None,
    }
}

fn kind_label(kind: &str) -> &'static str {
    match kind {
        "album" => "Album",
        "playlist" => "Playlist",
        "artist" => "Artist",
        "track" => "Song",
        "show" => "Podcast",
        "episode" => "Episode",
        "audiobook" => "Audiobook",
        "collection" | "your-episodes" => "Collection",
        _ => "",
    }
}

fn content_type_for_kind(kind: &str) -> Option<&'static str> {
    match kind {
        "show" | "episode" | "your-episodes" => Some("podcasts"),
        "audiobook" => Some("audiobooks"),
        "track" | "album" | "artist" | "playlist" | "collection" => Some("music"),
        _ => None,
    }
}

fn plain_text(raw: &str) -> String {
    raw.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .trim()
        .to_owned()
}

fn parse_added_at(value: Option<&Value>) -> Option<String> {
    let value = value?;
    let year = value.get("year")?.as_i64()?;
    let month = value.get("month")?.as_i64()?;
    let day = value.get("day")?.as_i64()?;
    if year < 1970 || !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }
    Some(format!("{year:04}-{month:02}-{day:02}"))
}

fn millis_to_iso_date(millis: i64) -> Option<String> {
    if millis <= 0 {
        return None;
    }
    let days = millis.div_euclid(86_400_000);
    // Howard Hinnant's civil_from_days algorithm (UTC calendar date).
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = y + if m <= 2 { 1 } else { 0 };
    Some(format!("{year:04}-{m:02}-{d:02}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session() -> CollectionSession {
        CollectionSession {
            account_id: "listener".into(),
            session_id: "login".into(),
        }
    }

    #[test]
    fn parses_recents_list_entries_dates_covers_and_groups() {
        let data = json!({
            "lists": [{
                "__typename": "List",
                "uri": "spotify:list:recents:page",
                "items": {
                    "totalCount": 3,
                    "pagingInfo": { "offset": 0, "limit": 100, "nextOffset": 3 },
                    "items": [
                        {
                            "addedAt": { "year": 2026, "month": 12, "day": 11 },
                            "formatListAttributes": [
                                { "key": "recent_type_played", "value": "" },
                                { "key": "content_type_music", "value": "" },
                                { "key": "children_group_id", "value": "grp-1" }
                            ],
                            "entity": {
                                "_uri": "spotify:user:alice:playlist:37i9dQZF1DXcBWIGoYBM5M",
                                "data": {
                                    "__typename": "Entity",
                                    "identityTrait": {
                                        "__typename": "IdentityTrait",
                                        "name": "Today's Top Hits",
                                        "contributors": { "items": [] }
                                    },
                                    "visualIdentityTrait": {
                                        "squareCoverImage": {
                                            "image": {
                                                "data": {
                                                    "__typename": "ImageV2",
                                                    "sources": [
                                                        { "url": "https://i.scdn.co/image/small", "maxWidth": 64, "maxHeight": 64 },
                                                        { "url": "https://i.scdn.co/image/mid", "maxWidth": 300, "maxHeight": 300 }
                                                    ]
                                                }
                                            }
                                        }
                                    },
                                    "entityTypeTrait": { "type": "EntityTypePlaylist" },
                                    "consumptionExperienceTrait": { "contentRatings": [] }
                                }
                            }
                        },
                        {
                            "addedAt": { "year": 2026, "month": 12, "day": 11 },
                            "formatListAttributes": [
                                { "key": "group_id_grp-1", "value": "" },
                                { "key": "recent_type_played", "value": "" },
                                { "key": "content_type_music", "value": "" }
                            ],
                            "entity": {
                                "_uri": "spotify:track:11dFghVXANMlKmJXsNCbNl",
                                "data": {
                                    "__typename": "Entity",
                                    "identityTrait": {
                                        "__typename": "IdentityTrait",
                                        "name": "Cut To The Feeling",
                                        "contributors": {
                                            "items": [{ "name": "Carly Rae Jepsen", "uri": "spotify:artist:6sFIWsNpZYqfjUpaCgueju" }]
                                        },
                                        "contentHierarchyParent": {
                                            "uri": "spotify:album:0tGPJ0bkWOUmH7MEOR77qc",
                                            "identityTrait": { "name": "Cut To The Feeling" }
                                        }
                                    },
                                    "entityTypeTrait": { "type": "EntityTypeTrack" },
                                    "consumptionExperienceTrait": {
                                        "duration": { "seconds": 207, "nanoSeconds": 959_000_000 },
                                        "contentRatings": ["CONTENT_RATING_EXPLICIT"]
                                    }
                                }
                            }
                        }
                    ]
                }
            }]
        });

        let parsed = parse_recents_list(session(), &data).unwrap();
        assert_eq!(parsed.source, "recents");
        assert_eq!(parsed.next_offset, Some(3));
        assert_eq!(parsed.items.len(), 1);
        let playlist = &parsed.items[0];
        assert_eq!(playlist.uri, "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M");
        assert_eq!(playlist.kind, "playlist");
        assert_eq!(playlist.date_iso.as_deref(), Some("2026-12-11"));
        assert_eq!(playlist.image_url.as_deref(), Some("https://i.scdn.co/image/mid"));
        assert_eq!(playlist.children.len(), 1);
        let child = &playlist.children[0];
        assert_eq!(child.title, "Cut To The Feeling");
        assert_eq!(child.subtitle, "Carly Rae Jepsen");
        assert!(child.explicit);
        assert_eq!(child.duration_ms, Some(207_959));
    }

    #[test]
    fn converts_unix_millis_to_iso_calendar_date() {
        assert_eq!(millis_to_iso_date(1_700_000_000_000).as_deref(), Some("2023-11-14"));
        assert_eq!(parse_v3_contexts(&json!({
            "playContexts": [
                { "uri": "spotify:user:bob:playlist:37i9dQZF1DXcBWIGoYBM5M", "lastPlayedTime": 1_700_000_000_000_i64 },
                { "uri": "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M", "lastPlayedTime": 1_700_000_000_000_i64 }
            ]
        })), vec![("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M".to_owned(), Some("2023-11-14".to_owned()))]);
    }
}
