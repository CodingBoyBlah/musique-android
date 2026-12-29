//! Native Spotify track & podcast audio resolver, decryptor, and offline/resume opener.
//!
//! Resolution order for maximum speed and resilience:
//! 1. Offline downloads (`filesDir/downloads/<account>/`) — zero network.
//! 2. Rolling resume cache (`filesDir/resume_cache/`) — zero network for cached
//!    bytes with seamless lazy CDN attachment for any remaining tail.
//! 3. Live Spotify `extended-metadata` (`TRACK_V4` with market alternatives /
//!    `EPISODE_V4` with Spotify audio or external publisher URL), parallel
//!    `storage-resolve` + pipelined AP `audio_key`, and multi-mirror ranged HTTP
//!    with automatic expired-URL re-resolution.

use std::io::{self, Read, Seek, SeekFrom};
use std::sync::Arc;

use aes::cipher::{KeyIvInit, StreamCipher, StreamCipherSeek};
use librespot_core::{FileId, SpotifyUri};
use librespot_metadata::{Episode as LibrespotEpisode, Metadata, Track as LibrespotTrack};
use protobuf::Message as ProtobufMessage;
use reqwest::Method;
use symphonia::core::io::MediaSource;

use super::proto::{Fields, Msg};
use super::remote::{self, RemoteFile, RemoteHandle, UrlRefresher};
use super::resume_cache::{self, ResumeSource};
use super::spclient::{self, Endpoints, NativeError};
use super::token::{self, Bearer};

type Cipher = ctr::Ctr128BE<aes::Aes128>;

const METADATA_PATH: &str = "/extended-metadata/v0/extended-metadata";
const STORAGE_RESOLVE_PATH: &str = "/storage-resolve/files/audio/interactive";
/// `ExtensionKind::TRACK_V4`
const TRACK_V4: u64 = 10;
/// `ExtensionKind::EPISODE_V4`
const EPISODE_V4: u64 = 12;
/// Spotify's encrypted header in front of every Ogg Vorbis audio file.
pub const HEADER_LEN: u64 = 0xa7;
/// Offset of ReplayGain `(track_gain_db: f32, track_peak: f32)` inside header.
const GAIN_OFFSET: u64 = 144;
const AUDIO_IV: [u8; 16] = [
    0x72, 0xe0, 0x67, 0xfb, 0xdd, 0xcb, 0xcf, 0x77, 0xeb, 0xe8, 0xbc, 0x64, 0x3f, 0x63, 0x0d, 0x93,
];

const BASE62: &[u8] = b"0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";

/// Resolved Spotify audio file identity and format.
#[derive(Clone, Debug)]
pub struct Resolved {
    pub track: [u8; 16],
    pub file: [u8; 20],
    /// Spotify `AudioFile.Format`: 0/1/2 = Ogg Vorbis 96/160/320, 3-6 = MP3 256/320/160/96.
    pub format: u64,
    pub duration_ms: u64,
}

impl Resolved {
    pub fn kbps(&self) -> u32 {
        match self.format {
            0 | 6 => 96,
            1 | 5 => 160,
            3 => 256,
            _ => 320,
        }
    }

    pub fn is_vorbis(&self) -> bool {
        self.format <= 2
    }

    pub fn header_len(&self) -> u64 {
        if self.is_vorbis() {
            HEADER_LEN
        } else {
            0
        }
    }

    pub fn mime(&self) -> &'static str {
        if self.is_vorbis() {
            "audio/ogg"
        } else {
            "audio/mpeg"
        }
    }

    pub fn file_hex(&self) -> String {
        hex_encode(&self.file)
    }

    pub fn track_hex(&self) -> String {
        hex_encode(&self.track)
    }
}

pub fn hex_encode(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write;
        let _ = write!(s, "{b:02x}");
    }
    s
}

pub fn hex_decode_exact<const N: usize>(hex: &str) -> Option<[u8; N]> {
    if hex.len() != N * 2 || !hex.is_ascii() {
        return None;
    }
    let mut out = [0u8; N];
    for (i, slot) in out.iter_mut().enumerate() {
        *slot = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).ok()?;
    }
    Some(out)
}

/// Convert `spotify:track:<id>`, `spotify:episode:<id>`, or a bare 22-char base62 ID -> 16-byte gid.
pub fn gid(id: &str) -> Option<[u8; 16]> {
    let id = id.rsplit(':').next()?;
    if id.len() != 22 {
        return None;
    }
    let mut n: u128 = 0;
    for c in id.bytes() {
        let digit = BASE62.iter().position(|&b| b == c)? as u128;
        n = n.checked_mul(62)?.checked_add(digit)?;
    }
    Some(n.to_be_bytes())
}

pub fn base62(gid: &[u8; 16]) -> String {
    let mut n = u128::from_be_bytes(*gid);
    let mut out = [b'0'; 22];
    for slot in out.iter_mut().rev() {
        *slot = BASE62[(n % 62) as usize];
        n /= 62;
    }
    String::from_utf8_lossy(&out).into_owned()
}

pub fn is_episode_uri(uri: &str) -> bool {
    uri.starts_with("spotify:episode:")
}

/// Normalize bare 22-char ID or full URI into `spotify:track:<id>` / `spotify:episode:<id>`.
pub fn canonical_uri(input: &str) -> String {
    if input.starts_with("spotify:") {
        input.to_string()
    } else {
        format!("spotify:track:{input}")
    }
}

fn preference(kbps: u32) -> [u64; 3] {
    match kbps {
        96 => [0, 1, 2],
        160 => [1, 0, 2],
        _ => [2, 1, 0],
    }
}

fn episode_preference(kbps: u32) -> [u64; 7] {
    match kbps {
        96 => [0, 6, 1, 5, 3, 2, 4],
        160 => [1, 5, 0, 6, 3, 2, 4],
        _ => [2, 4, 3, 1, 5, 0, 6],
    }
}

fn format_from_name(name: &str) -> u64 {
    match name {
        "OGG_VORBIS_96" => 0,
        "OGG_VORBIS_160" => 1,
        "OGG_VORBIS_320" => 2,
        "MP3_256" => 3,
        "MP3_320" => 4,
        "MP3_160" => 5,
        "MP3_96" => 6,
        _ => 2,
    }
}

struct TrackMeta {
    gid: Option<[u8; 16]>,
    duration_ms: u64,
    files: Vec<(u64, [u8; 20])>,
    alternatives: Vec<[u8; 16]>,
}

fn parse_track(data: &[u8]) -> Option<TrackMeta> {
    let f = Fields::parse(data)?;
    let files = f
        .all_bytes(12)
        .into_iter()
        .filter_map(Fields::parse)
        .filter_map(|file| {
            let id = <[u8; 20]>::try_from(file.bytes(1)?).ok()?;
            Some((file.varint(2).unwrap_or(u64::MAX), id))
        })
        .collect();
    let alternatives = f
        .all_bytes(13)
        .into_iter()
        .filter_map(Fields::parse)
        .filter_map(|alt| <[u8; 16]>::try_from(alt.bytes(1)?).ok())
        .collect();
    Some(TrackMeta {
        gid: f.bytes(1).and_then(|g| <[u8; 16]>::try_from(g).ok()),
        duration_ms: f.sint32(7).map_or(0, |d| d.max(0) as u64),
        files,
        alternatives,
    })
}

struct EpisodeMeta {
    gid: Option<[u8; 16]>,
    duration_ms: u64,
    files: Vec<(u64, [u8; 20])>,
    external_url: Option<String>,
}

fn parse_episode(data: &[u8]) -> Option<EpisodeMeta> {
    let f = Fields::parse(data)?;
    let files = f
        .all_bytes(12)
        .into_iter()
        .filter_map(Fields::parse)
        .filter_map(|file| {
            let id = <[u8; 20]>::try_from(file.bytes(1)?).ok()?;
            Some((file.varint(2).unwrap_or(u64::MAX), id))
        })
        .collect();
    Some(EpisodeMeta {
        gid: f.bytes(1).and_then(|g| <[u8; 16]>::try_from(g).ok()),
        duration_ms: f.sint32(7).map_or(0, |d| d.max(0) as u64),
        files,
        external_url: f
            .string(83)
            .map(str::trim)
            .filter(|u| u.starts_with("https://") || u.starts_with("http://"))
            .map(str::to_string),
    })
}

/// Convert raw `TRACK_V4` protobuf bytes into Kotlin's `TrackJson`.
fn render_track_json_from_proto(uri: &str, raw: &[u8]) -> Option<String> {
    let spotify_uri = SpotifyUri::from_uri(uri).ok()?;
    let msg = <LibrespotTrack as Metadata>::Message::parse_from_bytes(raw).ok()?;
    let track = <LibrespotTrack as Metadata>::parse(&msg, &spotify_uri).ok()?;
    serde_json::to_string(&crate::metadata::track::TrackJson::from(&track)).ok()
}

/// Convert raw `EPISODE_V4` protobuf bytes into Kotlin's `EpisodeJson`.
fn render_episode_json_from_proto(uri: &str, raw: &[u8]) -> Option<String> {
    let spotify_uri = SpotifyUri::from_uri(uri).ok()?;
    let msg = <LibrespotEpisode as Metadata>::Message::parse_from_bytes(raw).ok()?;
    let ep = <LibrespotEpisode as Metadata>::parse(&msg, &spotify_uri).ok()?;
    serde_json::to_string(&crate::metadata::podcast::EpisodeJson::from(&ep)).ok()
}

/// Fetch `kind` extension payloads for `uris`, preserving request order.
async fn extended(token: &str, uris: &[String], kind: u64) -> Result<Vec<Vec<u8>>, NativeError> {
    let mut request = Msg::new();
    for uri in uris {
        request = request.msg(
            2,
            Msg::new()
                .string(1, uri)
                .msg(2, Msg::new().varint(1, kind)),
        );
    }
    let body = spclient::fetch(
        token,
        Method::POST,
        METADATA_PATH,
        &[
            ("Content-Type", "application/x-protobuf"),
            ("Accept", "application/x-protobuf"),
        ],
        Some(request.into_vec()),
    )
    .await?;
    let response = Fields::parse(&body)
        .ok_or_else(|| NativeError::Playback("unreadable extended-metadata response".into()))?;
    let mut found: Vec<(String, Vec<u8>)> = Vec::new();
    for group in response.all_bytes(2).into_iter().filter_map(Fields::parse) {
        if group.varint(2) != Some(kind) {
            continue;
        }
        for entry in group.all_bytes(3).into_iter().filter_map(Fields::parse) {
            let Some(uri) = entry.string(2) else { continue };
            let Some(value) = entry.msg(3).and_then(|any| any.bytes(2)) else {
                continue;
            };
            found.push((uri.to_string(), value.to_vec()));
        }
    }
    Ok(uris
        .iter()
        .filter_map(|uri| {
            let i = found.iter().position(|(u, _)| u == uri)?;
            Some(found.swap_remove(i).1)
        })
        .collect())
}

/// Batch-fetch minimal metadata (TrackJson / EpisodeJson) for URIs via `extended-metadata`.
pub async fn fetch_metadata_json(bearer: &Bearer, uri: &str) -> Option<String> {
    let uri = canonical_uri(uri);
    let kind = if is_episode_uri(&uri) {
        EPISODE_V4
    } else {
        TRACK_V4
    };
    let raw = extended(&bearer.token, std::slice::from_ref(&uri), kind)
        .await
        .ok()?
        .into_iter()
        .next()?;
    if is_episode_uri(&uri) {
        render_episode_json_from_proto(&uri, &raw)
    } else {
        render_track_json_from_proto(&uri, &raw)
    }
}

fn pick_track_file(meta: &TrackMeta, kbps: u32) -> Option<(u64, [u8; 20])> {
    preference(kbps)
        .into_iter()
        .find_map(|want| meta.files.iter().find(|(fmt, _)| *fmt == want).copied())
}

/// Resolve a Spotify track to its audio file (following market relinking) and
/// return its `TrackJson` parsed from the same response.
pub async fn resolve_track(
    bearer: &Bearer,
    id: &str,
    kbps: u32,
) -> Result<(Resolved, Option<String>), NativeError> {
    let g = gid(id)
        .ok_or_else(|| NativeError::InvalidInput(format!("not a Spotify track id: {id}")))?;
    let uri = format!("spotify:track:{}", base62(&g));
    let raw = extended(&bearer.token, std::slice::from_ref(&uri), TRACK_V4)
        .await?
        .into_iter()
        .next()
        .ok_or_else(|| NativeError::Unavailable("Spotify sent no metadata for this track".into()))?;
    let track_json = render_track_json_from_proto(&uri, &raw);
    let meta = parse_track(&raw)
        .ok_or_else(|| NativeError::Playback("unparseable track metadata".into()))?;

    if let Some((format, file)) = pick_track_file(&meta, kbps) {
        return Ok((
            Resolved {
                track: meta.gid.unwrap_or(g),
                file,
                format,
                duration_ms: meta.duration_ms,
            },
            track_json,
        ));
    }

    // Not playable in this market directly: try relinked market alternatives.
    let alternatives: Vec<String> = meta
        .alternatives
        .iter()
        .map(|alt_g| format!("spotify:track:{}", base62(alt_g)))
        .collect();
    if !alternatives.is_empty() {
        for alt_raw in extended(&bearer.token, &alternatives, TRACK_V4).await? {
            let Some(alt) = parse_track(&alt_raw) else {
                continue;
            };
            if let (Some(track), Some((format, file))) = (alt.gid, pick_track_file(&alt, kbps)) {
                let duration_ms = if alt.duration_ms > 0 {
                    alt.duration_ms
                } else {
                    meta.duration_ms
                };
                return Ok((
                    Resolved {
                        track,
                        file,
                        format,
                        duration_ms,
                    },
                    track_json,
                ));
            }
        }
    }
    Err(NativeError::Unavailable(
        "This track isn't available to play in your market".into(),
    ))
}

#[derive(Clone, Debug)]
pub enum EpisodeAudio {
    Spotify(Resolved),
    External { url: String, duration_ms: u64 },
}

fn episode_path(meta: &EpisodeMeta, fallback_gid: [u8; 16], kbps: u32) -> Option<EpisodeAudio> {
    let file = episode_preference(kbps)
        .into_iter()
        .find_map(|want| meta.files.iter().find(|(fmt, _)| *fmt == want).copied());
    if let Some((format, file)) = file {
        return Some(EpisodeAudio::Spotify(Resolved {
            track: meta.gid.unwrap_or(fallback_gid),
            file,
            format,
            duration_ms: meta.duration_ms,
        }));
    }
    meta.external_url.clone().map(|url| EpisodeAudio::External {
        url,
        duration_ms: meta.duration_ms,
    })
}

/// Resolve a Spotify podcast episode (Spotify-hosted Ogg/MP3 or publisher's external URL).
pub async fn resolve_episode(
    bearer: &Bearer,
    id: &str,
    kbps: u32,
) -> Result<(EpisodeAudio, Option<String>), NativeError> {
    let g = gid(id)
        .ok_or_else(|| NativeError::InvalidInput(format!("not a Spotify episode id: {id}")))?;
    let uri = format!("spotify:episode:{}", base62(&g));
    let raw = extended(&bearer.token, std::slice::from_ref(&uri), EPISODE_V4)
        .await?
        .into_iter()
        .next()
        .ok_or_else(|| {
            NativeError::Unavailable("Spotify sent no metadata for this episode".into())
        })?;
    let episode_json = render_episode_json_from_proto(&uri, &raw);
    let meta = parse_episode(&raw)
        .ok_or_else(|| NativeError::Playback("unparseable episode metadata".into()))?;
    let audio = episode_path(&meta, g, kbps).ok_or_else(|| {
        NativeError::Unavailable("This episode has no playable audio stream".into())
    })?;
    Ok((audio, episode_json))
}

/// Signed CDN mirrors for `resolved` via `storage-resolve`, best first.
pub async fn cdn_urls(bearer: &Bearer, resolved: &Resolved) -> Result<Vec<String>, NativeError> {
    let body = spclient::fetch(
        &bearer.token,
        Method::GET,
        &format!("{STORAGE_RESOLVE_PATH}/{}", resolved.file_hex()),
        &[("Accept", "application/x-protobuf")],
        None,
    )
    .await?;
    let f = Fields::parse(&body)
        .ok_or_else(|| NativeError::Playback("unreadable storage-resolve answer".into()))?;
    if f.varint(1).unwrap_or(0) != 0 {
        return Err(NativeError::Unavailable(
            "Spotify didn't grant a download for this file".into(),
        ));
    }
    let urls: Vec<String> = f
        .all_bytes(2)
        .into_iter()
        .filter_map(|b| std::str::from_utf8(b).ok())
        .filter(|u| u.starts_with("https://"))
        .map(str::to_string)
        .collect();
    if urls.is_empty() {
        return Err(NativeError::Playback(
            "Spotify listed no CDN for this file".into(),
        ));
    }
    Ok(urls)
}

/// Build an automatic CDN URL refresher closure for `resolved` (re-resolves on
/// 403/410 expired signatures, refreshing the OAuth token automatically on 401).
pub fn make_cdn_refresher(resolved: Resolved) -> UrlRefresher {
    Arc::new(move || {
        let resolved = resolved.clone();
        Box::pin(async move {
            let bearer = token::bearer().await?;
            match cdn_urls(&bearer, &resolved).await {
                Ok(urls) => Ok(urls),
                Err(e) if e.is_auth() => {
                    let fresh = token::refresh_bearer().await?;
                    cdn_urls(&fresh, &resolved).await
                }
                Err(e) => Err(e),
            }
        })
    })
}

/// Fetch the 16-byte AES audio key through our pipelined native AP client.
pub async fn audio_key(
    bearer: &Bearer,
    endpoints: &Endpoints,
    resolved: &Resolved,
    high_priority: bool,
) -> Result<[u8; 16], NativeError> {
    super::ap::audio_key(
        &endpoints.accesspoint,
        &bearer.token,
        &bearer.username,
        &bearer.device_id,
        resolved.track,
        resolved.file,
        high_priority,
    )
    .await
    .map_err(|e| match e {
        super::ap::KeyError::Premium
        | super::ap::KeyError::Credentials
        | super::ap::KeyError::Refused => NativeError::Auth(e.to_string()),
        super::ap::KeyError::Denied | super::ap::KeyError::Region => {
            NativeError::Unavailable(e.to_string())
        }
        super::ap::KeyError::Throttled => NativeError::RateLimited(e.to_string()),
        super::ap::KeyError::Network(_) => NativeError::Network(e.to_string()),
    })
}

/// Unified decrypted or plain `MediaSource` ready for Symphonia decoding.
pub enum AudioInput {
    Spotify {
        reader: Decrypted,
        mime: &'static str,
    },
    Plain {
        reader: PlainSource,
        mime: Option<String>,
    },
}

impl AudioInput {
    pub fn len(&self) -> u64 {
        match self {
            Self::Spotify { reader, .. } => reader.len(),
            Self::Plain { reader, .. } => reader.len(),
        }
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    pub fn mime(&self) -> Option<&str> {
        match self {
            Self::Spotify { mime, .. } => Some(mime),
            Self::Plain { mime, .. } => mime.as_deref(),
        }
    }

    pub fn into_media_source(self) -> Box<dyn MediaSource> {
        match self {
            Self::Spotify { reader, .. } => Box::new(reader),
            Self::Plain { reader, .. } => Box::new(reader),
        }
    }
}

/// A track or episode ready to be handed to the decoder thread.
pub struct OpenedAudio {
    pub uri: String,
    pub input: AudioInput,
    pub handle: RemoteHandle,
    /// Bytes hidden before audio payload (`HEADER_LEN` on Vorbis, `0` otherwise).
    pub header_len: u64,
    pub duration_ms: u64,
    pub replay_gain: Option<(f32, f32)>,
    pub track_json: Option<String>,
    /// File ID & format for listening-history reporting, when Spotify-hosted.
    pub spotify_file: Option<([u8; 20], u64)>,
    pub kbps: u32,
    pub from_cache: bool,
    /// Resume source descriptor so attaching a `ResumeWriter` works even when
    /// a track was preloaded before becoming active.
    pub resume_source: Option<ResumeSource>,
}

/// Try opening an item from offline downloads (`filesDir/downloads/<account>/`)
/// with zero network requests.
pub fn try_open_downloaded(uri: &str) -> Option<OpenedAudio> {
    let uri = canonical_uri(uri);
    let cache = crate::downloads::location()?;
    let entry = crate::downloads::list()
        .into_iter()
        .find(|e| e.uri == uri)?;
    let file_bytes = hex_decode_exact::<20>(&entry.file_id)?;
    let file_id = FileId(file_bytes);
    let path = cache.download_path(file_id)?;
    if !path.is_file() {
        return None;
    }
    let key = cache.audio_key(file_id)?;
    let file_len = std::fs::metadata(&path).ok()?.len();
    let format = format_from_name(&entry.format);
    let track_gid = gid(entry.played_uri.as_deref().unwrap_or(&uri)).unwrap_or([0u8; 16]);
    let track_json = crate::downloads::saved_json(&uri);
    let duration_ms = track_json
        .as_deref()
        .and_then(|j| serde_json::from_str::<serde_json::Value>(j).ok())
        .and_then(|v| v["duration"].as_u64())
        .unwrap_or(0);

    let resolved = Resolved {
        track: track_gid,
        file: file_bytes,
        format,
        duration_ms,
    };
    let header_len = resolved.header_len();
    if file_len <= header_len {
        return None;
    }

    let opened =
        remote::open_disk(&path, file_len, vec![(0, file_len)], Some(resolved.mime().into()), None, None)
            .ok()?;
    let mut decrypted = Decrypted::new(opened.reader, key, header_len);
    let replay_gain = if resolved.is_vorbis() {
        decrypted.replay_gain()
    } else {
        None
    };

    Some(OpenedAudio {
        uri,
        input: AudioInput::Spotify {
            reader: decrypted,
            mime: resolved.mime(),
        },
        handle: opened.handle,
        header_len,
        duration_ms,
        replay_gain,
        track_json,
        spotify_file: Some((file_bytes, format)),
        kbps: resolved.kbps(),
        from_cache: true,
        resume_source: None, // Already permanently downloaded on disk
    })
}

/// Try opening an item from the rolling on-disk `resume_cache` with zero
/// network wait on startup. If the cached file is partial, attaches a lazy CDN
/// refresher so remaining bytes stream seamlessly once network is ready.
pub fn try_open_resume_cache(uri: &str) -> Option<OpenedAudio> {
    let uri = canonical_uri(uri);
    let entry = resume_cache::load(&uri)?;
    let meta = entry.meta;

    match meta.source.clone() {
        ResumeSource::Spotify {
            track_hex,
            file_hex,
            format,
            duration_ms,
            key_hex,
            replay_gain,
        } => {
            let track = hex_decode_exact::<16>(&track_hex)?;
            let file = hex_decode_exact::<20>(&file_hex)?;
            let key = hex_decode_exact::<16>(&key_hex)?;
            let resolved = Resolved {
                track,
                file,
                format,
                duration_ms,
            };
            let header_len = resolved.header_len();
            if meta.file_len <= header_len {
                return None;
            }
            let complete = meta.have_ranges.len() == 1
                && meta.have_ranges[0].0 == 0
                && meta.have_ranges[0].1 >= meta.file_len;
            let refresher = (!complete).then(|| make_cdn_refresher(resolved.clone()));
            let writer = (!complete)
                .then(|| resume_cache::open_writer(&uri, meta.file_len, meta.source.clone(), meta.track_json.clone()))
                .flatten();

            let opened = remote::open_disk(
                &entry.audio_path,
                meta.file_len,
                meta.have_ranges,
                Some(resolved.mime().into()),
                refresher,
                writer,
            )
            .ok()?;

            let mut decrypted = Decrypted::new(opened.reader, key, header_len);
            let rg = replay_gain.or_else(|| {
                if resolved.is_vorbis() {
                    decrypted.replay_gain()
                } else {
                    None
                }
            });

            Some(OpenedAudio {
                uri,
                input: AudioInput::Spotify {
                    reader: decrypted,
                    mime: resolved.mime(),
                },
                handle: opened.handle,
                header_len,
                duration_ms,
                replay_gain: rg,
                track_json: meta.track_json,
                spotify_file: Some((file, format)),
                kbps: resolved.kbps(),
                from_cache: true,
                resume_source: None,
            })
        }
        ResumeSource::External {
            url,
            duration_ms,
            content_type,
        } => {
            let complete = meta.have_ranges.len() == 1
                && meta.have_ranges[0].0 == 0
                && meta.have_ranges[0].1 >= meta.file_len;
            let refresher: Option<UrlRefresher> = (!complete).then(|| {
                let u = url.clone();
                let r: UrlRefresher = Arc::new(move || {
                    let u = u.clone();
                    Box::pin(async move { Ok(vec![u]) })
                });
                r
            });
            let writer = (!complete)
                .then(|| resume_cache::open_writer(&uri, meta.file_len, meta.source.clone(), meta.track_json.clone()))
                .flatten();
            let opened = remote::open_disk(
                &entry.audio_path,
                meta.file_len,
                meta.have_ranges,
                content_type.clone(),
                refresher,
                writer,
            )
            .ok()?;
            Some(OpenedAudio {
                uri,
                input: AudioInput::Plain {
                    reader: PlainSource::new(opened.reader),
                    mime: content_type,
                },
                handle: opened.handle,
                header_len: 0,
                duration_ms,
                replay_gain: None,
                track_json: meta.track_json,
                spotify_file: None,
                kbps: 128,
                from_cache: true,
                resume_source: None,
            })
        }
    }
}

/// Resolve and open a Spotify track or episode online (with parallel CDN + key
/// fetches, 401 token refresh retry, and multi-mirror failover).
pub async fn open_online(
    uri: &str,
    kbps: u32,
    high_priority: bool,
    save_to_resume_cache: bool,
) -> Result<OpenedAudio, NativeError> {
    let uri = canonical_uri(uri);
    let mut bearer = token::bearer().await?;
    let endpoints = spclient::endpoints().await?;

    if is_episode_uri(&uri) {
        let (ep_audio, episode_json) = match resolve_episode(&bearer, &uri, kbps).await {
            Ok(v) => v,
            Err(e) if e.is_auth() => {
                bearer = token::refresh_bearer().await?;
                resolve_episode(&bearer, &uri, kbps).await?
            }
            Err(e) => return Err(e),
        };
        match ep_audio {
            EpisodeAudio::Spotify(resolved) => {
                open_spotify_resolved(
                    &uri,
                    bearer,
                    &endpoints,
                    resolved,
                    episode_json,
                    high_priority,
                    save_to_resume_cache,
                )
                .await
            }
            EpisodeAudio::External { url, duration_ms } => {
                let opened = remote::open_urls(
                    std::slice::from_ref(&url),
                    None,
                    0,
                    None,
                    None,
                )
                .await?;
                let mime = opened
                    .content_type
                    .as_deref()
                    .map(|m| m.split(';').next().unwrap_or_default().trim().to_string())
                    .filter(|m| m.starts_with("audio/"));
                let source = ResumeSource::External {
                    url,
                    duration_ms,
                    content_type: mime.clone(),
                };
                if save_to_resume_cache {
                    if let Some(w) = resume_cache::open_writer(
                        &uri,
                        opened.len,
                        source.clone(),
                        episode_json.clone(),
                    ) {
                        opened.handle.attach_resume_writer(w);
                    }
                }
                Ok(OpenedAudio {
                    uri,
                    input: AudioInput::Plain {
                        reader: PlainSource::new(opened.reader),
                        mime,
                    },
                    handle: opened.handle,
                    header_len: 0,
                    duration_ms,
                    replay_gain: None,
                    track_json: episode_json,
                    spotify_file: None,
                    kbps: 128,
                    from_cache: false,
                    resume_source: Some(source),
                })
            }
        }
    } else {
        let (resolved, track_json) = match resolve_track(&bearer, &uri, kbps).await {
            Ok(v) => v,
            Err(e) if e.is_auth() => {
                bearer = token::refresh_bearer().await?;
                resolve_track(&bearer, &uri, kbps).await?
            }
            Err(e) => return Err(e),
        };
        open_spotify_resolved(
            &uri,
            bearer,
            &endpoints,
            resolved,
            track_json,
            high_priority,
            save_to_resume_cache,
        )
        .await
    }
}

async fn open_spotify_resolved(
    uri: &str,
    mut bearer: Bearer,
    endpoints: &Endpoints,
    resolved: Resolved,
    track_json: Option<String>,
    high_priority: bool,
    save_to_resume_cache: bool,
) -> Result<OpenedAudio, NativeError> {
    let (mut urls_res, mut key_res) = tokio::join!(
        cdn_urls(&bearer, &resolved),
        audio_key(&bearer, endpoints, &resolved, high_priority),
    );

    // If either failed with auth error, refresh the bearer once and retry.
    if urls_res.as_ref().is_err_and(NativeError::is_auth)
        || key_res.as_ref().is_err_and(NativeError::is_auth)
    {
        bearer = token::refresh_bearer().await?;
        let (u2, k2) = tokio::join!(
            cdn_urls(&bearer, &resolved),
            audio_key(&bearer, endpoints, &resolved, high_priority),
        );
        urls_res = u2;
        key_res = k2;
    }

    let urls = urls_res?;
    let key = match key_res {
        Ok(k) => k,
        Err(e) if e.is_transient() => {
            // One extra retry on transient AP key glitch (never unkeyed!).
            audio_key(&bearer, endpoints, &resolved, high_priority).await?
        }
        Err(e) => return Err(e),
    };

    let header_len = resolved.header_len();
    let refresher = make_cdn_refresher(resolved.clone());
    let opened = remote::open_urls(&urls, None, header_len, Some(refresher), None).await?;
    let mut reader = Decrypted::new(opened.reader, key, header_len);
    let replay_gain = if resolved.is_vorbis() {
        reader.replay_gain()
    } else {
        None
    };

    let resume_source = ResumeSource::Spotify {
        track_hex: resolved.track_hex(),
        file_hex: resolved.file_hex(),
        format: resolved.format,
        duration_ms: resolved.duration_ms,
        key_hex: hex_encode(&key),
        replay_gain,
    };

    if save_to_resume_cache {
        if let Some(writer) = resume_cache::open_writer(
            uri,
            opened.len,
            resume_source.clone(),
            track_json.clone(),
        ) {
            opened.handle.attach_resume_writer(writer);
        }
    }

    Ok(OpenedAudio {
        uri: uri.to_string(),
        input: AudioInput::Spotify {
            reader,
            mime: resolved.mime(),
        },
        handle: opened.handle,
        header_len,
        duration_ms: resolved.duration_ms,
        replay_gain,
        track_json,
        spotify_file: Some((resolved.file, resolved.format)),
        kbps: resolved.kbps(),
        from_cache: false,
        resume_source: Some(resume_source),
    })
}

/// Plain (unencrypted) `RemoteFile` wrapper implementing `symphonia::core::io::MediaSource`.
pub struct PlainSource {
    file: RemoteFile,
}

impl PlainSource {
    pub fn new(file: RemoteFile) -> Self {
        Self { file }
    }

    pub fn len(&self) -> u64 {
        self.file.len()
    }

    pub fn is_empty(&self) -> bool {
        self.file.is_empty()
    }
}

impl Read for PlainSource {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.file.read(buf)
    }
}

impl Seek for PlainSource {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        self.file.seek(to)
    }
}

impl MediaSource for PlainSource {
    fn is_seekable(&self) -> bool {
        true
    }

    fn byte_len(&self) -> Option<u64> {
        Some(self.file.len())
    }
}

/// AES-128-CTR on-the-fly decrypted Spotify stream with Spotify's 0xa7 header hidden.
pub struct Decrypted {
    file: RemoteFile,
    cipher: Cipher,
    header: u64,
    pos: u64,
}

impl Decrypted {
    pub fn new(file: RemoteFile, key: [u8; 16], header: u64) -> Self {
        let mut d = Self {
            file,
            cipher: Cipher::new(&key.into(), &AUDIO_IV.into()),
            header,
            pos: 0,
        };
        let _ = d.seek_raw(header);
        d
    }

    pub fn len(&self) -> u64 {
        self.file.len().saturating_sub(self.header)
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    fn seek_raw(&mut self, at: u64) -> io::Result<()> {
        self.file.seek(SeekFrom::Start(at))?;
        self.cipher.seek(at);
        Ok(())
    }

    fn decrypt(&mut self, buf: &mut [u8]) {
        self.cipher.apply_keystream(buf);
    }

    pub fn replay_gain(&mut self) -> Option<(f32, f32)> {
        self.seek_raw(GAIN_OFFSET).ok()?;
        let mut v = [0u8; 8];
        let read = self.file.read_exact(&mut v);
        if read.is_ok() {
            self.decrypt(&mut v);
        }
        self.seek_raw(self.header + self.pos).ok()?;
        read.ok()?;
        let gain = f32::from_le_bytes(v[..4].try_into().ok()?);
        let peak = f32::from_le_bytes(v[4..].try_into().ok()?);
        (gain.is_finite() && gain.abs() < 40.0).then_some((
            gain,
            if peak.is_finite() && peak > 0.0 {
                peak
            } else {
                1.0
            },
        ))
    }
}

impl Read for Decrypted {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.file.read(buf)?;
        self.decrypt(&mut buf[..n]);
        self.pos += n as u64;
        Ok(n)
    }
}

impl Seek for Decrypted {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        let len = self.len() as i128;
        let next = match to {
            SeekFrom::Start(p) => p as i128,
            SeekFrom::End(d) => len + d as i128,
            SeekFrom::Current(d) => self.pos as i128 + d as i128,
        };
        if next < 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "seek before start",
            ));
        }
        let next = next as u64;
        self.seek_raw(self.header + next)?;
        self.pos = next;
        Ok(next)
    }
}

impl MediaSource for Decrypted {
    fn is_seekable(&self) -> bool {
        true
    }

    fn byte_len(&self) -> Option<u64> {
        Some(self.len())
    }
}

/// Linear ReplayGain multiplier clamped to ±6 dB and peak-limited against clipping.
pub fn normalisation_gain(replay_gain: Option<(f32, f32)>) -> f32 {
    let Some((gain_db, peak)) = replay_gain else {
        return 1.0;
    };
    let mut factor = 10f32.powf(gain_db.clamp(-6.0, 6.0) / 20.0);
    if peak > 0.0 && factor * peak > 1.0 {
        factor = 1.0 / peak;
    }
    factor.clamp(0.5, 2.0)
}

/// Approximate byte offset to prefetch ahead of a seek to `position_ms`.
pub fn byte_for(header: u64, len: u64, duration_ms: u64, position_ms: u32) -> Option<u64> {
    (duration_ms > 0).then(|| {
        let at = (len as u128 * position_ms as u128 / duration_ms as u128) as u64;
        header + at.saturating_sub(64 * 1024)
    })
}

/// Attach a `ResumeWriter` to an `OpenedAudio` that was preloaded earlier.
pub fn activate_resume_cache(opened: &OpenedAudio) {
    if let Some(src) = &opened.resume_source {
        let file_len = opened.handle.len();
        if let Some(writer) =
            resume_cache::open_writer(&opened.uri, file_len, src.clone(), opened.track_json.clone())
        {
            opened.handle.attach_resume_writer(writer);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base62_round_trips() {
        let id = "4uLU6hMCjMI75M1A2tKUQC";
        let g = gid(id).unwrap();
        assert_eq!(base62(&g), id);
        assert_eq!(gid(&format!("spotify:track:{id}")), Some(g));
        assert_eq!(gid("short"), None);
    }

    #[test]
    fn decrypts_from_any_offset() {
        let key = [0x34; 16];
        let mut whole = vec![0x56u8; 64];
        Cipher::new(&key.into(), &AUDIO_IV.into()).apply_keystream(&mut whole);
        let mut part = vec![0x56u8; 45];
        let mut c = Cipher::new(&key.into(), &AUDIO_IV.into());
        c.seek(19u64);
        c.apply_keystream(&mut part);
        assert_eq!(part, whole[19..]);
    }

    #[test]
    fn normalisation_never_clips_the_peak() {
        assert_eq!(normalisation_gain(None), 1.0);
        assert!((normalisation_gain(Some((-6.0, 0.5))) - 0.501).abs() < 0.01);
        assert!((normalisation_gain(Some((6.0, 0.9))) - 1.111).abs() < 0.01);
    }

    #[test]
    fn parses_episode_and_external_fallback() {
        let raw = Msg::new()
            .bytes(1, &[7; 16])
            .varint(7, 2 * 60_000)
            .msg(12, Msg::new().bytes(1, &[1; 20]).varint(2, 0))
            .string(83, " https://cdn.example/ep.mp3 ")
            .into_vec();
        let meta = parse_episode(&raw).unwrap();
        assert_eq!(meta.duration_ms, 60_000);
        assert_eq!(meta.external_url.as_deref(), Some("https://cdn.example/ep.mp3"));
        match episode_path(&meta, [9; 16], 160) {
            Some(EpisodeAudio::Spotify(r)) => assert_eq!(r.format, 0),
            other => panic!("expected spotify audio, got {other:?}"),
        }
    }
}
