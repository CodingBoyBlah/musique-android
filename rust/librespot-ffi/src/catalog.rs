//! Read-only catalogue pages (artist, discography, album, track, credits) for CatalogNative.kt.
//! Pathfinder hashes come from the live web player (pathfinder.rs); only an allowlist of read
//! queries can be sent, so this bridge can never run a mutation.
use crate::{collection_session, native_request, pathfinder};
use http::Method;
use librespot_core::{Error, Session};
use serde_json::{Map, Value};

/// Persisted read queries the artist / album / track pages use, with the variables each accepts.
const QUERIES: &[(&str, &[&str])] = &[
    (
        "queryArtistOverview",
        &["uri", "locale", "preReleaseV2", "includeMusicVideoPreviews"],
    ),
    ("queryArtistDiscographyAll", &["uri", "offset", "limit", "order"]),
    ("queryArtistDiscographyAlbums", &["uri", "offset", "limit", "order"]),
    ("queryArtistDiscographySingles", &["uri", "offset", "limit", "order"]),
    ("queryArtistDiscographyCompilations", &["uri", "offset", "limit", "order"]),
    ("queryArtistDiscographyOverview", &["uri"]),
    ("queryArtistAppearsOn", &["uri"]),
    ("queryArtistRelated", &["uri"]),
    ("queryArtistFeaturing", &["uri"]),
    ("queryArtistDiscoveredOn", &["uri"]),
    ("queryArtistPlaylists", &["uri"]),
    ("getAlbum", &["uri", "locale", "offset", "limit"]),
    ("getTrack", &["uri"]),
    ("similarAlbumsBasedOnThisTrack", &["uri", "limit", "albumsOnly"]),
    // Podcast show / episode pages.
    ("getEpisodeOrChapter", &["uri"]),
    ("queryPodcastEpisodes", &["uri", "offset", "limit"]),
];

fn checked_variables(operation: &str, variables: &str) -> Result<Value, Error> {
    let allowed = QUERIES
        .iter()
        .find(|(name, _)| *name == operation)
        .map(|(_, allowed)| *allowed)
        .ok_or_else(|| Error::invalid_argument(format!("{operation} is not a catalogue query")))?;
    let parsed: Map<String, Value> =
        serde_json::from_str(variables).map_err(Error::invalid_argument)?;
    let uri = parsed
        .get("uri")
        .and_then(Value::as_str)
        .ok_or_else(|| Error::invalid_argument("catalogue query needs a uri"))?;
    if !uri.starts_with("spotify:") || uri.chars().any(char::is_control) {
        return Err(Error::invalid_argument("expected a Spotify uri"));
    }
    if let Some(key) = parsed.keys().find(|key| !allowed.contains(&key.as_str())) {
        return Err(Error::invalid_argument(format!(
            "{operation} does not take {key}"
        )));
    }
    Ok(Value::Object(parsed))
}

/// Runs one allowlisted Pathfinder read and returns its `data` object as JSON.
pub async fn query(session: &Session, operation: &str, variables: &str) -> Result<String, Error> {
    let variables = checked_variables(operation, variables)?;
    let expected = collection_session::identity(session)?;
    let data = pathfinder::query(session, &expected, operation, variables).await?;
    serde_json::to_string(&data).map_err(Error::internal)
}

fn track_id(uri: &str) -> Result<&str, Error> {
    uri.strip_prefix("spotify:track:")
        .filter(|id| id.len() == 22 && id.bytes().all(|b| b.is_ascii_alphanumeric()))
        .ok_or_else(|| Error::invalid_argument("expected a Spotify track uri"))
}

/// Who performed, wrote and produced a track (the clients' track-credits-view), as raw JSON.
pub async fn credits(session: &Session, track_uri: &str) -> Result<String, Error> {
    let id = track_id(track_uri)?;
    let expected = collection_session::identity(session)?;
    let raw = native_request::request(
        session,
        &expected,
        Method::GET,
        &format!("/track-credits-view/v0/experimental/{id}/credits"),
        "application/json",
        &[],
    )
    .await?;
    let value: Value = serde_json::from_slice(&raw)?;
    if !value.is_object() {
        return Err(Error::data_loss("Spotify returned no credits"));
    }
    serde_json::to_string(&value).map_err(Error::internal)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_allowlisted_reads_with_known_variables_pass() {
        assert!(checked_variables("queryArtistOverview", r#"{"uri":"spotify:artist:x","locale":""}"#).is_ok());
        assert!(checked_variables(
            "queryArtistDiscographyAll",
            r#"{"uri":"spotify:artist:x","offset":0,"limit":50,"order":"DATE_DESC"}"#
        )
        .is_ok());
        assert!(checked_variables("followUsers", r#"{"uri":"spotify:artist:x"}"#).is_err());
        assert!(checked_variables("getAlbum", r#"{"uri":"spotify:album:x","evil":1}"#).is_err());
        assert!(checked_variables("getAlbum", r#"{"uri":"https://x"}"#).is_err());
        assert!(checked_variables("getAlbum", r#"{}"#).is_err());
    }

    #[test]
    fn credits_only_take_a_track_id() {
        assert_eq!(track_id("spotify:track:6D62fCTKuWTtO4WhRw1RvT").unwrap(), "6D62fCTKuWTtO4WhRw1RvT");
        assert!(track_id("spotify:track:../../x").is_err());
        assert!(track_id("spotify:album:6D62fCTKuWTtO4WhRw1RvT").is_err());
    }
}
