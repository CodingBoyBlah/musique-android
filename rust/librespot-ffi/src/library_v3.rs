//! Your Library as the official clients load it: one `libraryV3` Pathfinder page (filters, sort,
//! text filter, folders, pins, Liked Songs and Your Episodes), plus pinning and Spotify's own
//! playlist folders, which live as start-group / end-group markers in the rootlist.
use crate::{collection_session, pathfinder, playlist_api};
use librespot_core::{Error, Session};
use librespot_protocol::playlist4_external::{Add, Mov, Op, Rem, SelectedListContent, op::Kind};
use protobuf::MessageField;
use serde_json::{Value, json};

const MAX_LIMIT: u32 = 200;

/// One `libraryV3` page. Returns `me.libraryV3` as JSON (the LibraryPage or its error typename).
pub async fn page(
    session: &Session,
    filters: &[String],
    order: Option<&str>,
    text_filter: &str,
    folder_uri: Option<&str>,
    offset: u32,
    limit: u32,
) -> Result<String, Error> {
    if filters.len() > 4 || filters.iter().any(|f| f.len() > 64 || f.chars().any(char::is_control)) {
        return Err(Error::invalid_argument("bad library filter"));
    }
    if let Some(uri) = folder_uri {
        folder_id(uri)?;
    }
    let text = text_filter.trim();
    let flatten = !text.is_empty();
    let variables = json!({
        "filters": filters,
        "order": order.filter(|o| !o.is_empty()),
        "textFilter": text,
        "features": ["LIKED_SONGS", "YOUR_EPISODES_V2", "PRERELEASES", "PRERELEASES_V2", "EVENTS"],
        "limit": limit.clamp(1, MAX_LIMIT),
        "offset": offset,
        "flatten": flatten,
        "expandedFolders": [],
        "folderUri": folder_uri,
        "includeFoldersWhenFlattening": true,
    });
    let expected = collection_session::identity(session)?;
    let data = pathfinder::query(session, &expected, "libraryV3", variables).await?;
    let library = data
        .pointer("/me/libraryV3")
        .filter(|value| !value.is_null())
        .ok_or_else(|| Error::data_loss("Spotify returned no library page"))?;
    serde_json::to_string(library).map_err(Error::internal)
}

/// Check membership against the full playlist, including tracks past its first page.
pub async fn playlist_contents(
    session: &Session,
    id: &str,
    track_uris: &[String],
) -> Result<String, Error> {
    let id = playlist_api::playlist_id(id)?;
    let expected = collection_session::identity(session)?;
    let path = format!("/playlist/v2/playlist/{id}");
    let playlist = playlist_api::snapshot(session, &expected, &path).await?;
    let wanted: std::collections::HashSet<_> = track_uris.iter().map(String::as_str).collect();
    let matching: std::collections::HashSet<_> = playlist
        .contents
        .items
        .iter()
        .map(|item| item.uri())
        .filter(|uri| wanted.contains(uri))
        .collect();
    Ok(json!({ "length": playlist.length(), "matchingUris": matching }).to_string())
}

/// Pin or unpin a library item (up to Spotify's limit, usually 4). Returns the mutation's JSON,
/// e.g. `{"pinResult":"SUCCESSFUL"}` or `{"pinResult":"FAILED_ITEM_LIMIT_REACHED","pinLimit":4}`.
pub async fn set_pinned(session: &Session, uri: &str, pinned: bool) -> Result<String, Error> {
    if !uri.starts_with("spotify:") || uri.len() > 200 || uri.chars().any(char::is_control) {
        return Err(Error::invalid_argument("expected a Spotify uri"));
    }
    let expected = collection_session::identity(session)?;
    let operation = if pinned { "pinLibraryItem" } else { "unpinLibraryItem" };
    let uri = pinnable_uri(uri, &expected.account_id);
    let data = pathfinder::query(session, &expected, operation, json!({"pinnableItemUri": uri})).await?;
    let result = data
        .as_object()
        .and_then(|object| object.values().next())
        .cloned()
        .unwrap_or(Value::Null);
    serde_json::to_string(&result).map_err(Error::internal)
}

/// Liked Songs and Your Episodes are pinned by their user-scoped collection uris, as the web player does.
fn pinnable_uri(uri: &str, username: &str) -> String {
    match uri {
        "spotify:collection:tracks" => format!("spotify:user:{username}:collection"),
        "spotify:collection:your-episodes" => format!("spotify:user:{username}:collection:your-episodes"),
        "spotify:collection:local-files" => "spotify:local-files".to_owned(),
        other => other.to_owned(),
    }
}

/// The folder id from `spotify:user:<name>:folder:<id>` (libraryV3) or a bare id.
fn folder_id(uri: &str) -> Result<&str, Error> {
    let id = uri.rsplit_once(":folder:").map(|(_, id)| id).unwrap_or(uri);
    if id.is_empty() || id.len() > 64 || !id.bytes().all(|b| b.is_ascii_alphanumeric()) {
        return Err(Error::invalid_argument("expected a Spotify folder uri"));
    }
    Ok(id)
}

/// Rootlist folder names are form-encoded (`+` for spaces).
fn encode_name(name: &str) -> String {
    let mut out = String::new();
    for byte in name.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'*' => out.push(byte as char),
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

fn start_uri(id: &str, name: &str) -> String {
    format!("spotify:start-group:{id}:{}", encode_name(name))
}

fn end_uri(id: &str) -> String {
    format!("spotify:end-group:{id}")
}

fn uris(content: &SelectedListContent) -> Vec<&str> {
    content.contents.items.iter().map(|item| item.uri()).collect()
}

/// Index of the folder's start marker and its matching end marker.
fn folder_span(items: &[&str], id: &str) -> Result<(usize, usize), Error> {
    let start_prefix = format!("spotify:start-group:{id}:");
    let start = items
        .iter()
        .position(|uri| uri.starts_with(&start_prefix) || *uri == format!("spotify:start-group:{id}"))
        .ok_or_else(|| Error::failed_precondition("folder is not in your library"))?;
    let end_marker = end_uri(id);
    let end = items[start..]
        .iter()
        .position(|uri| *uri == end_marker)
        .map(|offset| start + offset)
        .ok_or_else(|| Error::data_loss("folder has no end marker"))?;
    Ok((start, end))
}

/// The span an item occupies: one row for a playlist, start..=end for a folder.
fn item_span(items: &[&str], uri: &str) -> Result<(usize, usize), Error> {
    if uri.contains(":folder:") {
        return folder_span(items, folder_id(uri)?);
    }
    let wanted = playlist_api::playlist_uri(uri)?;
    let index = items
        .iter()
        .position(|item| playlist_api::playlist_uri(item).ok().as_deref() == Some(wanted.as_str()))
        .ok_or_else(|| Error::failed_precondition("playlist is not in your library"))?;
    Ok((index, index))
}

fn add_at(index: usize, uris: &[String]) -> Op {
    let mut add = Add::new();
    add.items = uris.iter().map(|uri| playlist_api::item(uri)).collect();
    add.set_from_index(index as i32);
    let mut op = Op::new();
    op.set_kind(Kind::ADD);
    op.add = MessageField::some(add);
    op
}

fn rem_at(index: usize, length: usize) -> Op {
    let mut rem = Rem::new();
    rem.set_from_index(index as i32);
    rem.set_length(length as i32);
    let mut op = Op::new();
    op.set_kind(Kind::REM);
    op.rem = MessageField::some(rem);
    op
}

/// `to` is the insertion point in the list as it was before the move.
fn mov(from: usize, length: usize, to: usize) -> Op {
    let mut mov = Mov::new();
    mov.set_from_index(from as i32);
    mov.set_length(length as i32);
    mov.set_to_index(to as i32);
    let mut op = Op::new();
    op.set_kind(Kind::MOV);
    op.mov = MessageField::some(mov);
    op
}

async fn rootlist(session: &Session) -> Result<(collection_session::CollectionSession, String, SelectedListContent), Error> {
    let expected = collection_session::identity(session)?;
    let path = playlist_api::rootlist_path(&expected);
    let content = playlist_api::snapshot(session, &expected, &path).await?;
    Ok((expected, path, content))
}

fn checked_name(name: &str) -> Result<&str, Error> {
    let name = name.trim();
    if name.is_empty() || name.len() > 200 || name.chars().any(char::is_control) {
        return Err(Error::invalid_argument("a folder needs a name"));
    }
    Ok(name)
}

/// Creates an empty folder at the top of Your Library. Returns its `spotify:user:..:folder:..` uri.
pub async fn create_folder(session: &Session, name: &str) -> Result<String, Error> {
    let name = checked_name(name)?;
    let id = format!("{:016x}", rand::random::<u64>());
    let (expected, path, content) = rootlist(session).await?;
    let ops = vec![add_at(0, &[start_uri(&id, name), end_uri(&id)])];
    playlist_api::edit(session, &expected, &path, &content, ops).await?;
    Ok(format!("spotify:user:{}:folder:{id}", expected.account_id))
}

pub async fn rename_folder(session: &Session, folder_uri: &str, name: &str) -> Result<(), Error> {
    let name = checked_name(name)?;
    let id = folder_id(folder_uri)?.to_owned();
    let (expected, path, content) = rootlist(session).await?;
    let (start, _) = folder_span(&uris(&content), &id)?;
    let ops = vec![rem_at(start, 1), add_at(start, &[start_uri(&id, name)])];
    playlist_api::edit(session, &expected, &path, &content, ops).await
}

/// Removes the folder itself; the playlists and folders inside it stay in Your Library.
pub async fn delete_folder(session: &Session, folder_uri: &str) -> Result<(), Error> {
    let id = folder_id(folder_uri)?.to_owned();
    let (expected, path, content) = rootlist(session).await?;
    let (start, end) = folder_span(&uris(&content), &id)?;
    let ops = vec![rem_at(end, 1), rem_at(start, 1)];
    playlist_api::edit(session, &expected, &path, &content, ops).await
}

/// Moves a playlist or folder to the top of `folder_uri`, or to the top of Your Library when None.
pub async fn move_to_folder(
    session: &Session,
    item_uri: &str,
    folder_uri: Option<&str>,
) -> Result<(), Error> {
    let (expected, path, content) = rootlist(session).await?;
    let items = uris(&content);
    let (from, to_end) = item_span(&items, item_uri)?;
    let target = match folder_uri {
        Some(folder) => {
            let (start, _) = folder_span(&items, folder_id(folder)?)?;
            if (from..=to_end).contains(&start) {
                return Err(Error::invalid_argument("a folder cannot go inside itself"));
            }
            start + 1
        }
        None => 0,
    };
    if target == from {
        return Ok(());
    }
    let ops = vec![mov(from, to_end - from + 1, target)];
    playlist_api::edit(session, &expected, &path, &content, ops).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn folder_ids_and_names_round_trip_the_rootlist_format() {
        assert_eq!(folder_id("spotify:user:me:folder:7d9b3cbe7c0a4f2c").unwrap(), "7d9b3cbe7c0a4f2c");
        assert_eq!(folder_id("7d9b3cbe7c0a4f2c").unwrap(), "7d9b3cbe7c0a4f2c");
        assert!(folder_id("spotify:user:me:folder:../x").is_err());
        assert_eq!(start_uri("ab", "Road trip & more"), "spotify:start-group:ab:Road+trip+%26+more");
    }

    #[test]
    fn spans_cover_whole_folders_and_single_playlists() {
        let id = "4u7EnebtmKWzUH433cf5Qv";
        let playlist = format!("spotify:playlist:{id}");
        let items = vec![
            "spotify:start-group:aa:A",
            playlist.as_str(),
            "spotify:start-group:bb:B",
            "spotify:end-group:bb",
            "spotify:end-group:aa",
        ];
        assert_eq!(folder_span(&items, "aa").unwrap(), (0, 4));
        assert_eq!(folder_span(&items, "bb").unwrap(), (2, 3));
        assert_eq!(item_span(&items, &playlist).unwrap(), (1, 1));
        assert_eq!(item_span(&items, "spotify:user:me:folder:bb").unwrap(), (2, 3));
        assert!(folder_span(&items, "cc").is_err());
    }
}
