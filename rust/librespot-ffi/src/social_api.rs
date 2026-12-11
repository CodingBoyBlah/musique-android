//! Blends, special playlist formats and user profiles: the spclient calls the official clients make.
//!
//! - Blend members and who each song was picked for live on the playlist4 list itself
//!   (`format == "blend"`, `blend.userinfo-<user>.*` list attributes, `multiUserAttribution*` item
//!   attributes). The same list attributes carry the format data of other personalised lists
//!   (daylist, Daily Mix, ...), so one call serves every special playlist header.
//! - Invites: `/blend-invitation/v1/generate`, `/v3/view-invitation/{id}`, `/v2/join/{id}`.
//! - Profiles: `/user-profile-view/v3/profile/{user}` (+ `/followers`, `/following`).
//! - Editing your profile: `/identity/v3/user/username/{user}` (protobuf name update) and
//!   `image-upload.spotify.com/v4/user-profile` then `/identity/v3/profile-image/{user}/{token}`.
use crate::{
    collection_session::{self, CollectionSession},
    native_request,
};
use http::Method;
use librespot_core::{Error, Session};
use librespot_protocol::playlist4_external::SelectedListContent;
use protobuf::Message;
use serde_json::{Map, Value, json};

fn identity(session: &Session) -> Result<CollectionSession, Error> {
    collection_session::identity(session)
}

fn user_component(user: &str) -> Result<String, Error> {
    let user = user.trim().trim_start_matches("spotify:user:");
    if user.is_empty() {
        return Err(Error::invalid_argument("missing user"));
    }
    Ok(native_request::component(user))
}

async fn get_json(session: &Session, endpoint: &str) -> Result<Value, Error> {
    let expected = identity(session)?;
    let raw = native_request::request(
        session,
        &expected,
        Method::GET,
        endpoint,
        "application/json",
        &[],
    )
    .await?;
    Ok(serde_json::from_slice(&raw)?)
}

// ---------------------------------------------------------------------------------------------
// Special playlists (blend, daylist, mixes)

fn attrs_map(attrs: impl Iterator<Item = (String, String)>) -> Map<String, Value> {
    attrs.map(|(k, v)| (k, Value::String(v))).collect()
}

/// Members in the order Spotify lists them: `blend.userinfo-<user>.{username,name,profileimage}`.
fn blend_members(attrs: &[(String, String)]) -> Vec<Value> {
    let mut order: Vec<String> = Vec::new();
    let mut members: std::collections::HashMap<String, Map<String, Value>> = Default::default();
    for (key, value) in attrs {
        let Some(rest) = key.strip_prefix("blend.userinfo-") else { continue };
        let Some((user, field)) = rest.rsplit_once('.') else { continue };
        if user.is_empty() {
            continue;
        }
        let entry = members.entry(user.to_string()).or_insert_with(|| {
            order.push(user.to_string());
            let mut m = Map::new();
            m.insert("username".into(), json!(user));
            m
        });
        let value = value.trim();
        if value.is_empty() {
            continue;
        }
        match field {
            "name" => {
                entry.insert("name".into(), json!(value));
            }
            "profileimage" => {
                entry.insert("imageUrl".into(), json!(value));
            }
            _ => {}
        }
    }
    order
        .into_iter()
        .filter_map(|user| members.remove(&user).map(Value::Object))
        .collect()
}

/// Who a blend song was picked for: `multiUserAttributionMetadata` JSON, else the comma list in
/// `multiUserAttributionUsernamesV2`. Never `added_by`, which is always the viewer.
fn item_users(attrs: &[(String, String)]) -> Vec<String> {
    if let Some((_, raw)) = attrs.iter().find(|(k, _)| k == "multiUserAttributionMetadata") {
        if let Ok(v) = serde_json::from_str::<Value>(raw) {
            let users: Vec<String> = v["attributed_users"]
                .as_array()
                .map(|a| {
                    a.iter()
                        .filter_map(|u| u["username"].as_str())
                        .filter(|u| !u.is_empty())
                        .map(str::to_string)
                        .collect()
                })
                .unwrap_or_default();
            if !users.is_empty() {
                return users;
            }
        }
    }
    attrs
        .iter()
        .find(|(k, _)| k == "multiUserAttributionUsernamesV2" || k == "multiUserAttributionUsernames")
        .map(|(_, v)| {
            v.split(',')
                .map(str::trim)
                .filter(|u| !u.is_empty())
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default()
}

/// Taste match only when Spotify ships it on the list (a 0..100 number under a taste/match key).
fn taste_match(attrs: &[(String, String)]) -> Option<u32> {
    attrs.iter().find_map(|(k, v)| {
        let key = k.to_ascii_lowercase();
        if !(key.contains("taste") || key.contains("match_score") || key.contains("matchscore")) {
            return None;
        }
        let number: f64 = v.trim().trim_end_matches('%').parse().ok()?;
        let percent = if number <= 1.0 { number * 100.0 } else { number };
        (0.0..=100.0).contains(&percent).then(|| percent.round() as u32)
    })
}

/// `{ format, attributes, owner, members, tasteMatch, contributors: { trackUri: [user] } }`.
pub async fn playlist_format(session: &Session, id: &str) -> Result<String, Error> {
    let id = crate::playlist_api::playlist_id(id)?;
    let expected = identity(session)?;
    let endpoint = format!(
        "/playlist/v2/playlist/{id}?from=0&length=1000&decorate=attributes,owner,length"
    );
    let raw = native_request::request(
        session,
        &expected,
        Method::GET,
        &endpoint,
        "application/x-protobuf",
        &[],
    )
    .await?;
    let list = SelectedListContent::parse_from_bytes(&raw)?;
    let attributes = list.attributes.as_ref();
    let format = attributes.map(|a| a.format().to_string()).unwrap_or_default();
    let list_attrs: Vec<(String, String)> = attributes
        .map(|a| {
            a.format_attributes
                .iter()
                .map(|f| (f.key().to_string(), f.value().to_string()))
                .collect()
        })
        .unwrap_or_default();

    let is_blend = format.to_ascii_lowercase().contains("blend");
    let mut contributors = Map::new();
    if is_blend {
        if let Some(contents) = list.contents.as_ref() {
            for item in &contents.items {
                let Some(ia) = item.attributes.as_ref() else { continue };
                let attrs: Vec<(String, String)> = ia
                    .format_attributes
                    .iter()
                    .map(|f| (f.key().to_string(), f.value().to_string()))
                    .collect();
                let users = item_users(&attrs);
                if !users.is_empty() {
                    contributors.insert(item.uri().to_string(), json!(users));
                }
            }
        }
    }

    Ok(json!({
        "format": format,
        "name": attributes.map(|a| a.name().to_string()).unwrap_or_default(),
        "owner": list.owner_username(),
        "attributes": attrs_map(list_attrs.iter().cloned()),
        "members": if is_blend { blend_members(&list_attrs) } else { Vec::new() },
        "tasteMatch": if is_blend { taste_match(&list_attrs) } else { None },
        "contributors": contributors,
    })
    .to_string())
}

// ---------------------------------------------------------------------------------------------
// Blend invitations

/// A new invite link (`{ "invite": "https://..." }` from Spotify), shared to one friend.
pub async fn blend_invite(session: &Session) -> Result<String, Error> {
    let expected = identity(session)?;
    let raw = native_request::request(
        session,
        &expected,
        Method::POST,
        "/blend-invitation/v1/generate",
        "application/json",
        &[],
    )
    .await?;
    let reply: Value = serde_json::from_slice(&raw)?;
    reply["invite"]
        .as_str()
        .filter(|link| !link.is_empty())
        .map(str::to_owned)
        .ok_or_else(|| Error::data_loss("Spotify did not create a Blend invite"))
}

/// Raw invitation page JSON: `page_type`, `title`, `subtitle`, `button_text`, `footnote`,
/// `members`, `recipient`, `members_title`, `playlist_uri`.
pub async fn view_blend_invitation(session: &Session, invitation: &str) -> Result<String, Error> {
    let endpoint = format!(
        "/blend-invitation/v3/view-invitation/{}",
        native_request::component(invitation.trim())
    );
    Ok(get_json(session, &endpoint).await?.to_string())
}

/// Joins (creating the Blend when needed). Returns the Blend's playlist URI.
pub async fn join_blend(session: &Session, invitation: &str) -> Result<String, Error> {
    let expected = identity(session)?;
    let endpoint = format!(
        "/blend-invitation/v2/join/{}",
        native_request::component(invitation.trim())
    );
    let raw = native_request::request_guarded(
        session,
        &expected,
        Method::PUT,
        &endpoint,
        "application/json",
        &[],
        true,
        || Ok(()),
    )
    .await?;
    let reply: Value = serde_json::from_slice(&raw)?;
    reply["playlist_uri"]
        .as_str()
        .filter(|uri| !uri.is_empty())
        .map(str::to_owned)
        .ok_or_else(|| Error::data_loss("Spotify did not return the Blend"))
}

// ---------------------------------------------------------------------------------------------
// Playlist collaborators (fetchPlaylist members)

fn best_avatar_url(sources: Option<&Value>) -> Option<String> {
    let list = sources?.as_array()?;
    let mut best: Option<(i64, &str)> = None;
    for src in list {
        let Some(url) = src.get("url").and_then(Value::as_str).filter(|u| !u.is_empty()) else {
            continue;
        };
        let width = src.get("width").and_then(Value::as_i64).unwrap_or(0);
        let replace = match best {
            None => true,
            Some((cur_w, _)) => {
                let in_sweet_spot = (200..=700).contains(&width);
                let cur_in_sweet_spot = (200..=700).contains(&cur_w);
                (in_sweet_spot && !cur_in_sweet_spot)
                    || (in_sweet_spot == cur_in_sweet_spot && width > cur_w)
            }
        };
        if replace {
            best = Some((width, url));
        }
    }
    best.map(|(_, url)| url.to_owned())
}

fn member_entry(user: &Value, is_owner: bool) -> Option<Value> {
    let username = user
        .get("username")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .or_else(|| {
            user.get("uri")
                .and_then(Value::as_str)
                .and_then(|u| u.strip_prefix("spotify:user:"))
                .filter(|s| !s.is_empty())
        })?;
    let name = user
        .get("name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let image_url = best_avatar_url(user.pointer("/avatarImage/sources"));
    let mut map = Map::new();
    map.insert("username".into(), json!(username));
    if let Some(name) = name {
        map.insert("name".into(), json!(name));
    }
    if let Some(url) = image_url {
        map.insert("imageUrl".into(), json!(url));
    }
    map.insert("isOwner".into(), json!(is_owner));
    Some(Value::Object(map))
}

fn parse_playlist_members(playlist_v2: &Value) -> Vec<Value> {
    let mut out = Vec::new();
    let mut seen = std::collections::HashSet::new();

    if let Some(owner_data) = playlist_v2.pointer("/ownerV2/data") {
        if let Some(entry) = member_entry(owner_data, true) {
            if let Some(username) = entry.get("username").and_then(Value::as_str) {
                seen.insert(username.to_owned());
                out.push(entry);
            }
        }
    }

    if let Some(items) = playlist_v2.pointer("/members/items").and_then(Value::as_array) {
        for item in items {
            let level = item
                .get("permissionLevel")
                .and_then(Value::as_str)
                .unwrap_or("");
            if matches!(level, "VIEWER" | "BLOCKED") {
                continue;
            }
            let is_owner = item.get("isOwner").and_then(Value::as_bool) == Some(true)
                || level == "OWNER";
            let Some(user_data) = item.pointer("/user/data") else { continue };
            let Some(entry) = member_entry(user_data, is_owner) else { continue };
            let Some(username) = entry.get("username").and_then(Value::as_str) else { continue };
            if seen.insert(username.to_owned()) {
                out.push(entry);
            }
        }
    }

    out
}

/// JSON array of `{ username, name?, imageUrl?, isOwner }` from Pathfinder `fetchPlaylist`.
pub async fn playlist_members(session: &Session, id: &str) -> Result<String, Error> {
    let id = crate::playlist_api::playlist_id(id)?;
    let expected = identity(session)?;
    let uri = format!("spotify:playlist:{id}");
    let data = crate::pathfinder::query(
        session,
        &expected,
        "fetchPlaylist",
        json!({
            "uri": uri,
            "offset": 0,
            "limit": 1,
            "enableWatchFeedEntrypoint": false,
        }),
    )
    .await?;
    let playlist = data
        .pointer("/data/playlistV2")
        .or_else(|| data.pointer("/playlistV2"))
        .ok_or_else(|| Error::not_found("playlist not in fetchPlaylist"))?;
    Ok(Value::Array(parse_playlist_members(playlist)).to_string())
}

// ---------------------------------------------------------------------------------------------
// Profiles

/// Raw `user-profile-view` JSON; `user` empty means the signed-in account.
pub async fn profile_view(session: &Session, user: &str) -> Result<String, Error> {
    let user = if user.trim().is_empty() { session.username() } else { user.to_string() };
    let endpoint = format!(
        "/user-profile-view/v3/profile/{}?playlist_limit=50&artist_limit=50&episode_limit=10&market=from_token",
        user_component(&user)?
    );
    Ok(get_json(session, &endpoint).await?.to_string())
}

/// `{ "profiles": [...] }` for `which` = followers / following.
pub async fn follow_list(session: &Session, user: &str, following: bool) -> Result<String, Error> {
    let user = if user.trim().is_empty() { session.username() } else { user.to_string() };
    let which = if following { "following" } else { "followers" };
    let endpoint = format!(
        "/user-profile-view/v3/profile/{}/{which}?market=from_token",
        user_component(&user)?
    );
    let value = get_json(session, &endpoint).await?;
    Ok(json!({ "profiles": value.get("profiles").cloned().unwrap_or(json!([])) }).to_string())
}

fn varint(out: &mut Vec<u8>, mut value: usize) {
    while value >= 0x80 {
        out.push((value as u8) | 0x80);
        value >>= 7;
    }
    out.push(value as u8);
}

fn field(out: &mut Vec<u8>, tag: u8, bytes: &[u8]) {
    out.push(tag);
    varint(out, bytes.len());
    out.extend_from_slice(bytes);
}

/// `UpdateRequest { mask: FieldMask { paths: ["name"] }, user_profile: { name: StringValue } }`.
fn name_update(name: &str) -> Vec<u8> {
    let mut mask = Vec::new();
    field(&mut mask, 0x0A, b"name");
    let mut value = Vec::new();
    field(&mut value, 0x0A, name.as_bytes());
    let mut profile = Vec::new();
    field(&mut profile, 0x12, &value);
    let mut out = Vec::new();
    field(&mut out, 0x0A, &mask);
    field(&mut out, 0x12, &profile);
    out
}

pub async fn set_display_name(session: &Session, name: &str) -> Result<(), Error> {
    let name = name.trim();
    if name.is_empty() || name.chars().count() > 32 {
        return Err(Error::invalid_argument("a name needs 1 to 32 characters"));
    }
    let expected = identity(session)?;
    let endpoint = format!("/identity/v3/user/username/{}", user_component(&expected.account_id)?);
    native_request::request_guarded(
        session,
        &expected,
        Method::POST,
        &endpoint,
        "application/x-protobuf",
        &name_update(name),
        true,
        || Ok(()),
    )
    .await?;
    Ok(())
}

const PROFILE_IMAGE_UPLOAD: &str = "https://image-upload.spotify.com/v4/user-profile";

async fn upload_profile_image(
    session: &Session,
    expected: &CollectionSession,
    jpeg: &[u8],
) -> Result<String, Error> {
    let raw = crate::sync_request::paced(|| async {
        collection_session::ensure_current(expected)?;
        let token = session.login5().auth_token().await?;
        let client_token = session.spclient().client_token().await?;
        let request = http::Request::builder()
            .method(Method::POST)
            .uri(PROFILE_IMAGE_UPLOAD)
            .header("accept", "application/json")
            .header("content-type", "image/jpeg")
            .header(
                "authorization",
                format!("{} {}", token.token_type, token.access_token),
            )
            .header(librespot_core::spclient::CLIENT_TOKEN, client_token)
            .header("app-platform", "WebPlayer")
            .body(bytes::Bytes::copy_from_slice(jpeg))?;
        let response = tokio::time::timeout(
            std::time::Duration::from_secs(60),
            session.http_client().request_body_once(request),
        )
        .await
        .map_err(|_| Error::deadline_exceeded("image upload timed out"))??;
        collection_session::ensure_current(expected)?;
        Ok(response.to_vec())
    })
    .await?;
    let reply: Value = serde_json::from_slice(&raw)?;
    reply["uploadToken"]
        .as_str()
        .filter(|token| !token.is_empty())
        .map(str::to_owned)
        .ok_or_else(|| Error::data_loss("Spotify did not accept the image"))
}

/// Uploads a JPEG (at least 300x300, under 10 MB) and makes it the profile picture.
pub async fn set_profile_image(session: &Session, jpeg: &[u8]) -> Result<(), Error> {
    if jpeg.is_empty() || jpeg.len() > 10 * 1024 * 1024 {
        return Err(Error::invalid_argument("the photo must be under 10 MB"));
    }
    let expected = identity(session)?;
    let token = upload_profile_image(session, &expected, jpeg).await?;
    let endpoint = format!(
        "/identity/v3/profile-image/{}/{}",
        user_component(&expected.account_id)?,
        native_request::component(&token)
    );
    native_request::request_guarded(
        session,
        &expected,
        Method::POST,
        &endpoint,
        "application/json",
        &[],
        true,
        || Ok(()),
    )
    .await?;
    Ok(())
}

pub async fn remove_profile_image(session: &Session) -> Result<(), Error> {
    let expected = identity(session)?;
    let endpoint = format!("/identity/v3/profile-image/{}", user_component(&expected.account_id)?);
    native_request::request(
        session,
        &expected,
        Method::DELETE,
        &endpoint,
        "application/json",
        &[],
    )
    .await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn kv(k: &str, v: &str) -> (String, String) {
        (k.to_string(), v.to_string())
    }

    #[test]
    fn reads_members_and_attribution() {
        let list = vec![
            kv("blend.userinfo-me.username", "me"),
            kv("blend.userinfo-me.name", "anshuman"),
            kv("blend.userinfo-me.profileimage", "https://i.scdn.co/image/a"),
            kv("blend.userinfo-31x.username", "31x"),
            kv("blend.userinfo-31x.name", "tharun"),
        ];
        let members = blend_members(&list);
        assert_eq!(members.len(), 2);
        assert_eq!(members[0]["name"], "anshuman");
        assert_eq!(members[1]["username"], "31x");
        assert!(members[1].get("imageUrl").is_none());

        let item = vec![kv(
            "multiUserAttributionMetadata",
            r#"{"attributed_users":[{"username":"31x"},{"username":"me"}]}"#,
        )];
        assert_eq!(item_users(&item), vec!["31x", "me"]);
        assert_eq!(item_users(&[kv("multiUserAttributionUsernamesV2", "me, 31x")]), vec!["me", "31x"]);
    }

    #[test]
    fn encodes_name_update() {
        assert_eq!(
            name_update("Al"),
            vec![0x0A, 0x06, 0x0A, 0x04, b'n', b'a', b'm', b'e', 0x12, 0x06, 0x12, 0x04, 0x0A, 0x02, b'A', b'l']
        );
    }

    #[test]
    fn taste_match_only_when_numeric() {
        assert_eq!(taste_match(&[kv("blend.tasteMatch", "87")]), Some(87));
        assert_eq!(taste_match(&[kv("blend.tasteMatch", "0.42")]), Some(42));
        assert_eq!(taste_match(&[kv("other", "87")]), None);
    }

    #[test]
    fn parses_playlist_owner_and_collaborators_from_fetch_playlist() {
        let playlist_v2 = json!({
            "ownerV2": {
                "data": {
                    "username": "alice",
                    "name": "Alice",
                    "avatarImage": {
                        "sources": [
                            { "url": "https://i.scdn.co/image/small", "width": 64 },
                            { "url": "https://i.scdn.co/image/med", "width": 300 }
                        ]
                    }
                }
            },
            "members": {
                "items": [
                    {
                        "isOwner": true,
                        "permissionLevel": "OWNER",
                        "user": { "data": { "username": "alice", "name": "Alice" } }
                    },
                    {
                        "isOwner": false,
                        "permissionLevel": "CONTRIBUTOR",
                        "user": { "data": { "username": "bob", "name": "Bob" } }
                    },
                    {
                        "isOwner": false,
                        "permissionLevel": "VIEWER",
                        "user": { "data": { "username": "viewer", "name": "Viewer" } }
                    }
                ]
            }
        });
        let members = parse_playlist_members(&playlist_v2);
        assert_eq!(members.len(), 2);
        assert_eq!(members[0]["username"], "alice");
        assert_eq!(members[0]["isOwner"], true);
        assert_eq!(members[0]["imageUrl"], "https://i.scdn.co/image/med");
        assert_eq!(members[1]["username"], "bob");
        assert_eq!(members[1]["isOwner"], false);
        assert!(members[1].get("imageUrl").is_none());
    }
}
