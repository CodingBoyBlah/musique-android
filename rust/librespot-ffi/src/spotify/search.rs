//! Spotify's per-category Pathfinder search, using playback authentication.
use crate::{collection_session, pathfinder};
use librespot_core::{Error, Session, SpotifyId, SpotifyUri};
use serde::Serialize;
use serde_json::{Value, json};
use std::collections::HashSet;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum SearchType {
    Track,
    Artist,
    Album,
    Playlist,
    Show,
    Episode,
    Audiobook,
}

impl SearchType {
    fn parse(value: &str) -> Result<Self, Error> {
        match value {
            "track" => Ok(Self::Track),
            "artist" => Ok(Self::Artist),
            "album" => Ok(Self::Album),
            "playlist" => Ok(Self::Playlist),
            "show" => Ok(Self::Show),
            "episode" => Ok(Self::Episode),
            "audiobook" => Ok(Self::Audiobook),
            _ => Err(Error::invalid_argument(format!(
                "unsupported search type: {value}"
            ))),
        }
    }

    fn operation(self) -> &'static str {
        match self {
            Self::Track => "searchTracks",
            Self::Artist => "searchArtists",
            Self::Album => "searchAlbums",
            Self::Playlist => "searchPlaylists",
            Self::Show => "searchPodcasts",
            Self::Episode => "searchEpisodes",
            Self::Audiobook => "searchAudiobooks",
        }
    }

    fn section(self) -> &'static str {
        match self {
            Self::Track => "tracksV2",
            Self::Artist => "artists",
            Self::Album => "albumsV2",
            Self::Playlist => "playlists",
            Self::Show => "podcasts",
            Self::Episode => "episodes",
            Self::Audiobook => "audiobooks",
        }
    }

    fn matches(self, data: &Value, uri: &str) -> bool {
        if uri.split(':').count() != 3 {
            return false;
        }
        match (
            self,
            data.get("__typename").and_then(Value::as_str),
            SpotifyUri::from_uri(uri),
        ) {
            (Self::Track, Some("Track"), Ok(SpotifyUri::Track { .. }))
            | (Self::Artist, Some("Artist"), Ok(SpotifyUri::Artist { .. }))
            | (Self::Album, Some("Album"), Ok(SpotifyUri::Album { .. }))
            | (Self::Playlist, Some("Playlist"), Ok(SpotifyUri::Playlist { .. }))
            | (Self::Show, Some("Podcast"), Ok(SpotifyUri::Show { .. }))
            | (Self::Episode, Some("Episode"), Ok(SpotifyUri::Episode { .. }))
            | (Self::Audiobook, Some("Audiobook"), Ok(SpotifyUri::Show { .. })) => true,
            (Self::Audiobook, Some("Audiobook"), _) => uri
                .strip_prefix("spotify:audiobook:")
                .is_some_and(|id| SpotifyId::from_base62(id).is_ok()),
            _ => false,
        }
    }
}

struct SearchRequest<'a> {
    term: &'a str,
    types: Vec<SearchType>,
    limit: i32,
    offset: i32,
}

impl<'a> SearchRequest<'a> {
    fn new(
        query: &'a str,
        types: &str,
        limit: Option<i32>,
        offset: Option<i32>,
    ) -> Result<Self, Error> {
        let mut seen = HashSet::new();
        let types = types
            .split(',')
            .map(|kind| SearchType::parse(kind.trim()))
            .collect::<Result<Vec<_>, _>>()?
            .into_iter()
            .filter(|kind| seen.insert(*kind))
            .collect();
        let limit = limit.unwrap_or(20);
        let offset = offset.unwrap_or(0);
        if !(1..=50).contains(&limit) || offset < 0 {
            return Err(Error::invalid_argument(
                "search limit must be 1..50 and offset must be non-negative",
            ));
        }
        Ok(Self {
            term: query.trim(),
            types,
            limit,
            offset,
        })
    }

    fn variables(&self) -> Value {
        json!({
            "searchTerm": self.term, "offset": self.offset, "limit": self.limit,
            "numberOfTopResults": self.limit,
            "includeAudiobooks": self.types.contains(&SearchType::Audiobook),
            "includePreReleases": false, "includeAlbumPreReleases": false,
            "includeAuthors": false, "includeEpisodeContentRatingsV2": false,
        })
    }
}

pub async fn search(
    session: &Session,
    query: &str,
    types: &str,
    limit: Option<i32>,
    offset: Option<i32>,
) -> Result<Vec<String>, Error> {
    let request = SearchRequest::new(query, types, limit, offset)?;
    if request.term.is_empty() {
        return Ok(Vec::new());
    }
    let expected = collection_session::identity(session)?;
    let mut uris = Vec::new();
    for &kind in &request.types {
        let data =
            pathfinder::query(session, &expected, kind.operation(), request.variables()).await?;
        uris.extend(decode(&data, kind)?);
    }
    collection_session::ensure_current(&expected)?;
    Ok(uris)
}

fn decode(data: &Value, kind: SearchType) -> Result<Vec<String>, Error> {
    let items = data
        .get("searchV2")
        .and_then(|search| search.get(kind.section()))
        .and_then(|section| section.get("items"))
        .and_then(Value::as_array)
        .ok_or_else(|| {
            Error::data_loss(format!("{} response has no result items", kind.operation()))
        })?;
    let mut seen = HashSet::new();
    Ok(items
        .iter()
        .filter_map(|hit| {
            // Track results wrap the entity in `item`; the other categories wrap it directly in `data`.
            let entity = hit.get("item").unwrap_or(hit).get("data")?;
            let uri = entity.get("uri")?.as_str()?;
            (kind.matches(entity, uri) && seen.insert(uri)).then(|| uri.to_owned())
        })
        .collect())
}


// ---------------------------------------------------------------------------------------------
// Rich search: the web player's own `searchDesktop` (Top result, every category, "Featuring"
// playlists and the chip order) plus one typed operation per filter chip for paging. Every
// entity carries what a row needs (title, subtitle, artwork, artists...) so the app never has to
// look each result up again.
// ---------------------------------------------------------------------------------------------

#[derive(Clone, Debug, Default, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct EntityRef {
    pub uri: String,
    pub name: String,
}

#[derive(Clone, Debug, Default, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ImageSource {
    pub url: String,
    pub width: i64,
}

/// One search hit or browse card.
#[derive(Clone, Debug, Default, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SearchItem {
    pub uri: String,
    /// track | artist | album | playlist | show | episode | audiobook | user | genre
    pub kind: &'static str,
    pub title: String,
    pub subtitle: String,
    pub image_url: Option<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub images: Vec<ImageSource>,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub explicit: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub duration_ms: Option<u64>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub artists: Vec<EntityRef>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub album: Option<EntityRef>,
    /// Episodes: their show. Playlists: their owner.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent: Option<EntityRef>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub year: Option<i64>,
    /// Albums: ALBUM | SINGLE | EP | COMPILATION.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub album_type: Option<String>,
    /// Genres and browse tiles: their background colour (#rrggbb).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub color: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub release_date: Option<String>,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub verified: bool,
}

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchSection {
    pub items: Vec<SearchItem>,
    pub total: u64,
    pub next_offset: Option<u64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchResults {
    session: crate::collection_session::CollectionSession,
    query: String,
    /// Spotify's ranked Top results, the first being the big Top result card.
    top: Vec<SearchItem>,
    /// "Featuring <artist>" playlists Spotify attaches to an artist query.
    featuring_artist: String,
    featuring: Vec<SearchItem>,
    /// The filter chips in Spotify's order (TRACKS, ARTISTS, PLAYLISTS...), only the ones with hits.
    chips: Vec<String>,
    tracks: SearchSection,
    artists: SearchSection,
    albums: SearchSection,
    playlists: SearchSection,
    podcasts: SearchSection,
    episodes: SearchSection,
    audiobooks: SearchSection,
    users: SearchSection,
    genres: SearchSection,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchPage {
    session: crate::collection_session::CollectionSession,
    query: String,
    category: String,
    section: SearchSection,
}

/// Filter chip -> (operation, searchV2 field).
fn category(name: &str) -> Option<(&'static str, &'static str)> {
    Some(match name {
        "tracks" => ("searchTracks", "tracksV2"),
        "artists" => ("searchArtists", "artists"),
        "albums" => ("searchAlbums", "albumsV2"),
        "playlists" => ("searchPlaylists", "playlists"),
        "podcasts" => ("searchPodcasts", "podcasts"),
        "episodes" => ("searchEpisodes", "episodes"),
        "audiobooks" => ("searchAudiobooks", "audiobooks"),
        "users" => ("searchUsers", "users"),
        "genres" => ("searchGenres", "genres"),
        _ => return None,
    })
}

fn rich_variables(term: &str, offset: u32, limit: u32, top: u32) -> Value {
    // Same variables the web player sends for one filter (see its getSearchCategoryResults).
    json!({
        "searchTerm": term, "offset": offset, "limit": limit, "numberOfTopResults": top,
        "includeAudiobooks": true, "includeArtistHasConcertsField": false,
        "includePreReleases": false, "includeAlbumPreReleases": false, "includeAuthors": false,
        "includeEpisodeContentRatingsV2": false,
    })
}

fn desktop_variables(term: &str) -> Value {
    // The web player's searchDesktop call (see its getSearchResults): 10 per category, 5 top hits.
    let mut variables = rich_variables(term, 0, 10, 5);
    variables["isPrefix"] = Value::Null;
    variables["sectionFilters"] = json!(["GENERIC"]);
    variables
}

fn valid_term(query: &str) -> Result<&str, Error> {
    let term = query.trim();
    if term.is_empty() || term.chars().count() > 200 || term.chars().any(char::is_control) {
        return Err(Error::invalid_argument("Invalid search query"));
    }
    Ok(term)
}

fn bound(
    session: &Session,
    expected: &crate::collection_session::CollectionSession,
) -> Result<(), Error> {
    if &collection_session::identity(session)? != expected {
        return Err(Error::unavailable(
            "Search belongs to a different playback login",
        ));
    }
    collection_session::ensure_current(expected)
}

pub async fn search_all(
    session: &Session,
    expected: &crate::collection_session::CollectionSession,
    query: &str,
) -> Result<SearchResults, Error> {
    bound(session, expected)?;
    let term = valid_term(query)?;
    let mut results = match pathfinder::query(
        session,
        expected,
        "searchDesktop",
        desktop_variables(term),
    )
    .await
    {
        Ok(data) => parse_results(expected.clone(), term, &data)?,
        Err(error) => {
            // Never leave search empty because one operation moved: fall back to the typed ones.
            warn!("searchDesktop failed ({error}); using the per-category searches");
            let mut results = parse_results(expected.clone(), term, &json!({"searchV2":{}}))?;
            for name in ["tracks", "artists", "albums", "playlists", "podcasts", "episodes"] {
                match search_section(session, expected, term, name, 0, 10).await {
                    Ok(section) => *results.section_mut(name) = section,
                    Err(error) => warn!("search {name} failed: {error}"),
                }
            }
            results.top = results.artists.items.iter().take(1).cloned().collect();
            results
        }
    };
    if results.chips.is_empty() {
        results.chips = ["TRACKS", "ARTISTS", "PLAYLISTS", "ALBUMS", "PODCASTS", "USERS", "GENRES"]
            .iter()
            .map(|chip| chip.to_string())
            .collect();
    }
    collection_session::ensure_current(expected)?;
    Ok(results)
}

pub async fn search_category(
    session: &Session,
    expected: &crate::collection_session::CollectionSession,
    query: &str,
    name: &str,
    offset: u32,
    limit: u32,
) -> Result<SearchPage, Error> {
    bound(session, expected)?;
    let term = valid_term(query)?;
    if !(1..=50).contains(&limit) || offset > 10_000 {
        return Err(Error::invalid_argument("Invalid search page"));
    }
    let section = search_section(session, expected, term, name, offset, limit).await?;
    collection_session::ensure_current(expected)?;
    Ok(SearchPage {
        session: expected.clone(),
        query: term.to_owned(),
        category: name.to_owned(),
        section,
    })
}

async fn search_section(
    session: &Session,
    expected: &crate::collection_session::CollectionSession,
    term: &str,
    name: &str,
    offset: u32,
    limit: u32,
) -> Result<SearchSection, Error> {
    let (operation, field) =
        category(name).ok_or_else(|| Error::invalid_argument("Unknown search filter"))?;
    let data = pathfinder::query(
        session,
        expected,
        operation,
        rich_variables(term, offset, limit, limit.min(20)),
    )
    .await?;
    let section = data
        .pointer(&format!("/searchV2/{field}"))
        .filter(|value| !value.is_null())
        .ok_or_else(|| Error::data_loss(format!("{operation} response has no results")))?;
    Ok(parse_section(section, offset as u64))
}

impl SearchResults {
    fn section_mut(&mut self, name: &str) -> &mut SearchSection {
        match name {
            "tracks" => &mut self.tracks,
            "artists" => &mut self.artists,
            "albums" => &mut self.albums,
            "playlists" => &mut self.playlists,
            "podcasts" => &mut self.podcasts,
            "episodes" => &mut self.episodes,
            "audiobooks" => &mut self.audiobooks,
            "users" => &mut self.users,
            _ => &mut self.genres,
        }
    }
}

fn parse_results(
    session: crate::collection_session::CollectionSession,
    term: &str,
    data: &Value,
) -> Result<SearchResults, Error> {
    let search = data
        .get("searchV2")
        .filter(|value| value.is_object())
        .ok_or_else(|| Error::data_loss("search response has no results"))?;
    let section = |field: &str| {
        search
            .get(field)
            .filter(|value| !value.is_null())
            .map(|value| parse_section(value, 0))
            .unwrap_or_default()
    };
    let top_results = search.get("topResultsV2").unwrap_or(&Value::Null);
    let mut seen = HashSet::new();
    let top: Vec<SearchItem> = top_results
        .get("itemsV2")
        .and_then(Value::as_array)
        .map(|items| {
            items
                .iter()
                .filter_map(entity)
                .filter(|item| seen.insert(item.uri.clone()))
                .collect()
        })
        .unwrap_or_default();
    let featuring: Vec<SearchItem> = top_results
        .get("featured")
        .and_then(Value::as_array)
        .map(|items| items.iter().filter_map(entity).collect())
        .unwrap_or_default();
    // Spotify names the featured artist after the first top hit (the web player does the same).
    let featuring_artist = if featuring.is_empty() {
        String::new()
    } else {
        top.iter()
            .find(|item| item.kind == "artist")
            .map(|item| item.title.clone())
            .unwrap_or_default()
    };
    let mut results = SearchResults {
        session,
        query: term.to_owned(),
        top,
        featuring_artist,
        featuring,
        chips: Vec::new(),
        tracks: section("tracksV2"),
        artists: section("artists"),
        albums: section("albumsV2"),
        playlists: section("playlists"),
        podcasts: section("podcasts"),
        episodes: section("episodes"),
        audiobooks: section("audiobooks"),
        users: section("users"),
        genres: section("genres"),
    };
    results.chips = search
        .pointer("/chipOrder/items")
        .and_then(Value::as_array)
        .map(|chips| {
            chips
                .iter()
                .filter_map(|chip| chip.get("typeName").and_then(Value::as_str))
                .filter(|chip| {
                    let section = match *chip {
                        "TRACKS" => &results.tracks,
                        "ARTISTS" => &results.artists,
                        "ALBUMS" => &results.albums,
                        "PLAYLISTS" => &results.playlists,
                        "PODCASTS" => &results.podcasts,
                        "EPISODES" => &results.episodes,
                        "AUDIOBOOKS" => &results.audiobooks,
                        "USERS" => &results.users,
                        "GENRES" => &results.genres,
                        _ => return false,
                    };
                    !section.items.is_empty()
                })
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default();
    Ok(results)
}

fn parse_section(section: &Value, offset: u64) -> SearchSection {
    let raw = section
        .get("items")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut seen = HashSet::new();
    let items: Vec<SearchItem> = raw
        .iter()
        .filter_map(entity)
        .filter(|item| seen.insert(item.uri.clone()))
        .collect();
    let total = section
        .get("totalCount")
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let next_offset = section
        .pointer("/pagingInfo/nextOffset")
        .and_then(Value::as_u64)
        .or_else(|| {
            let end = offset + raw.len() as u64;
            (!raw.is_empty() && end < total).then_some(end)
        })
        .filter(|next| *next > offset && !raw.is_empty());
    SearchSection {
        items,
        total,
        next_offset,
    }
}

fn text<'a>(value: &'a Value, paths: &[&str]) -> Option<&'a str> {
    paths
        .iter()
        .filter_map(|path| value.pointer(path).and_then(Value::as_str))
        .map(str::trim)
        .find(|text| !text.is_empty())
}

/// Spotify text fields are `{transformedLabel}` objects or plain strings.
pub(crate) fn label(value: Option<&Value>) -> Option<String> {
    let value = value?;
    let text = value.as_str().or_else(|| {
        ["transformedLabel", "text", "originalLabel"]
            .iter()
            .find_map(|key| value.get(key).and_then(Value::as_str))
    })?;
    let text = plain(text);
    (!text.is_empty()).then_some(text)
}

/// Strip the HTML links Spotify puts in descriptions and decode its entities.
pub(crate) fn plain(text: &str) -> String {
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

fn sources(entity: &Value, paths: &[&str]) -> Vec<ImageSource> {
    paths
        .iter()
        .find_map(|path| {
            let list = entity.pointer(path)?.as_array()?;
            let found: Vec<ImageSource> = list
                .iter()
                .filter_map(|source| {
                    let url = source.get("url")?.as_str()?;
                    url.starts_with("https://").then(|| ImageSource {
                        url: url.to_owned(),
                        width: source.get("width").and_then(Value::as_i64).unwrap_or(0),
                    })
                })
                .collect();
            (!found.is_empty()).then_some(found)
        })
        .unwrap_or_default()
}

/// The source closest to 300 px wide (tile and row size).
pub(crate) fn pick(sources: &[ImageSource]) -> Option<String> {
    sources
        .iter()
        .min_by_key(|s| if s.width == 0 { 10_000 } else { (s.width - 300).abs() })
        .map(|s| s.url.clone())
}

const IMAGE_PATHS: &[&str] = &[
    "/coverArt/sources",
    "/albumOfTrack/coverArt/sources",
    "/images/items/0/sources",
    "/visuals/avatarImage/sources",
    "/avatar/sources",
    "/image/sources",
    "/podcastV2/data/coverArt/sources",
];

fn refs(value: &Value, path: &str) -> Vec<EntityRef> {
    value
        .pointer(path)
        .and_then(Value::as_array)
        .map(|items| {
            items
                .iter()
                .filter_map(|a| {
                    let name = text(a, &["/profile/name", "/name", "/data/name"])?;
                    Some(EntityRef {
                        uri: text(a, &["/uri", "/data/uri"]).unwrap_or("").to_owned(),
                        name: name.to_owned(),
                    })
                })
                .collect()
        })
        .unwrap_or_default()
}

fn joined(refs: &[EntityRef]) -> String {
    refs.iter()
        .map(|r| r.name.as_str())
        .collect::<Vec<_>>()
        .join(", ")
}

fn valid_id(id: &str) -> bool {
    id.len() == 22 && id.bytes().all(|b| b.is_ascii_alphanumeric())
}

/// `spotify:user:<name>:playlist:<id>` is the old spelling of `spotify:playlist:<id>`.
fn normalize_uri(uri: &str) -> String {
    let parts: Vec<&str> = uri.split(':').collect();
    if parts.len() == 5 && parts[0] == "spotify" && parts[1] == "user" && parts[3] == "playlist" {
        return format!("spotify:playlist:{}", parts[4]);
    }
    uri.to_owned()
}

/// Any search hit, top result, featured playlist or browse card, in any of Spotify's wrappers.
pub(crate) fn entity(wrapper: &Value) -> Option<SearchItem> {
    let entity = wrapper
        .pointer("/item/data")
        .or_else(|| wrapper.pointer("/content/data"))
        .or_else(|| wrapper.get("data").filter(|d| d.is_object()))
        .unwrap_or(wrapper);
    let typename = entity.get("__typename").and_then(Value::as_str)?;
    let kind: &'static str = match typename {
        "Track" => "track",
        "Artist" => "artist",
        "Album" => "album",
        "Playlist" => "playlist",
        "Podcast" => "show",
        "Episode" => "episode",
        "Audiobook" => "audiobook",
        "User" => "user",
        "Genre" => "genre",
        _ => return None,
    };
    let raw_uri = entity
        .get("uri")
        .or_else(|| wrapper.get("uri"))
        .and_then(Value::as_str)?;
    // Search sometimes gives a genre as its bare page id (the web player adds the prefix too).
    let uri = if kind == "genre" && !raw_uri.starts_with("spotify:") {
        format!("spotify:page:{raw_uri}")
    } else {
        normalize_uri(raw_uri)
    };
    let parts: Vec<&str> = uri.split(':').collect();
    let valid = match (kind, parts.as_slice()) {
        ("user", ["spotify", "user", name]) => !name.is_empty(),
        ("genre", ["spotify", "page" | "genre", id]) => {
            !id.is_empty() && id.bytes().all(|b| b.is_ascii_alphanumeric())
        }
        ("audiobook", ["spotify", "audiobook" | "show", id]) => valid_id(id),
        ("show", ["spotify", "show", id]) => valid_id(id),
        (_, ["spotify", prefix, id]) => *prefix == kind && valid_id(id),
        _ => false,
    };
    if !valid {
        return None;
    }
    if entity.pointer("/playability/playable").and_then(Value::as_bool) == Some(false) {
        return None;
    }
    let title = match kind {
        "artist" => text(entity, &["/profile/name", "/name"]),
        "user" => text(entity, &["/displayName", "/name", "/username"]),
        _ => text(entity, &["/name"]),
    }
    .map(plain)
    .filter(|t| !t.is_empty())?;
    let images = sources(entity, IMAGE_PATHS);
    let mut item = SearchItem {
        uri,
        kind,
        title,
        image_url: pick(&images),
        explicit: entity.pointer("/contentRating/label").and_then(Value::as_str)
            == Some("EXPLICIT"),
        duration_ms: entity
            .pointer("/duration/totalMilliseconds")
            .and_then(Value::as_u64),
        ..Default::default()
    };
    match kind {
        "track" => {
            item.artists = refs(entity, "/artists/items");
            item.subtitle = joined(&item.artists);
            item.album = entity.get("albumOfTrack").and_then(|album| {
                Some(EntityRef {
                    uri: text(album, &["/uri"])?.to_owned(),
                    name: text(album, &["/name"]).unwrap_or("").to_owned(),
                })
            });
            item.images = images;
        }
        "album" => {
            item.artists = refs(entity, "/artists/items");
            item.subtitle = joined(&item.artists);
            item.year = entity.pointer("/date/year").and_then(Value::as_i64);
            item.album_type = text(entity, &["/type"]).map(str::to_owned);
            item.images = images;
        }
        "artist" => {
            item.verified = entity.pointer("/profile/verified").and_then(Value::as_bool)
                == Some(true);
        }
        "playlist" => {
            item.parent = entity.pointer("/ownerV2/data").and_then(|owner| {
                Some(EntityRef {
                    uri: text(owner, &["/uri"]).unwrap_or("").to_owned(),
                    name: text(owner, &["/name", "/displayName", "/username"])?.to_owned(),
                })
            });
            item.subtitle = item
                .parent
                .as_ref()
                .map(|owner| owner.name.clone())
                .unwrap_or_default();
        }
        "show" => {
            item.subtitle = text(entity, &["/publisher/name", "/publisher"])
                .unwrap_or("")
                .to_owned();
        }
        "episode" => {
            item.parent = entity.pointer("/podcastV2/data").and_then(|show| {
                Some(EntityRef {
                    uri: text(show, &["/uri"])?.to_owned(),
                    name: text(show, &["/name"]).unwrap_or("").to_owned(),
                })
            });
            item.subtitle = item
                .parent
                .as_ref()
                .map(|show| show.name.clone())
                .unwrap_or_default();
            item.release_date = text(entity, &["/releaseDate/isoString"]).map(str::to_owned);
        }
        "audiobook" => {
            item.artists = refs(entity, "/authors");
            item.subtitle = joined(&item.artists);
        }
        "user" => {
            item.subtitle = text(entity, &["/username"]).unwrap_or("").to_owned();
        }
        "genre" => {
            item.color = text(
                entity,
                &[
                    "/image/extractedColors/colorDark/hex",
                    "/image/extractedColors/colorRaw/hex",
                ],
            )
            .map(str::to_owned);
        }
        _ => {}
    }
    Some(item)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn uri(kind: &str, n: u8) -> String {
        format!(
            "spotify:{kind}:{}",
            SpotifyId::from_raw(&[n; 16]).unwrap().to_base62()
        )
    }

    #[test]
    fn requests_use_typed_queries_trim_terms_and_preserve_offset_and_limit() {
        let request = SearchRequest::new(
            "  sigur rós & 日本語  ",
            "track, artist,track,show",
            Some(37),
            Some(20),
        )
        .unwrap();
        assert_eq!(
            request.types,
            [SearchType::Track, SearchType::Artist, SearchType::Show]
        );
        let variables = request.variables();
        assert_eq!(variables["searchTerm"], "sigur rós & 日本語");
        assert_eq!(variables["offset"], 20);
        assert_eq!(variables["limit"], 37);
        assert_eq!(SearchType::Show.operation(), "searchPodcasts");
        assert_eq!(
            SearchRequest::new("q", "album", None, None)
                .unwrap()
                .variables()["limit"],
            20
        );
        for (types, limit, offset) in [
            ("bad", None, None),
            ("", None, None),
            ("track,", None, None),
            ("track", Some(0), None),
            ("track", Some(51), None),
            ("track", None, Some(-1)),
        ] {
            assert!(SearchRequest::new("q", types, limit, offset).is_err());
        }
    }

    #[test]
    fn decodes_each_category_without_reordering_or_accepting_unavailable_entities() {
        for (kind, typename, uri_kind) in [
            (SearchType::Track, "Track", "track"),
            (SearchType::Artist, "Artist", "artist"),
            (SearchType::Album, "Album", "album"),
            (SearchType::Playlist, "Playlist", "playlist"),
            (SearchType::Show, "Podcast", "show"),
            (SearchType::Episode, "Episode", "episode"),
            (SearchType::Audiobook, "Audiobook", "show"),
        ] {
            let a = uri(uri_kind, 1);
            let b = uri(uri_kind, 2);
            let hit = |uri: &str| {
                let wrapper = json!({"data":{"__typename":typename,"uri":uri}});
                if kind == SearchType::Track {
                    json!({"item":wrapper})
                } else {
                    wrapper
                }
            };
            let data = json!({"searchV2":{kind.section():{"items":[hit(&b),null,{"data":null},{"data":{"__typename":"NotFound","uri":a}},hit(&a),hit(&b),hit("spotify:track:bad")]}}});
            assert_eq!(decode(&data, kind).unwrap(), [b, a]);
            assert!(decode(&json!({}), kind).is_err());
            assert_eq!(
                decode(&json!({"searchV2":{kind.section():{"items":[]}}}), kind).unwrap(),
                Vec::<String>::new()
            );
        }
    }

    #[tokio::test]
    async fn searching_requires_playback_auth_even_without_oauth_credentials() {
        let client = crate::spotify::client::SpotifyClient::new();
        assert!(matches!(
            client
                .search(
                    "queen",
                    "track,artist,album,playlist,show,episode",
                    None,
                    None
                )
                .await,
            Err(crate::spotify::error::SpotifyApiError::Librespot(_))
        ));
    }

    #[test]
    fn rich_results_keep_top_hits_featuring_chips_and_every_category() {
        let id = |n: u8| SpotifyId::from_raw(&[n; 16]).unwrap().to_base62();
        let session = crate::collection_session::CollectionSession {
            account_id: "me".into(),
            session_id: "s".into(),
        };
        let artist = json!({"__typename":"ArtistResponseWrapper","data":{"__typename":"Artist","uri":format!("spotify:artist:{}",id(1)),"profile":{"name":"Band","verified":true},"visuals":{"avatarImage":{"sources":[{"url":"https://i/a640","width":640},{"url":"https://i/a320","width":320}]}}}});
        let track = json!({"item":{"__typename":"TrackResponseWrapper","data":{"__typename":"Track","uri":format!("spotify:track:{}",id(2)),"name":"Song","duration":{"totalMilliseconds":1000},"contentRating":{"label":"EXPLICIT"},"artists":{"items":[{"uri":format!("spotify:artist:{}",id(1)),"profile":{"name":"Band"}}]},"albumOfTrack":{"uri":format!("spotify:album:{}",id(3)),"name":"LP","coverArt":{"sources":[{"url":"https://i/c64","width":64},{"url":"https://i/c300","width":300}]}}}}});
        let playlist = json!({"data":{"__typename":"Playlist","uri":format!("spotify:playlist:{}",id(4)),"name":"This Is Band","images":{"items":[{"sources":[{"url":"https://i/p","width":null}]}]},"ownerV2":{"data":{"__typename":"User","name":"Spotify","uri":"spotify:user:spotify"}}}});
        let user = json!({"data":{"__typename":"User","uri":"spotify:user:fan","displayName":"Fan","username":"fan"}});
        let genre = json!({"data":{"__typename":"Genre","uri":"spotify:page:0JQ5DAqbMKFEC4WFtoNRpw","name":"Pop","image":{"sources":[{"url":"https://i/g"}],"extractedColors":{"colorDark":{"hex":"#112233"}}}}});
        let data = json!({"searchV2":{
            "topResultsV2":{"itemsV2":[{"item":artist.clone()},{"item":track["item"].clone()}],"featured":[playlist.clone()]},
            "tracksV2":{"items":[track,null],"totalCount":30,"pagingInfo":{"nextOffset":10}},
            "artists":{"items":[artist],"totalCount":1},
            "playlists":{"items":[playlist],"totalCount":1},
            "users":{"items":[user],"totalCount":1},
            "genres":{"items":[genre],"totalCount":1},
            "albumsV2":{"items":[],"totalCount":0},
            "chipOrder":{"items":[{"typeName":"TOP_RESULTS"},{"typeName":"USERS"},{"typeName":"ALBUMS"},{"typeName":"TRACKS"},{"typeName":"GENRES"}]}
        }});
        let results = parse_results(session, "band", &data).unwrap();
        assert_eq!(results.top.len(), 2);
        assert_eq!(results.top[0].kind, "artist");
        assert!(results.top[0].verified);
        assert_eq!(results.top[0].image_url.as_deref(), Some("https://i/a320"));
        assert_eq!(results.featuring_artist, "Band");
        assert_eq!(results.featuring[0].subtitle, "Spotify");
        assert_eq!(results.chips, ["USERS", "TRACKS", "GENRES"]);
        let song = &results.tracks.items[0];
        assert!(song.explicit);
        assert_eq!(song.duration_ms, Some(1000));
        assert_eq!(song.album.as_ref().unwrap().name, "LP");
        assert_eq!(song.images.len(), 2);
        assert_eq!(results.tracks.next_offset, Some(10));
        assert_eq!(results.users.items[0].title, "Fan");
        assert_eq!(results.genres.items[0].color.as_deref(), Some("#112233"));
    }

    #[test]
    fn sections_page_from_total_when_spotify_omits_next_offset() {
        let id = |n: u8| SpotifyId::from_raw(&[n; 16]).unwrap().to_base62();
        let hit = |n: u8| json!({"data":{"__typename":"Album","uri":format!("spotify:album:{}",id(n)),"name":"A","date":{"year":2020},"type":"SINGLE"}});
        let section = parse_section(&json!({"items":[hit(1),hit(2)],"totalCount":5}), 10);
        assert_eq!(section.next_offset, Some(12));
        assert_eq!(section.items[0].year, Some(2020));
        let last = parse_section(&json!({"items":[hit(1)],"totalCount":11}), 10);
        assert_eq!(last.next_offset, None);
        assert!(entity(&json!({"data":{"__typename":"Album","uri":"spotify:album:bad","name":"A"}})).is_none());
        assert!(entity(&json!({"data":{"__typename":"Artist","uri":format!("spotify:album:{}",id(1)),"profile":{"name":"A"}}})).is_none());
    }
}
