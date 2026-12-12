use std::sync::Mutex;

use librespot_core::SpotifyUri;
use librespot_metadata::Metadata;
use once_cell::sync::Lazy;

use crate::session::with_session;

use super::jni_bridge::{BridgeArg, dispatch};
use crate::jni_impl::playback::{
    METHOD_PLAYING_STATUS, METHOD_POSITION_UPDATE, METHOD_REPEAT_CHANGED, METHOD_SHUFFLE_CHANGED,
    METHOD_TRACK_CHANGE, player_cb,
};

// The decoder can change tracks (even A -> B -> A) before a lookup completes.
// Serialize selection and dispatch, but never hold this lock across a network call.
#[derive(Default)]
struct TrackMetadata {
    uri: String,
    revision: u64,
    loading: bool,
    json: Option<String>,
}

impl TrackMetadata {
    fn select(&mut self, uri: &str) -> Option<u64> {
        if self.uri != uri {
            self.uri = uri.to_owned();
            self.revision = self.revision.wrapping_add(1);
            self.loading = false;
            self.json = None;
        }
        if self.loading || self.json.is_some() || uri.is_empty() {
            return None;
        }
        self.loading = true;
        Some(self.revision)
    }

    fn complete(&mut self, revision: u64, json: Option<String>) -> Option<&str> {
        if revision != self.revision || !self.loading {
            return None;
        }
        self.loading = false;
        self.json = json;
        self.json.as_deref()
    }
}

static TRACK: Lazy<Mutex<TrackMetadata>> = Lazy::new(Default::default);

pub fn clear_track() {
    TRACK.lock().unwrap().select("");
}

async fn render_track_json(session: &librespot_core::Session, audio_id: &SpotifyUri) -> Option<String> {
    match audio_id {
        SpotifyUri::Track { .. } => {
            let metadata = librespot_metadata::Track::get(session, audio_id).await.ok()?;
            let track = crate::metadata::track::TrackJson::from(&metadata);
            serde_json::to_string(&track).ok()
        }
        SpotifyUri::Episode { .. } => {
            let metadata = librespot_metadata::Episode::get(session, audio_id).await.ok()?;
            let episode = crate::metadata::podcast::EpisodeJson::from(&metadata);
            serde_json::to_string(&episode).ok()
        }
        _ => None,
    }
}

pub fn on_player_track_update(track_id: SpotifyUri) {
    publish(track_id, None);
}

pub fn on_player_position_update(position_ms: u32, track_id: SpotifyUri) {
    publish(track_id, Some(position_ms));
}

fn publish(track_id: SpotifyUri, position_ms: Option<u32>) {
    let Some(cb) = player_cb() else { return };
    let uri = track_id.to_uri();
    let revision = {
        let mut track = TRACK.lock().unwrap();
        if crate::offline_player::is_active() {
            return;
        }
        let revision = track.select(&uri);
        // The audio clock must never wait on Spotify. Kotlin can fill the metadata
        // from a later track callback, or from a cache hit after a local handoff.
        if let Some(ms) = position_ms {
            dispatch(
                cb.clone(),
                METHOD_POSITION_UPDATE,
                vec![
                    BridgeArg::Str(uri.clone()),
                    BridgeArg::Long(ms as i64),
                    BridgeArg::Str(track.json.clone().unwrap_or_default()),
                ],
            );
        } else if let Some(json) = &track.json {
            dispatch(
                cb.clone(),
                METHOD_TRACK_CHANGE,
                vec![BridgeArg::Str(uri.clone()), BridgeArg::Str(json.clone())],
            );
        }
        revision
    };
    let Some(revision) = revision else { return };

    tokio::spawn(async move {
        let json = match with_session(|s| s.clone()) {
            Ok(session) => render_track_json(&session, &track_id).await,
            Err(_) => None,
        };
        let mut track = TRACK.lock().unwrap();
        if let Some(json) = track.complete(revision, json) {
            dispatch(
                cb,
                METHOD_TRACK_CHANGE,
                vec![BridgeArg::Str(uri), BridgeArg::Str(json.to_owned())],
            );
        }
    });
}

#[cfg(test)]
mod tests {
    use super::TrackMetadata;

    #[test]
    fn playback_coalesces_position_and_track_requests_and_retries_failures() {
        let mut track = TrackMetadata::default();
        let first = track.select("a").unwrap();
        assert_eq!(track.select("a"), None);
        assert_eq!(track.complete(first, None), None);
        let retry = track.select("a").unwrap();
        assert_eq!(track.complete(retry, Some("current".into())), Some("current"));
        assert_eq!(track.select("a"), None);
    }

    #[test]
    fn playback_discards_late_metadata_after_skips_and_handoffs() {
        let mut track = TrackMetadata::default();
        let old = track.select("a").unwrap();
        let skipped = track.select("b").unwrap();
        let newest = track.select("a").unwrap();
        assert_eq!(track.complete(old, Some("old".into())), None);
        assert_eq!(track.complete(skipped, Some("skipped".into())), None);
        assert_eq!(track.complete(newest, Some("new".into())), Some("new"));
        let pending = track.select("c").unwrap();
        track.select("");
        assert_eq!(track.complete(pending, Some("late".into())), None);
    }
}

// Updates the Outify playing status
pub fn on_player_status(playing: bool) {
    let cb = match player_cb() {
        Some(c) => c,
        None => {
            error!("listener not set for on_player_status");
            return;
        }
    };

    dispatch(cb, METHOD_PLAYING_STATUS, vec![BridgeArg::Bool(playing)]);
}

pub fn on_shuffle_changed(shuffle: bool) {
    if let Some(cb) = player_cb() {
        dispatch(cb, METHOD_SHUFFLE_CHANGED, vec![BridgeArg::Bool(shuffle)]);
    }
}

pub fn on_repeat_changed(context: bool, track: bool) {
    if let Some(cb) = player_cb() {
        dispatch(
            cb,
            METHOD_REPEAT_CHANGED,
            vec![BridgeArg::Bool(context), BridgeArg::Bool(track)],
        );
    }
}
