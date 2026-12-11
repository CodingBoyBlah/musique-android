#[macro_use]
extern crate log;

#[macro_use]
extern crate async_trait;

use protobuf::Message;

use librespot_core::{Error, Session, SpotifyUri};

pub mod album;
pub mod artist;
pub mod audio;
pub mod availability;
pub mod content_rating;
pub mod copyright;
pub mod episode;
pub mod error;
pub mod external_id;
pub mod image;
pub mod lyrics;
pub mod playlist;
mod request;
pub mod restriction;
pub mod sale_period;
pub mod show;
pub mod track;
mod util;
pub mod video;

pub use error::MetadataError;
use request::RequestResult;

pub use album::Album;
pub use artist::Artist;
pub use episode::Episode;
pub use lyrics::Lyrics;
pub use playlist::Playlist;
pub use show::Show;
pub use track::Track;

#[async_trait]
pub trait Metadata: Send + Sized + 'static {
    type Message: protobuf::Message + std::fmt::Debug;

    // Request a protobuf
    async fn request(session: &Session, id: &SpotifyUri) -> RequestResult;

    // Request a metadata struct
    async fn get(session: &Session, id: &SpotifyUri) -> Result<Self, Error> {
        // PATCHED (Musique): items downloaded for offline listening keep their
        // metadata next to the audio. Use it first, so a download loads with
        // no network at all (the app refreshes it whenever it syncs online).
        let saved = session
            .cache()
            .and_then(|cache| cache.metadata(&id.to_uri()))
            .and_then(|bytes| Self::Message::parse_from_bytes(&bytes).ok());
        if let Some(msg) = saved {
            if let Ok(parsed) = Self::parse(&msg, id) {
                return Ok(parsed);
            }
        }
        if session.cache().is_some_and(|cache| cache.offline_playback()) {
            return Err(Error::unavailable("offline metadata is unavailable"));
        }
        let response = Self::request(session, id).await?;
        let msg = Self::Message::parse_from_bytes(&response)?;
        trace!("Received metadata: {msg:#?}");
        let item = Self::parse(&msg, id)?;
        if matches!(id, SpotifyUri::Track { .. } | SpotifyUri::Episode { .. })
            && let Some(cache) = session.cache()
        {
            cache.cache_stream_metadata(&id.to_uri(), &response);
        }
        Ok(item)
    }

    fn parse(msg: &Self::Message, _: &SpotifyUri) -> Result<Self, Error>;
}
