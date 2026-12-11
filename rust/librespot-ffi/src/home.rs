//! Spotify's own home feed (pathfinder `home`), in Spotify's order, authenticated by the playback login.
//!
//! Every shelf Spotify returns is kept with its real title, subtitle and covers: the shortcuts grid,
//! Made For You, daylist, Jump back in, Recently played, podcasts when a chip asks for them, and so on.
//! Nothing is deduplicated, reordered or mixed with local picks. The only shelf the web player fills
//! itself, "Recently played", is filled the same way (recently-played history + entity lookup).
use crate::{
    collection_session::{self, CollectionSession},
    native_request, pathfinder,
};
use http::Method;
use librespot_core::{Error, Session};
use serde::Serialize;
use serde_json::{Value, json};

const SECTION_ITEMS: usize = 20;

#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct HomeItem {
    pub uri: String,
    /// album | playlist | artist | track | show | episode | audiobook | collection | your-episodes
    pub kind: &'static str,
    pub title: String,
    pub subtitle: String,
    pub image_url: Option<String>,
    /// Episodes: the show they belong to.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_uri: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HomeSection {
    id: String,
    title: String,
    subtitle: String,
    /// Spotify's section type, for example HomeGenericSectionData.
    kind: String,
    /// "More like <artist>" style shelves carry the artist they are built from.
    header: Option<HomeItem>,
    items: Vec<HomeItem>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HomeChip {
    id: String,
    label: String,
    sub_chips: Vec<HomeChip>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HomeFeed {
    session: CollectionSession,
    facet: String,
    greeting: String,
    chips: Vec<HomeChip>,
    shortcuts: Vec<HomeItem>,
    sections: Vec<HomeSection>,
    warnings: Vec<&'static str>,
}

fn home_variables(zone: &str, facet: &str) -> Value {
    // Same variables as the current web player (see its HomeQueryDataProvider).
    json!({"includeHomeChapterVideoCards":false, "homeEndUserIntegration":"INTEGRATION_WEB_PLAYER",
        "timeZone":zone, "sp_t":"", "facet":facet, "sectionItemsLimit":SECTION_ITEMS,
        "includeEpisodeContentRatingsV2":false})
}

fn valid_facet(facet: &str) -> bool {
    facet.len() <= 64
        && facet
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-' || b == b'_')
}

pub async fn fetch(
    session: &Session,
    expected: &CollectionSession,
    zone: &str,
    facet: &str,
) -> Result<HomeFeed, Error> {
    if &collection_session::identity(session)? != expected {
        return Err(Error::unavailable(
            "Home belongs to a different playback login",
        ));
    }
    collection_session::ensure_current(expected)?;
    if zone.is_empty() || zone.len() > 100 || zone.chars().any(char::is_control) {
        return Err(Error::invalid_argument("Invalid home time zone"));
    }
    if !valid_facet(facet) {
        return Err(Error::invalid_argument("Invalid home filter"));
    }
    let mut facet = facet.to_owned();
    let data = match pathfinder::query(session, expected, "home", home_variables(zone, &facet)).await
    {
        Ok(data) => data,
        // The web player drops an unknown facet and shows the full home instead.
        Err(error) if !facet.is_empty() => {
            warn!("Home filter {facet} failed ({error}); loading the full home");
            facet.clear();
            pathfinder::query(session, expected, "home", home_variables(zone, "")).await?
        }
        Err(error) => return Err(error),
    };
    collection_session::ensure_current(expected)?;
    let mut feed = parse(expected.clone(), facet, &data)?;
    if feed.sections.iter().any(|s| s.is_recently_played()) {
        match recently_played(session, expected).await {
            Ok(items) => {
                for section in feed.sections.iter_mut().filter(|s| s.is_recently_played()) {
                    if section.items.is_empty() {
                        section.items = items.clone();
                    }
                }
            }
            Err(error) => {
                warn!("Cannot load recently played for home: {error}");
                feed.warnings.push("recentlyPlayed");
            }
        }
        feed.sections.retain(|s| !s.items.is_empty());
    }
    collection_session::ensure_current(expected)?;
    info!(
        "Home facet={:?}: {} shortcuts, sections [{}]",
        feed.facet,
        feed.shortcuts.len(),
        feed.sections
            .iter()
            .map(|s| format!("{}:{}({})", s.kind, s.title, s.items.len()))
            .collect::<Vec<_>>()
            .join(", ")
    );
    Ok(feed)
}

/// One shelf's "Show all" page (pathfinder `homeSection`), paged the way the web player pages it.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HomeSectionPage {
    session: CollectionSession,
    section: HomeSection,
    next_offset: Option<u64>,
}

const SECTION_PAGE: usize = 30;

fn section_variables(zone: &str, uri: &str, offset: u32) -> Value {
    json!({"includeHomeChapterVideoCards":false, "uri":uri, "homeEndUserIntegration":"INTEGRATION_WEB_PLAYER",
        "timeZone":zone, "sp_t":"", "sectionItemsOffset":offset, "sectionItemsLimit":SECTION_PAGE,
        "includeEpisodeContentRatingsV2":false})
}

fn valid_section_uri(uri: &str) -> bool {
    uri.strip_prefix("spotify:section:").is_some_and(|id| {
        !id.is_empty() && id.len() <= 64 && id.bytes().all(|b| b.is_ascii_alphanumeric())
    })
}

pub async fn fetch_section(
    session: &Session,
    expected: &CollectionSession,
    zone: &str,
    uri: &str,
    offset: u32,
) -> Result<HomeSectionPage, Error> {
    if &collection_session::identity(session)? != expected {
        return Err(Error::unavailable(
            "Home belongs to a different playback login",
        ));
    }
    collection_session::ensure_current(expected)?;
    if zone.is_empty() || zone.len() > 100 || zone.chars().any(char::is_control) {
        return Err(Error::invalid_argument("Invalid home time zone"));
    }
    if !valid_section_uri(uri) || offset > 10_000 {
        return Err(Error::invalid_argument("Invalid home section"));
    }
    let data = pathfinder::query(
        session,
        expected,
        "homeSection",
        section_variables(zone, uri, offset),
    )
    .await?;
    collection_session::ensure_current(expected)?;
    parse_section_page(expected.clone(), uri, &data)
}

fn parse_section_page(
    session: CollectionSession,
    uri: &str,
    data: &Value,
) -> Result<HomeSectionPage, Error> {
    let section = data
        .pointer("/homeSections/sections/0")
        .filter(|section| !section.is_null())
        .ok_or_else(|| Error::data_loss("home section response has no section"))?;
    let meta = section.get("data").unwrap_or(&Value::Null);
    Ok(HomeSectionPage {
        session,
        section: HomeSection {
            id: uri.to_owned(),
            title: label(meta.get("title")).unwrap_or_default(),
            subtitle: label(meta.get("subtitle")).unwrap_or_default(),
            kind: meta
                .get("__typename")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_owned(),
            header: meta
                .get("headerEntity")
                .and_then(item)
                .or_else(|| meta.get("header").and_then(item)),
            items: section
                .pointer("/sectionItems/items")
                .and_then(Value::as_array)
                .map(|items| items.iter().filter_map(item).collect())
                .unwrap_or_default(),
        },
        next_offset: section
            .pointer("/sectionItems/pagingInfo/nextOffset")
            .and_then(Value::as_u64)
            .filter(|next| *next > 0),
    })
}

impl HomeSection {
    fn is_recently_played(&self) -> bool {
        self.kind.contains("RecentlyPlayed")
    }
}

/// The web player's own source for its "Recently played" shelf.
async fn recently_played(
    session: &Session,
    expected: &CollectionSession,
) -> Result<Vec<HomeItem>, Error> {
    let path = format!(
        "/recently-played/v3/user/{}/recently-played?format=json&offset=0&limit=50&filter=default,collection-new-episodes",
        native_request::component(&expected.account_id)
    );
    let raw =
        native_request::request(session, expected, Method::GET, &path, "application/json", &[])
            .await?;
    let history: Value = serde_json::from_slice(&raw)?;
    let uris = history_uris(&history);
    let mut lookup: Vec<String> = uris
        .iter()
        .filter(|uri| collection_kind(uri).is_none())
        .take(SECTION_ITEMS)
        .cloned()
        .collect();
    lookup.dedup();
    let entities = if lookup.is_empty() {
        Vec::new()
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
            .map(|items| items.iter().filter_map(item).collect::<Vec<_>>())
            .unwrap_or_default()
    };
    Ok(order_history(&uris, entities))
}

fn history_uris(history: &Value) -> Vec<String> {
    let mut seen = std::collections::HashSet::new();
    history
        .get("playContexts")
        .and_then(Value::as_array)
        .map(|contexts| {
            contexts
                .iter()
                .filter_map(|c| c.get("uri").and_then(Value::as_str))
                .map(normalize_uri)
                .filter(|uri| seen.insert(uri.clone()))
                .collect()
        })
        .unwrap_or_default()
}

fn order_history(uris: &[String], entities: Vec<HomeItem>) -> Vec<HomeItem> {
    uris.iter()
        .filter_map(|uri| {
            if let Some(kind) = collection_kind(uri) {
                return Some(collection_item(uri, kind, None, None));
            }
            entities.iter().find(|e| &e.uri == uri).cloned()
        })
        .take(SECTION_ITEMS)
        .collect()
}

fn parse(session: CollectionSession, facet: String, data: &Value) -> Result<HomeFeed, Error> {
    let home = data
        .get("home")
        .filter(|home| !home.is_null())
        .ok_or_else(|| Error::data_loss("home response has no home"))?;
    let sections = home
        .pointer("/sectionContainer/sections/items")
        .and_then(Value::as_array)
        .ok_or_else(|| Error::data_loss("home response has no sections"))?;
    let mut feed = HomeFeed {
        session,
        facet,
        greeting: label(home.get("greeting")).unwrap_or_default(),
        chips: home
            .get("homeChips")
            .and_then(Value::as_array)
            .map(|chips| chips.iter().filter_map(chip).collect())
            .unwrap_or_default(),
        shortcuts: Vec::new(),
        sections: Vec::new(),
        warnings: Vec::new(),
    };
    for (index, section) in sections.iter().enumerate() {
        let kind = section
            .pointer("/data/__typename")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_owned();
        // Sponsored slots (filled from a separate ad server) and onboarding/promo/survey banners,
        // which the web player also never renders as shelves.
        if ["Ads", "Onboarding", "Promotion", "FeatureActivation", "ContentEvaluation", "Banner"]
            .iter()
            .any(|skip| kind.contains(skip))
        {
            continue;
        }
        let items: Vec<HomeItem> = section
            .pointer("/sectionItems/items")
            .and_then(Value::as_array)
            .map(|items| items.iter().filter_map(item).collect())
            .unwrap_or_default();
        // The first shelf is the shortcuts grid even when a release forgets to type it.
        if kind == "HomeShortsSectionData" || (feed.shortcuts.is_empty() && index == 0 && kind.contains("Short")) {
            feed.shortcuts.extend(items);
            continue;
        }
        let data = section.get("data").unwrap_or(&Value::Null);
        let title = label(data.get("title")).unwrap_or_default();
        let recent = kind.contains("RecentlyPlayed");
        if title.is_empty() && !recent {
            continue;
        }
        if items.is_empty() && !recent {
            continue;
        }
        feed.sections.push(HomeSection {
            id: section
                .get("uri")
                .and_then(Value::as_str)
                .map(str::to_owned)
                .unwrap_or_else(|| format!("home-{index}")),
            title: if title.is_empty() {
                "Recently played".to_owned()
            } else {
                title
            },
            subtitle: label(data.get("subtitle")).unwrap_or_default(),
            kind,
            header: data
                .get("headerEntity")
                .and_then(item)
                .or_else(|| data.get("header").and_then(item)),
            items,
        });
    }
    Ok(feed)
}

fn chip(value: &Value) -> Option<HomeChip> {
    let id = value.get("id")?.as_str()?.trim();
    let label = label(value.get("label"))?;
    // The web player hides the seasonal Wrapped chip; it opens a story, not a home filter.
    if id.is_empty() || id == "wrapped-chip" || !valid_facet(id) {
        return None;
    }
    Some(HomeChip {
        id: id.to_owned(),
        label,
        sub_chips: value
            .get("subChips")
            .and_then(Value::as_array)
            .map(|chips| chips.iter().filter_map(chip).collect())
            .unwrap_or_default(),
    })
}

/// Spotify text fields are `{transformedLabel}` / `{text}` objects or plain strings.
fn label(value: Option<&Value>) -> Option<String> {
    let value = value?;
    let text = value.as_str().or_else(|| {
        ["transformedLabel", "text", "originalLabel", "translatedBaseText"]
            .iter()
            .find_map(|key| value.get(key).and_then(Value::as_str))
    })?;
    let text = plain(text);
    (!text.is_empty()).then_some(text)
}

/// Strip the HTML links Spotify puts in playlist descriptions and decode its entities.
fn plain(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut in_tag = false;
    for c in text.chars() {
        match c {
            '<' => in_tag = true,
            '>' if in_tag => in_tag = false,
            _ if !in_tag => out.push(c),
            _ => {}
        }
    }
    out.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&#x2F;", "/")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace('\n', " ")
        .trim()
        .to_owned()
}

/// `spotify:user:<name>:playlist:<id>` is the old spelling of `spotify:playlist:<id>`.
pub(crate) fn normalize_uri(uri: &str) -> String {
    let parts: Vec<&str> = uri.split(':').collect();
    if parts.len() == 5 && parts[0] == "spotify" && parts[1] == "user" && parts[3] == "playlist" {
        return format!("spotify:playlist:{}", parts[4]);
    }
    uri.to_owned()
}

pub(crate) fn collection_kind(uri: &str) -> Option<&'static str> {
    let parts: Vec<&str> = uri.split(':').collect();
    let collection = match parts.as_slice() {
        ["spotify", "user", _, "collection", rest @ ..] => Some(rest),
        ["spotify", "collection", rest @ ..] => Some(rest),
        _ => None,
    }?;
    match collection {
        [] | ["tracks"] => Some("collection"),
        ["your-episodes"] => Some("your-episodes"),
        _ => None,
    }
}

fn collection_item(
    uri: &str,
    kind: &'static str,
    title: Option<String>,
    image_url: Option<String>,
) -> HomeItem {
    let fallback = if kind == "your-episodes" {
        "Your Episodes"
    } else {
        "Liked Songs"
    };
    HomeItem {
        uri: uri.to_owned(),
        kind,
        title: title.unwrap_or_else(|| fallback.to_owned()),
        subtitle: String::new(),
        image_url,
        parent_uri: None,
    }
}

pub(crate) fn text_at<'a>(value: &'a Value, paths: &[&str]) -> Option<&'a str> {
    paths
        .iter()
        .filter_map(|path| value.pointer(path).and_then(Value::as_str))
        .map(str::trim)
        .find(|text| !text.is_empty())
}

pub(crate) fn names(value: &Value, path: &str) -> String {
    value
        .pointer(path)
        .and_then(Value::as_array)
        .map(|items| {
            items
                .iter()
                .filter_map(|a| text_at(a, &["/profile/name", "/name", "/data/name"]))
                .collect::<Vec<_>>()
                .join(", ")
        })
        .unwrap_or_default()
}

/// A tile-sized image (about 300 px) from the usual artwork spots.
pub(crate) fn image(entity: &Value) -> Option<String> {
    [
        "/images/items/0/sources",
        "/coverArt/sources",
        "/visuals/avatarImage/sources",
        "/albumOfTrack/coverArt/sources",
        "/podcastV2/data/coverArt/sources",
        "/visualIdentityTrait/squareCoverImage/image/data/sources",
        "/image/sources",
        "/avatar/sources",
    ]
    .iter()
    .find_map(|path| {
        let sources = entity.pointer(path)?.as_array()?;
        sources
            .iter()
            .filter_map(|source| {
                let url = source.get("url")?.as_str()?;
                url.starts_with("https://").then(|| {
                    let width = source
                        .get("width")
                        .or_else(|| source.get("maxWidth"))
                        .and_then(Value::as_i64)
                        .unwrap_or(0);
                    (url, width)
                })
            })
            .min_by_key(|(_, width)| if *width == 0 { 10_000 } else { (width - 300).abs() })
            .map(|(url, _)| url.to_owned())
    })
    .or_else(|| {
        entity
            .pointer("/visualIdentityTrait/squareCoverImage/originalInstances")?
            .as_array()?
            .iter()
            .filter_map(|instance| instance.pointer("/flatFile/cdnUrl")?.as_str())
            .find(|url| url.starts_with("https://"))
            .map(str::to_owned)
    })
}

pub(crate) fn item(wrapper: &Value) -> Option<HomeItem> {
    // Section items wrap the entity as content.data; lookups and header entities as data.
    let entity = wrapper
        .pointer("/content/data")
        .or_else(|| wrapper.get("data").filter(|d| d.is_object()))
        .unwrap_or(wrapper);
    let typename = entity.get("__typename").and_then(Value::as_str).unwrap_or("");
    if matches!(typename, "NotFound" | "RestrictedContent" | "GenericError") {
        return None;
    }
    let raw_uri = entity
        .get("uri")
        .or_else(|| wrapper.get("uri"))
        .or_else(|| wrapper.get("_uri"))?
        .as_str()?;
    let uri = normalize_uri(raw_uri);
    let image_url = image(entity);
    let title = text_at(entity, &["/name", "/profile/name", "/identityTrait/name"]).map(plain);
    if let Some(kind) = collection_kind(&uri) {
        return Some(collection_item(&uri, kind, title, image_url));
    }
    let parts: Vec<&str> = uri.split(':').collect();
    let (kind, id) = match parts.as_slice() {
        ["spotify", kind, id] => (*kind, *id),
        _ => return None,
    };
    if id.len() != 22 || !id.bytes().all(|b| b.is_ascii_alphanumeric()) {
        return None;
    }
    let kind: &'static str = match kind {
        "album" => "album",
        "playlist" => "playlist",
        "artist" => "artist",
        "track" => "track",
        "show" => "show",
        "episode" => "episode",
        "audiobook" => "audiobook",
        _ => return None,
    };
    if entity.pointer("/playability/playable").and_then(Value::as_bool) == Some(false)
        || entity.get("isPlayable").and_then(Value::as_bool) == Some(false)
    {
        return None;
    }
    let title = title.filter(|t| !t.is_empty())?;
    let subtitle = match kind {
        "playlist" => text_at(entity, &["/description"])
            .map(plain)
            .filter(|d| !d.is_empty())
            .or_else(|| {
                text_at(entity, &["/ownerV2/data/name", "/owner/name"]).map(|o| format!("By {o}"))
            })
            .unwrap_or_default(),
        "album" | "track" => names(entity, "/artists/items"),
        "artist" => "Artist".to_owned(),
        "show" => text_at(entity, &["/publisher/name", "/publisher"])
            .unwrap_or("")
            .to_owned(),
        "episode" => text_at(entity, &["/podcastV2/data/name"])
            .unwrap_or("")
            .to_owned(),
        "audiobook" => {
            let authors = names(entity, "/authors");
            if authors.is_empty() {
                names(entity, "/authorsV2/items")
            } else {
                authors
            }
        }
        _ => String::new(),
    };
    let subtitle = if subtitle.is_empty() {
        names(entity, "/identityTrait/contributors/items")
    } else {
        subtitle
    };
    let parent_uri = (kind == "episode")
        .then(|| text_at(entity, &["/podcastV2/data/uri"]).map(str::to_owned))
        .flatten();
    Some(HomeItem {
        uri,
        kind,
        title,
        subtitle,
        image_url,
        parent_uri,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    const ID: &str = "4cOdK2wGLETKBW3PvgPWqT";
    fn identity() -> CollectionSession {
        CollectionSession {
            account_id: "listener".into(),
            session_id: "login".into(),
        }
    }
    fn card(kind: &str, typename: &str, name: &str) -> Value {
        json!({"uri":format!("spotify:{kind}:{ID}"),
            "content":{"data":{"__typename":typename,"uri":format!("spotify:{kind}:{ID}"),"name":name,
                "coverArt":{"sources":[{"url":"https://i.scdn.co/image/big","width":640},{"url":"https://i.scdn.co/image/mid","width":300}]}}}})
    }
    fn shelf(kind: &str, title: &str, items: Vec<Value>) -> Value {
        json!({"uri":format!("spotify:section:{title}"),"data":{"__typename":kind,"title":{"transformedLabel":title}},"sectionItems":{"items":items}})
    }

    #[test]
    fn keeps_every_shelf_in_spotify_order_without_deduplicating() {
        let album = card("album", "Album", "Album");
        let liked = json!({"uri":"spotify:user:listener:collection","content":{"data":{"__typename":"PseudoPlaylist","name":"Liked Songs"}}});
        let data = json!({"home":{"greeting":{"transformedLabel":"Good evening"},
            "homeChips":[{"id":"music-chip","label":{"transformedLabel":"Music"},"subChips":[{"id":"music-following-chip","label":{"transformedLabel":"Following"},"subChips":[]}]},
                {"id":"podcasts-chip","label":{"transformedLabel":"Podcasts"},"subChips":[]}],
            "sectionContainer":{"sections":{"items":[
            shelf("HomeShortsSectionData", "", vec![liked, album.clone()]),
            shelf("HomeGenericSectionData", "Made For You", vec![card("playlist", "Playlist", "Daily Mix 1"), album.clone()]),
            shelf("HomeNativeAdsSectionData", "Sponsored", vec![album.clone()]),
            shelf("HomeGenericSectionData", "Jump back in", vec![album.clone()]),
            shelf("HomeGenericSectionData", "Popular podcasts", vec![card("show", "Podcast", "Show")]),
            shelf("HomeRecentlyPlayedSectionData", "Recently played", vec![]),
        ]}}}});
        let feed = parse(identity(), String::new(), &data).unwrap();
        assert_eq!(feed.greeting, "Good evening");
        assert_eq!(feed.chips.len(), 2);
        assert_eq!(feed.chips[0].sub_chips[0].id, "music-following-chip");
        assert_eq!(feed.shortcuts[0].kind, "collection");
        assert_eq!(feed.shortcuts[0].title, "Liked Songs");
        let titles: Vec<_> = feed.sections.iter().map(|s| s.title.as_str()).collect();
        assert_eq!(titles, ["Made For You", "Jump back in", "Popular podcasts", "Recently played"]);
        assert_eq!(feed.sections[1].items[0].uri, format!("spotify:album:{ID}"));
        assert_eq!(feed.sections[2].items[0].kind, "show");
        assert_eq!(feed.sections[0].items[0].image_url.as_deref(), Some("https://i.scdn.co/image/mid"));
        let wire = serde_json::to_value(&feed).unwrap();
        assert_eq!(wire["session"]["accountId"], "listener");
        assert_eq!(wire["sections"][0]["items"][0]["imageUrl"], "https://i.scdn.co/image/mid");
    }

    #[test]
    fn reads_playlist_descriptions_episodes_and_old_playlist_uris() {
        let mut daylist = card("playlist", "Playlist", "daylist • chill monday");
        daylist["content"]["data"]["description"] = json!("<a href=\"x\">Tame Impala</a>, MGMT &amp; more");
        assert_eq!(item(&daylist).unwrap().subtitle, "Tame Impala, MGMT & more");
        let mut episode = card("episode", "Episode", "Ep 1");
        episode["content"]["data"]["podcastV2"] = json!({"data":{"uri":format!("spotify:show:{ID}"),"name":"The Show"}});
        let episode = item(&episode).unwrap();
        assert_eq!(episode.subtitle, "The Show");
        assert_eq!(episode.parent_uri.unwrap(), format!("spotify:show:{ID}"));
        assert_eq!(normalize_uri(&format!("spotify:user:me:playlist:{ID}")), format!("spotify:playlist:{ID}"));
        assert_eq!(collection_kind("spotify:user:me:collection:your-episodes"), Some("your-episodes"));
        assert_eq!(collection_kind("spotify:collection:tracks"), Some("collection"));
    }

    #[test]
    fn lookup_wrappers_and_history_keep_play_order() {
        let lookup = json!({"__typename":"AlbumResponseWrapper","_uri":format!("spotify:album:{ID}"),
            "data":{"__typename":"Album","uri":format!("spotify:album:{ID}"),"name":"A","artists":{"items":[{"profile":{"name":"Band"}}]}}});
        let album = item(&lookup).unwrap();
        assert_eq!(album.subtitle, "Band");
        let history = json!({"playContexts":[{"uri":"spotify:user:me:collection"},{"uri":format!("spotify:album:{ID}")},{"uri":format!("spotify:album:{ID}")}]});
        let uris = history_uris(&history);
        assert_eq!(uris.len(), 2);
        let ordered = order_history(&uris, vec![album]);
        assert_eq!(ordered[0].kind, "collection");
        assert_eq!(ordered[1].title, "A");
    }

    #[test]
    fn malformed_and_unavailable_entities_are_not_displayed() {
        assert!(item(&card("album", "Album", "")).is_none());
        let mut unavailable = card("track", "Track", "Not playable");
        unavailable["content"]["data"]["playability"] = json!({"playable":false});
        assert!(item(&unavailable).is_none());
        assert!(item(&json!({"uri":"spotify:album:bad","content":{"data":{"__typename":"Album","name":"Bad"}}})).is_none());
        assert!(item(&json!({"content":{"data":{"__typename":"NotFound","uri":format!("spotify:album:{ID}")}}})).is_none());
        assert!(parse(identity(), String::new(), &json!({})).is_err());
        assert!(valid_facet("podcasts-chip") && valid_facet("") && !valid_facet("a&b"));
        assert_eq!(home_variables("Europe/Prague", "music-chip")["facet"], "music-chip");
    }

    #[test]
    fn section_pages_keep_title_items_and_next_offset() {
        let data = json!({"homeSections":{"__typename":"HomeSectionCollection","sections":[{"__typename":"HomeSection",
            "data":{"__typename":"HomeGenericSectionData","title":{"transformedLabel":"Your top mixes"}},
            "sectionItems":{"items":[card("playlist", "Playlist", "Chill Mix")],"pagingInfo":{"nextOffset":30}}}]}});
        let page = parse_section_page(identity(), "spotify:section:abc", &data).unwrap();
        assert_eq!(page.section.title, "Your top mixes");
        assert_eq!(page.section.items.len(), 1);
        assert_eq!(page.next_offset, Some(30));
        assert!(valid_section_uri("spotify:section:0JQ5DAnM3wGh0gz1MXnu3K"));
        assert!(!valid_section_uri("spotify:section:a/b") && !valid_section_uri("spotify:album:x"));
        assert_eq!(section_variables("UTC", "spotify:section:abc", 30)["sectionItemsOffset"], 30);
    }

    #[tokio::test]
    async fn home_never_falls_back_to_oauth_without_playback_authentication() {
        let session = Session::new(Default::default(), None);
        assert!(fetch(&session, &identity(), "UTC", "").await.is_err());
    }
}
