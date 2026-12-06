//! Canvas: the short looping video Spotify plays behind a song on now playing. Same spclient
//! endpoint as the official apps (canvaz-cache); its protobufs are tiny, so they are hand coded.
use crate::listening::pb;
use http::{HeaderMap, HeaderValue, Method, header::{ACCEPT, CONTENT_TYPE}};
use librespot_core::{Error, Session};

// Canvaz.Type: VIDEO = 1, VIDEO_LOOPING = 2, VIDEO_LOOPING_RANDOM = 3
const VIDEO_TYPES: [u64; 3] = [1, 2, 3];

/// The canvas video URL for `track_uri`, or None when the track has no video canvas.
pub async fn fetch(session: &Session, track_uri: &str) -> Result<Option<String>, Error> {
    if !track_uri.starts_with("spotify:track:") {
        return Ok(None);
    }
    // EntityCanvazRequest { repeated Entity entities = 1 { string entity_uri = 1; string etag = 2 } }
    let body = pb::Msg::new()
        .msg(1, pb::Msg::new().str(1, track_uri))
        .finish();
    let mut headers = HeaderMap::new();
    headers.insert(CONTENT_TYPE, HeaderValue::from_static("application/x-protobuf"));
    headers.insert(ACCEPT, HeaderValue::from_static("application/protobuf"));
    let response = session
        .spclient()
        .request(&Method::POST, "/canvaz-cache/v0/canvases", Some(headers), Some(&body))
        .await?;
    Ok(parse(&response, track_uri))
}

// EntityCanvazResponse { repeated Canvaz canvases = 1 { url = 2; type = 4; entity_uri = 5 } }
fn parse(response: &[u8], track_uri: &str) -> Option<String> {
    pb::fields(response)?.into_iter().find_map(|(field, value)| {
        let pb::Value::Bytes(canvas) = value else { return None };
        if field != 1 {
            return None;
        }
        let mut url = None;
        let mut kind = 0;
        let mut entity = None;
        for (f, v) in pb::fields(canvas)? {
            match (f, v) {
                (2, pb::Value::Bytes(b)) => url = std::str::from_utf8(b).ok(),
                (4, pb::Value::Varint(t)) => kind = t,
                (5, pb::Value::Bytes(b)) => entity = std::str::from_utf8(b).ok(),
                _ => {}
            }
        }
        let url = url.filter(|u| u.starts_with("https://"))?;
        (VIDEO_TYPES.contains(&kind) && entity.is_none_or(|e| e == track_uri)).then(|| url.to_owned())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_the_video_canvas_of_the_requested_track() {
        let canvas = |url: &str, kind: i64, uri: &str| {
            pb::Msg::new().str(1, "id").str(2, url).int(4, kind).str(5, uri)
        };
        let response = pb::Msg::new()
            .msg(1, canvas("https://canvaz.scdn.co/a.jpg", 0, "spotify:track:x"))
            .msg(1, canvas("https://canvaz.scdn.co/b.mp4", 2, "spotify:track:x"))
            .finish();
        assert_eq!(parse(&response, "spotify:track:x").as_deref(), Some("https://canvaz.scdn.co/b.mp4"));
        assert_eq!(parse(&response, "spotify:track:y"), None);
        assert_eq!(parse(&[], "spotify:track:x"), None);
    }
}
