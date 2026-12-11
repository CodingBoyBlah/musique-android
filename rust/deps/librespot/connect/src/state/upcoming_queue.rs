use crate::{
    protocol::player::{PlayerState, ProvidedTrack},
    state::{
        ConnectState, SPOTIFY_MAX_NEXT_TRACKS_SIZE,
        metadata::Metadata,
        provider::{IsProvider, Provider},
    },
};
use std::collections::{HashSet, VecDeque};
use serde::{Deserialize, Serialize};

const SMART_SHUFFLE: &str = "musique.smart_shuffle";

#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Serialize)]
pub struct UpcomingTrack {
    pub uri: String,
    pub uid: String,
    pub provider: String,
    pub smart: bool,
}

impl UpcomingTrack {
    fn from_provided(track: &ProvidedTrack) -> Option<Self> {
        is_visible(track).then(|| Self {
            uri: track.uri.clone(),
            uid: track.uid.clone(),
            provider: track.provider.clone(),
            smart: is_smart(track),
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Serialize)]
pub struct UpcomingQueue {
    pub current_uri: String,
    pub current_uid: String,
    pub context_uri: String,
    pub tracks: Vec<UpcomingTrack>,
}

impl UpcomingQueue {
    pub fn from_player(player: &PlayerState) -> Self {
        Self {
            current_uri: player.track.uri.clone(),
            current_uid: player.track.uid.clone(),
            context_uri: player.context_uri.clone(),
            tracks: player.next_tracks.iter().filter_map(UpcomingTrack::from_provided).collect(),
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum UpcomingQueueAction {
    Edit { expected: UpcomingQueue, keep: Vec<usize> },
    AddSmart { context_uri: String, tracks: Vec<String> },
    RemoveSmart,
}

fn is_visible(track: &ProvidedTrack) -> bool {
    !track.is_unavailable()
        && (track.uri.starts_with("spotify:track:") || track.uri.starts_with("spotify:episode:"))
}

pub(super) fn is_smart(track: &ProvidedTrack) -> bool {
    track.metadata.contains_key(SMART_SHUFFLE)
}

fn section(track: &ProvidedTrack) -> usize {
    if track.is_autoplay() {
        2
    } else if track.is_queue() && !is_smart(track) {
        0
    } else {
        1
    }
}

impl ConnectState {
    pub(crate) fn update_upcoming(&mut self, action: UpcomingQueueAction) -> bool {
        if !self.is_active() {
            return false;
        }
        match action {
            UpcomingQueueAction::Edit { expected, keep } => {
                if expected != UpcomingQueue::from_player(self.player()) || !self.edit_upcoming(&keep) {
                    return false;
                }
            }
            UpcomingQueueAction::AddSmart { context_uri, tracks } => {
                if self.player().context_uri != context_uri || !self.add_smart_tracks(tracks) {
                    return false;
                }
            }
            UpcomingQueueAction::RemoveSmart => {
                self.player_mut().next_tracks.retain(|track| !is_smart(track));
            }
        }
        if let Err(error) = self.fill_up_next_tracks() {
            debug!("could not refill updated upcoming queue: {error}");
        }
        self.update_queue_revision();
        self.update_restrictions();
        true
    }

    fn edit_upcoming(&mut self, keep: &[usize]) -> bool {
        let original = &self.player().next_tracks;
        let visible = original.iter().filter(|track| is_visible(track)).collect::<Vec<_>>();
        let mut seen = HashSet::with_capacity(keep.len());
        let mut sections: [VecDeque<ProvidedTrack>; 3] = std::array::from_fn(|_| VecDeque::new());
        for &index in keep {
            let Some(&track) = visible.get(index) else { return false };
            if !seen.insert(index) { return false; }
            sections[section(track)].push_back(track.clone());
        }
        let edited = original.iter().filter_map(|track| {
            if is_visible(track) { sections[section(track)].pop_front() } else { Some(track.clone()) }
        }).collect();
        self.player_mut().next_tracks = edited;
        true
    }

    fn add_smart_tracks(&mut self, tracks: Vec<String>) -> bool {
        let current = self.player();
        if !current.options.shuffling_context || !current.track.uri.starts_with("spotify:track:") {
            return false;
        }
        let mut seen: HashSet<String> = current.next_tracks.iter().map(|track| track.uri.clone()).collect();
        seen.insert(current.track.uri.clone());
        let mut tracks = tracks.into_iter().filter(|uri| uri.starts_with("spotify:track:") && seen.insert(uri.clone()));
        let mut additions = Vec::new();
        let mut context_tracks = 0;
        // Preserve the buffered context tail. A full window can grow by one entry until
        // playback advances and the next-track buffer settles back to its normal size.
        if current.next_tracks.len() > SPOTIFY_MAX_NEXT_TRACKS_SIZE {
            return false;
        }
        let capacity = SPOTIFY_MAX_NEXT_TRACKS_SIZE.saturating_sub(current.next_tracks.len());
        for (index, track) in current.next_tracks.iter().enumerate() {
            if !is_visible(track) || track.is_autoplay() { break; }
            if is_smart(track) { context_tracks = 0; }
            if track.is_context() { context_tracks += 1; }
            if context_tracks < 3 { continue; }
            let Some(uri) = tracks.next() else { break };
            additions.push((index + 1, uri));
            context_tracks = 0;
            if additions.len() >= capacity.max(1).min(4) { break; }
        }
        if additions.is_empty() {
            if current.next_tracks.iter().any(is_smart) { return false; }
            let Some(uri) = tracks.next() else { return false };
            let index = current.next_tracks.iter().position(|track| !is_visible(track) || track.is_autoplay())
                .unwrap_or(current.next_tracks.len());
            additions.push((index, uri));
        }
        for (index, uri) in additions.into_iter().rev() {
            let mut track = ProvidedTrack {
                uri,
                uid: format!("q{}", self.queue_count),
                ..Default::default()
            };
            self.queue_count += 1;
            track.set_provider(Provider::Queue);
            track.set_from_queue(true);
            track.metadata.insert(SMART_SHUFFLE.to_owned(), String::new());
            self.player_mut().next_tracks.insert(index, track);
        }
        true
    }
}
