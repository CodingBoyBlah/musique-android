//! Spotify's Search landing page and category pages (pathfinder `browseAll`, `browsePage`,
//! `browseSection`), with the same variables as the web player, authenticated by the playback login.
//!
//! The landing page is Spotify's own list of sections ("Start browsing", "Browse all"...) made of
//! category tiles. A category page (Pop, Made For You, Charts, Podcasts...) is a header and shelves of
//! playlists, albums, shows or more tiles; its shelves page in batches and each shelf has its own
//! "Show all" page (`browseSection`).
use crate::{
    collection_session::{self, CollectionSession},
    pathfinder,
    spotify::search::{SearchItem, entity, label, pick},
};
use librespot_core::{Error, Session};
use serde::Serialize;
use serde_json::{Value, json};

const INTEGRATION: &str = "INTEGRATION_WEB_PLAYER";

/// A category tile: a page Spotify opens from the landing page or another category.
#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct BrowseTile {
    pub uri: String,
    pub title: String,
    pub color: Option<String>,
    pub image_url: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowseSection {
    pub uri: String,
    pub title: String,
    pub subtitle: String,
    /// Spotify's section type, for example BrowseGridSectionData.
    pub kind: String,
    pub tiles: Vec<BrowseTile>,
    pub items: Vec<SearchItem>,
    pub total: u64,
    pub next_offset: Option<u64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowsePage {
    session: CollectionSession,
    uri: String,
    title: String,
    subtitle: String,
    color: Option<String>,
    image_url: Option<String>,
    sections: Vec<BrowseSection>,
    /// Offset of the next batch of shelves, if Spotify has more.
    next_offset: Option<u64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowseSectionPage {
    session: CollectionSession,
    section: BrowseSection,
}

fn bound(session: &Session, expected: &CollectionSession) -> Result<(), Error> {
    if &collection_session::identity(session)? != expected {
        return Err(Error::unavailable(
            "Browse belongs to a different playback login",
        ));
    }
    collection_session::ensure_current(expected)
}

/// `spotify:page:<id>` (and the `spotify:genre:<id>` spelling search uses for the same pages).
fn page_uri(uri: &str) -> Result<String, Error> {
    let id = uri
        .strip_prefix("spotify:page:")
        .or_else(|| uri.strip_prefix("spotify:genre:"))
        .filter(|id| !id.is_empty() && id.len() <= 64 && id.bytes().all(|b| b.is_ascii_alphanumeric()))
        .ok_or_else(|| Error::invalid_argument("Invalid browse page"))?;
    Ok(format!("spotify:page:{id}"))
}

fn section_uri(uri: &str) -> Result<&str, Error> {
    uri.strip_prefix("spotify:section:")
        .filter(|id| !id.is_empty() && id.len() <= 64 && id.bytes().all(|b| b.is_ascii_alphanumeric()))
        .map(|_| uri)
        .ok_or_else(|| Error::invalid_argument("Invalid browse section"))
}

/// The Search tab's landing page.
pub async fn browse_all(session: &Session, expected: &CollectionSession) -> Result<BrowsePage, Error> {
    bound(session, expected)?;
    let data = pathfinder::query(
        session,
        expected,
        "browseAll",
        json!({"pagePagination":{"offset":0,"limit":10},"sectionPagination":{"offset":0,"limit":99},
            "browseEndUserIntegration":INTEGRATION}),
    )
    .await?;
    collection_session::ensure_current(expected)?;
    let container = data
        .get("browseStart")
        .filter(|c| c.get("__typename").and_then(Value::as_str) == Some("BrowseSectionContainer"))
        .ok_or_else(|| Error::data_loss("browseAll response has no sections"))?;
    Ok(parse_page(expected.clone(), "spotify:app:search", container))
}

/// One category page; `offset` pages its shelves ten at a time like the web player.
pub async fn browse_page(
    session: &Session,
    expected: &CollectionSession,
    uri: &str,
    offset: u32,
) -> Result<BrowsePage, Error> {
    bound(session, expected)?;
    let uri = page_uri(uri)?;
    if offset > 1_000 {
        return Err(Error::invalid_argument("Invalid browse offset"));
    }
    let data = pathfinder::query(
        session,
        expected,
        "browsePage",
        json!({"pagePagination":{"offset":offset,"limit":10},"sectionPagination":{"offset":0,"limit":10},
            "uri":uri, "browseEndUserIntegration":INTEGRATION, "includeEpisodeContentRatingsV2":false}),
    )
    .await?;
    collection_session::ensure_current(expected)?;
    let container = data
        .get("browse")
        .filter(|c| c.get("__typename").and_then(Value::as_str) == Some("BrowseSectionContainer"))
        .ok_or_else(|| Error::unavailable("This category is not available"))?;
    Ok(parse_page(expected.clone(), &uri, container))
}

/// One shelf's "Show all" page, twenty items at a time.
pub async fn browse_section(
    session: &Session,
    expected: &CollectionSession,
    uri: &str,
    offset: u32,
) -> Result<BrowseSectionPage, Error> {
    bound(session, expected)?;
    let uri = section_uri(uri)?;
    if offset > 10_000 {
        return Err(Error::invalid_argument("Invalid browse offset"));
    }
    let data = pathfinder::query(
        session,
        expected,
        "browseSection",
        json!({"pagination":{"offset":offset,"limit":20}, "uri":uri,
            "browseEndUserIntegration":INTEGRATION, "includeEpisodeContentRatingsV2":false}),
    )
    .await?;
    collection_session::ensure_current(expected)?;
    let section = data
        .get("browseSection")
        .filter(|s| s.get("__typename").and_then(Value::as_str) == Some("BrowseSection"))
        .ok_or_else(|| Error::unavailable("This shelf is not available"))?;
    Ok(BrowseSectionPage {
        session: expected.clone(),
        section: parse_section(section, uri),
    })
}

fn parse_page(session: CollectionSession, uri: &str, container: &Value) -> BrowsePage {
    let header = container.get("header").unwrap_or(&Value::Null);
    let image_url = header
        .pointer("/backgroundImage/sources")
        .and_then(Value::as_array)
        .and_then(|sources| sources.iter().find_map(|s| s.get("url")?.as_str()))
        .filter(|url| url.starts_with("https://"))
        .map(str::to_owned);
    let sections = container
        .pointer("/sections/items")
        .and_then(Value::as_array)
        .map(|items| {
            items
                .iter()
                .filter_map(|section| {
                    let uri = section.get("uri").and_then(Value::as_str).unwrap_or("");
                    let parsed = parse_section(section, uri);
                    (!parsed.tiles.is_empty() || !parsed.items.is_empty()).then_some(parsed)
                })
                .collect()
        })
        .unwrap_or_default();
    BrowsePage {
        session,
        uri: uri.to_owned(),
        title: label(header.get("title")).unwrap_or_default(),
        subtitle: label(header.get("subtitle")).unwrap_or_default(),
        color: header
            .pointer("/color/hex")
            .and_then(Value::as_str)
            .map(str::to_owned),
        image_url,
        sections,
        next_offset: container
            .pointer("/sections/pagingInfo/nextOffset")
            .and_then(Value::as_u64)
            .filter(|next| *next > 0),
    }
}

fn parse_section(section: &Value, uri: &str) -> BrowseSection {
    let meta = section.get("data").unwrap_or(&Value::Null);
    let mut tiles = Vec::new();
    let mut items = Vec::new();
    for item in section
        .pointer("/sectionItems/items")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
    {
        if let Some(t) = tile(item) {
            if !tiles.iter().any(|existing: &BrowseTile| existing.uri == t.uri) {
                tiles.push(t);
            }
        } else if let Some(entity) = entity(item) {
            if !items.iter().any(|existing: &SearchItem| existing.uri == entity.uri) {
                items.push(entity);
            }
        }
    }
    BrowseSection {
        uri: uri.to_owned(),
        title: label(meta.get("title")).unwrap_or_default(),
        subtitle: label(meta.get("subtitle")).unwrap_or_default(),
        kind: meta
            .get("__typename")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_owned(),
        tiles,
        items,
        total: section
            .pointer("/sectionItems/totalCount")
            .and_then(Value::as_u64)
            .unwrap_or(0),
        next_offset: section
            .pointer("/sectionItems/pagingInfo/nextOffset")
            .and_then(Value::as_u64)
            .filter(|next| *next > 0),
    }
}

fn artwork(value: &Value, path: &str) -> Option<String> {
    let sources: Vec<_> = value
        .pointer(path)?
        .as_array()?
        .iter()
        .filter_map(|s| {
            let url = s.get("url")?.as_str()?;
            url.starts_with("https://").then(|| crate::spotify::search::ImageSource {
                url: url.to_owned(),
                width: s.get("width").and_then(Value::as_i64).unwrap_or(0),
            })
        })
        .collect();
    pick(&sources)
}

/// Category cards (`BrowseSectionContainer`) and client features that link to a page.
fn tile(item: &Value) -> Option<BrowseTile> {
    let data = item.pointer("/content/data")?;
    match data.get("__typename").and_then(Value::as_str)? {
        "BrowseSectionContainer" => {
            let card = data.pointer("/data/cardRepresentation")?;
            let uri = item.get("uri").and_then(Value::as_str)?;
            page_uri(uri).ok()?;
            Some(BrowseTile {
                uri: uri.to_owned(),
                title: label(card.get("title"))?,
                color: card
                    .pointer("/backgroundColor/hex")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                image_url: artwork(card, "/artwork/sources"),
            })
        }
        "BrowseClientFeature" => {
            // Only features that are themselves browse pages can be opened in the app.
            let uri = data.get("featureUri").and_then(Value::as_str)?;
            page_uri(uri).ok()?;
            Some(BrowseTile {
                uri: uri.to_owned(),
                title: label(data.get("title"))?,
                color: data
                    .pointer("/backgroundColor/hex")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
                image_url: artwork(data, "/artwork/sources")
                    .or_else(|| artwork(data, "/iconOverlay/sources")),
            })
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use librespot_core::SpotifyId;

    fn identity() -> CollectionSession {
        CollectionSession {
            account_id: "me".into(),
            session_id: "s".into(),
        }
    }

    #[test]
    fn landing_page_keeps_spotify_sections_and_category_tiles() {
        let card = |id: &str, title: &str| {
            json!({"uri":format!("spotify:page:{id}"),"content":{"__typename":"BrowseSectionContainerWrapper","data":{
                "__typename":"BrowseSectionContainer","data":{"cardRepresentation":{"title":{"transformedLabel":title},
                "backgroundColor":{"hex":"#DC148C"},"artwork":{"sources":[{"url":"https://i/pop","width":274}]}}}}}})
        };
        let feature = json!({"uri":"spotify:xlink:1","content":{"__typename":"BrowseXlinkResponseWrapper","data":{
            "__typename":"BrowseClientFeature","featureUri":"spotify:concerts","title":{"transformedLabel":"Live Events"}}}});
        let container = json!({"__typename":"BrowseSectionContainer","sections":{"items":[
            {"uri":"spotify:section:start","data":{"__typename":"BrowseGridSectionData","title":{"transformedLabel":"Start browsing"}},
             "sectionItems":{"items":[card("music","Music"),feature]}},
            {"uri":"spotify:section:all","data":{"__typename":"BrowseGridSectionData","title":{"transformedLabel":"Browse all"}},
             "sectionItems":{"items":[card("pop","Pop"),card("pop","Pop"),card("bad/../x","Bad")]}},
            {"uri":"spotify:section:empty","data":{"__typename":"BrowseGridSectionData"},"sectionItems":{"items":[]}}
        ]}});
        let page = parse_page(identity(), "spotify:app:search", &container);
        assert_eq!(page.sections.len(), 2);
        assert_eq!(page.sections[0].title, "Start browsing");
        assert_eq!(page.sections[0].tiles.len(), 1);
        assert_eq!(page.sections[1].tiles[0].color.as_deref(), Some("#DC148C"));
        assert_eq!(page.sections[1].tiles[0].image_url.as_deref(), Some("https://i/pop"));
        assert_eq!(page.sections[1].tiles.len(), 1);
    }

    #[test]
    fn category_pages_keep_header_shelves_and_paging() {
        let id = SpotifyId::from_raw(&[7; 16]).unwrap().to_base62();
        let container = json!({"__typename":"BrowseSectionContainer",
            "header":{"title":{"transformedLabel":"Pop"},"color":{"hex":"#148A08"},"backgroundImage":{"sources":[{"url":"https://i/h"}]}},
            "sections":{"pagingInfo":{"nextOffset":10},"items":[{"uri":"spotify:section:abc","data":{"__typename":"BrowseGridSectionData","title":{"transformedLabel":"Popular playlists"}},
                "sectionItems":{"totalCount":40,"pagingInfo":{"nextOffset":10},"items":[{"uri":format!("spotify:playlist:{id}"),
                "content":{"__typename":"PlaylistResponseWrapper","data":{"__typename":"Playlist","uri":format!("spotify:playlist:{id}"),"name":"Today's Pop","description":"<a>Hits</a>"}}}]}}]}});
        let page = parse_page(identity(), "spotify:page:pop", &container);
        assert_eq!(page.title, "Pop");
        assert_eq!(page.color.as_deref(), Some("#148A08"));
        assert_eq!(page.image_url.as_deref(), Some("https://i/h"));
        assert_eq!(page.next_offset, Some(10));
        let shelf = &page.sections[0];
        assert_eq!(shelf.items[0].title, "Today's Pop");
        assert_eq!(shelf.next_offset, Some(10));
        assert_eq!(shelf.total, 40);
    }

    #[test]
    fn only_real_pages_and_sections_are_requested() {
        assert_eq!(page_uri("spotify:genre:0JQ5DAqbMKFEC4WFtoNRpw").unwrap(), "spotify:page:0JQ5DAqbMKFEC4WFtoNRpw");
        assert!(page_uri("spotify:page:").is_err());
        assert!(page_uri("spotify:page:a/b").is_err());
        assert!(page_uri("spotify:playlist:x").is_err());
        assert!(section_uri("spotify:section:0JQ5DAnM3wGh0gz1MXnu3B").is_ok());
        assert!(section_uri("spotify:section:a:b").is_err());
    }
}
