//! Playlist-v2 mutations
use crate::{
    collection_session::{self, CollectionSession},
    native_request,
};
use http::{Method, StatusCode};
use librespot_core::{Error, Session, SpotifyId, SpotifyUri, http_client::HttpClientError};
use librespot_protocol::playlist4_external::{
    Add, ChangeInfo, CreateListReply, Delta, Item, ItemAttributes, ItemAttributesPartialState,
    ListAttributeKind, ListAttributes, ListAttributesPartialState, ListChanges, Mov, Op, Rem,
    SelectedListContent, SourceInfo, UpdateItemAttributes, UpdateListAttributes, op::Kind,
    source_info::Client,
};
use protobuf::{Message, MessageField};
use std::collections::HashSet;
use std::time::Duration;

const PAGE: usize = 1000;

#[derive(Debug, thiserror::Error)]
#[error("playlist revision conflict; refresh and retry")]
struct RevisionConflict;

#[derive(Debug, thiserror::Error)]
#[error("couldn't add the new playlist to Your Library: {source}")]
pub(crate) struct PlaylistSaveError {
    pub(crate) id: String,
    source: Error,
}

fn is_revision_conflict(error: &Error) -> bool {
    error.error.is::<RevisionConflict>()
        || matches!(
            error.error.downcast_ref::<HttpClientError>(),
            Some(HttpClientError::StatusCode(StatusCode::CONFLICT))
        )
}

pub fn playlist_id(id: &str) -> Result<String, Error> {
    Ok(SpotifyId::from_base62(id)?.to_base62())
}

pub fn playlist_uri(uri: &str) -> Result<String, Error> {
    let parts: Vec<_> = uri.split(':').collect();
    if !matches!(
        parts.as_slice(),
        ["spotify", "playlist", _] | ["spotify", "user", _, "playlist", _]
    ) {
        return Err(Error::invalid_argument("invalid playlist URI"));
    }
    match SpotifyUri::from_uri(uri)? {
        SpotifyUri::Playlist { id, .. } => Ok(format!("spotify:playlist:{}", id.to_base62())),
        _ => Err(Error::invalid_argument("expected a playlist URI")),
    }
}

pub(crate) fn rootlist_path(expected: &CollectionSession) -> String {
    format!(
        "/playlist/v2/user/{}/rootlist",
        native_request::component(&expected.account_id)
    )
}

pub async fn rootlist(session: &Session) -> Result<SelectedListContent, Error> {
    let expected = collection_session::identity(session)?;
    snapshot(session, &expected, &rootlist_path(&expected)).await
}

pub(crate) async fn snapshot(
    session: &Session,
    expected: &CollectionSession,
    path: &str,
) -> Result<SelectedListContent, Error> {
    read_pages(|from| async move {
        let endpoint = format!("{path}?from={from}&length={PAGE}&decorate=revision,attributes,length,owner,capabilities");
        let raw = native_request::request(session, expected, Method::GET, &endpoint, "application/x-protobuf", &[]).await?;
        Ok(SelectedListContent::parse_from_bytes(&raw)?)
    }).await
}

async fn read_pages<F, R>(mut fetch: F) -> Result<SelectedListContent, Error>
where
    F: FnMut(usize) -> R,
    R: Future<Output = Result<SelectedListContent, Error>>,
{
    let mut result = fetch(0).await?;
    let length = usize::try_from(
        result
            .length
            .ok_or_else(|| Error::data_loss("playlist length is missing"))?,
    )?;
    if result.revision().is_empty() || length > 1_000_000 {
        return Err(Error::data_loss("invalid playlist snapshot"));
    }
    let mut items = Vec::new();
    let mut page = result.clone();
    loop {
        if page.revision != result.revision || page.length() != result.length() {
            return Err(Error::unavailable(
                "playlist changed during pagination; refresh and retry",
            ));
        }
        let contents = page.contents.take().unwrap_or_default();
        if usize::try_from(contents.pos())? != items.len()
            || (contents.items.is_empty() && items.len() < length)
        {
            return Err(Error::data_loss("incomplete playlist page"));
        }
        items.extend(contents.items);
        if items.len() == length {
            break;
        }
        if items.len() > length {
            return Err(Error::data_loss("playlist page exceeds its length"));
        }
        page = fetch(items.len()).await?;
    }
    let contents = result.contents.mut_or_insert_default();
    contents.items = items;
    contents.set_pos(0);
    contents.set_truncated(false);
    Ok(result)
}

async fn post<M: Message>(
    session: &Session,
    expected: &CollectionSession,
    path: &str,
    message: &M,
) -> Result<Vec<u8>, Error> {
    native_request::request(
        session,
        expected,
        Method::POST,
        path,
        "application/x-protobuf",
        &message.write_to_bytes()?,
    )
    .await
}

fn changes(revision: &[u8], ops: Vec<Op>) -> ListChanges {
    let mut source = SourceInfo::new();
    source.set_client(Client::CLIENT);
    let mut info = ChangeInfo::new();
    info.source = MessageField::some(source);
    let mut delta = Delta::new();
    delta.ops = ops;
    delta.info = MessageField::some(info);
    let mut changes = ListChanges::new();
    changes.set_base_revision(revision.to_vec());
    changes.deltas.push(delta);
    changes.set_want_resulting_revisions(true);
    changes
}

pub(crate) fn item(uri: &str) -> Item {
    let mut item = Item::new();
    item.set_uri(uri.to_owned());
    item
}

fn add(uris: &[String]) -> Op {
    let mut add = Add::new();
    add.items = uris.iter().map(|uri| item(uri)).collect();
    add.set_add_last(true);
    let mut op = Op::new();
    op.set_kind(Kind::ADD);
    op.add = MessageField::some(add);
    op
}

/// Remove every requested occurrence, backwards so duplicate URIs keep correct indices.
fn removals(content: &SelectedListContent, wanted: &HashSet<String>) -> Vec<Op> {
    content
        .contents
        .items
        .iter()
        .enumerate()
        .rev()
        .filter_map(|(index, item)| {
            let uri = playlist_uri(item.uri()).unwrap_or_else(|_| item.uri().to_owned());
            if !wanted.contains(&uri) {
                return None;
            }
            let mut rem = Rem::new();
            rem.set_from_index(index as i32);
            rem.set_length(1);
            let mut op = Op::new();
            op.set_kind(Kind::REM);
            op.rem = MessageField::some(rem);
            Some(op)
        })
        .collect()
}

pub(crate) async fn edit(
    session: &Session,
    expected: &CollectionSession,
    path: &str,
    snapshot: &SelectedListContent,
    ops: Vec<Op>,
) -> Result<(), Error> {
    if ops.is_empty() {
        return Ok(());
    }
    let raw = post(
        session,
        expected,
        &format!("{path}/changes"),
        &changes(snapshot.revision(), ops),
    )
    .await?;
    let reply = SelectedListContent::parse_from_bytes(&raw)?;
    // Both flags mean the server merged our ops onto a newer head (or wants the client to
    // refetch); the change itself WAS applied, exactly as the official clients treat it.
    // Reporting them as a conflict rolled back successful edits and made retries duplicate
    // playlists. Real conflicts come back as HTTP 409, which `is_revision_conflict` catches.
    if reply.multiple_heads() || reply.changes_require_resync() {
        log::debug!("playlist edit merged on {path} (multiple_heads={}, resync={})",
            reply.multiple_heads(), reply.changes_require_resync());
    }
    if reply.revision().is_empty() && reply.resulting_revisions.is_empty() {
        return Err(Error::data_loss("playlist edit was not confirmed"));
    }
    Ok(())
}

pub async fn set_saved(session: &Session, uris: &[String], saved: bool) -> Result<(), Error> {
    let wanted: HashSet<_> = uris
        .iter()
        .map(|uri| playlist_uri(uri))
        .collect::<Result<_, _>>()?;
    let expected = collection_session::identity(session)?;
    let path = rootlist_path(&expected);
    let content = snapshot(session, &expected, &path).await?;
    let ops = if saved {
        let existing: HashSet<_> = content
            .contents
            .items
            .iter()
            .filter_map(|item| playlist_uri(item.uri()).ok())
            .collect();
        // Preserve caller order while avoiding duplicate rootlist entries.
        let mut seen = existing;
        let missing: Vec<_> = uris
            .iter()
            .map(|uri| playlist_uri(uri))
            .collect::<Result<Vec<_>, _>>()?
            .into_iter()
            .filter(|uri| seen.insert(uri.clone()))
            .collect();
        if missing.is_empty() {
            vec![]
        } else {
            vec![add(&missing)]
        }
    } else {
        removals(&content, &wanted)
    };
    edit(session, &expected, &path, &content, ops).await
}

fn playable_uris(uris: &[String]) -> Result<(), Error> {
    for uri in uris {
        if uri.split(':').count() != 3
            || !matches!(
                SpotifyUri::from_uri(uri),
                Ok(SpotifyUri::Track { .. } | SpotifyUri::Episode { .. })
            )
        {
            return Err(Error::invalid_argument(
                "playlist items must be track or episode URIs",
            ));
        }
    }
    Ok(())
}

pub async fn update_items(
    session: &Session,
    id: &str,
    uris: &[String],
    saved: bool,
) -> Result<(), Error> {
    let id = playlist_id(id)?;
    playable_uris(uris)?;
    if uris.is_empty() {
        return Ok(());
    }
    let expected = collection_session::identity(session)?;
    let path = format!("/playlist/v2/playlist/{id}");
    let content = snapshot(session, &expected, &path).await?;
    let ops = if saved {
        vec![add(uris)]
    } else {
        removals(&content, &uris.iter().cloned().collect())
    };
    edit(session, &expected, &path, &content, ops).await
}

fn attributes(name: &str, description: &str, collaborative: bool) -> Op {
    let mut values = ListAttributes::new();
    values.set_name(name.to_owned());
    if !description.is_empty() {
        values.set_description(description.to_owned());
    }
    values.set_collaborative(collaborative);
    let mut state = ListAttributesPartialState::new();
    state.values = MessageField::some(values);
    if description.is_empty() {
        state
            .no_value
            .push(ListAttributeKind::LIST_DESCRIPTION.into());
    }
    let mut update = UpdateListAttributes::new();
    update.new_attributes = MessageField::some(state);
    let mut op = Op::new();
    op.set_kind(Kind::UPDATE_LIST_ATTRIBUTES);
    op.update_list_attributes = MessageField::some(update);
    op
}

fn validate_attributes(name: &str, public: bool, collaborative: bool) -> Result<(), Error> {
    if name.trim().is_empty() || (public && collaborative) {
        return Err(Error::invalid_argument(
            "a playlist needs a name; collaborative playlists must be private",
        ));
    }
    Ok(())
}

async fn visibility(
    session: &Session,
    expected: &CollectionSession,
    id: &str,
    public: bool,
) -> Result<(), Error> {
    let path = rootlist_path(expected);
    let content = snapshot(session, expected, &path).await?;
    let uri = format!("spotify:playlist:{id}");
    let index = content
        .contents
        .items
        .iter()
        .position(|item| playlist_uri(item.uri()).ok().as_ref() == Some(&uri))
        .ok_or_else(|| Error::failed_precondition("playlist is not in your library"))?;
    let mut values = ItemAttributes::new();
    values.set_public(public);
    let mut state = ItemAttributesPartialState::new();
    state.values = MessageField::some(values);
    let mut update = UpdateItemAttributes::new();
    update.set_index(index as i32);
    update.new_attributes = MessageField::some(state);
    let mut op = Op::new();
    op.set_kind(Kind::UPDATE_ITEM_ATTRIBUTES);
    op.update_item_attributes = MessageField::some(update);
    edit(session, expected, &path, &content, vec![op]).await
}

fn create_changes(attributes: Op) -> ListChanges {
    let mut body = changes(&[], vec![attributes]);
    body.clear_base_revision();
    body
}

pub async fn create(
    session: &Session,
    name: &str,
    description: &str,
    public: bool,
    collaborative: bool,
) -> Result<String, Error> {
    validate_attributes(name, public, collaborative)?;
    let expected = collection_session::identity(session)?;
    let attributes = attributes(name, description, collaborative);
    let body = create_changes(attributes.clone());
    let raw = post(session, &expected, "/playlist/v2/playlist", &body).await?;
    let reply = CreateListReply::parse_from_bytes(&raw)?;
    let uri = playlist_uri(reply.uri())?;
    let id = uri.trim_start_matches("spotify:playlist:").to_owned();
    let path = format!("/playlist/v2/playlist/{id}");
    // Spotify can drop the attributes in the create request. Apply them to the new list.
    let naming = match snapshot(session, &expected, &path).await {
        Ok(content) => edit(session, &expected, &path, &content, vec![attributes]).await,
        Err(error) => Err(error),
    };
    if let Err(error) = naming {
        log::warn!("naming new playlist {id}: {error}");
    }

    save_at_top(session, &expected, &uri)
        .await
        .map_err(|source| {
            Error::new(
                source.kind,
                PlaylistSaveError {
                    id: id.clone(),
                    source,
                },
            )
        })?;
    if public {
        if let Err(error) = visibility(session, &expected, &id, true).await {
            log::warn!("visibility of new playlist {id}: {error}");
        }
    }
    Ok(id)
}

/// New and newly followed playlists go to the top of the library, as in Spotify's own apps.
async fn save_at_top(
    session: &Session,
    expected: &CollectionSession,
    uri: &str,
) -> Result<(), Error> {
    let path = rootlist_path(expected);
    let path = path.as_str();
    save_with_fresh_rootlist(
        uri,
        || snapshot(session, expected, path),
        |content| async move {
            let mut insert = Add::new();
            insert.set_from_index(0);
            insert.items.push(item(uri));
            let mut op = Op::new();
            op.set_kind(Kind::ADD);
            op.add = MessageField::some(insert);
            edit(session, expected, path, &content, vec![op]).await
        },
    )
    .await
}

async fn save_with_fresh_rootlist<S, SF, W, WF>(
    uri: &str,
    mut read: S,
    mut write: W,
) -> Result<(), Error>
where
    S: FnMut() -> SF,
    SF: Future<Output = Result<SelectedListContent, Error>>,
    W: FnMut(SelectedListContent) -> WF,
    WF: Future<Output = Result<(), Error>>,
{
    const RETRIES: usize = 3;
    let mut rejected_revisions = HashSet::new();
    for attempt in 0..=RETRIES + 1 {
        if attempt > 0 {
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
        let content = read().await?;
        if content
            .contents
            .items
            .iter()
            .any(|item| playlist_uri(item.uri()).ok().as_deref() == Some(uri))
        {
            return Ok(());
        }
        // A resync response can follow an applied write. Wait for the read to move past
        // that base revision before trying another insert, and use the last read to confirm.
        if attempt > RETRIES || rejected_revisions.contains(content.revision()) {
            continue;
        }
        let revision = content.revision().to_vec();
        match write(content).await {
            Err(error) if is_revision_conflict(&error) => {
                rejected_revisions.insert(revision);
            }
            result => return result,
        }
    }
    Err(Error::unavailable(RevisionConflict))
}

/// Follow (save to library) or unfollow one playlist. Deleting your own playlist is the same
/// unfollow: Spotify keeps the list but it leaves your library and profile.
pub async fn follow(session: &Session, id: &str, saved: bool) -> Result<(), Error> {
    let uri = format!("spotify:playlist:{}", playlist_id(id)?);
    if saved {
        let expected = collection_session::identity(session)?;
        save_at_top(session, &expected, &uri).await
    } else {
        set_saved(session, &[uri], false).await
    }
}

pub async fn modify(
    session: &Session,
    id: &str,
    name: &str,
    description: &str,
    public: bool,
    collaborative: bool,
) -> Result<(), Error> {
    let id = playlist_id(id)?;
    validate_attributes(name, public, collaborative)?;
    let expected = collection_session::identity(session)?;
    let path = format!("/playlist/v2/playlist/{id}");
    let content = snapshot(session, &expected, &path).await?;
    if content.owner_username() != expected.account_id {
        return Err(Error::permission_denied(
            "only the playlist owner can modify its details",
        ));
    }
    edit(
        session,
        &expected,
        &path,
        &content,
        vec![attributes(name, description, collaborative)],
    )
    .await?;
    visibility(session, &expected, &id, public).await
}

/// Item URIs compare in librespot's canonical form, the one playlist metadata hands to Kotlin.
fn canonical_item(uri: &str) -> String {
    SpotifyUri::from_uri(uri)
        .map(|parsed| parsed.to_uri())
        .unwrap_or_else(|_| uri.to_owned())
}

fn item_uris(content: &SelectedListContent) -> Vec<String> {
    content
        .contents
        .items
        .iter()
        .map(|item| canonical_item(item.uri()))
        .collect()
}

fn rem_range(from: usize, length: usize) -> Op {
    let mut rem = Rem::new();
    rem.set_from_index(from as i32);
    rem.set_length(length as i32);
    let mut op = Op::new();
    op.set_kind(Kind::REM);
    op.rem = MessageField::some(rem);
    op
}

fn mov_range(from: usize, length: usize, to: usize) -> Op {
    let mut mov = Mov::new();
    mov.set_from_index(from as i32);
    mov.set_length(length as i32);
    mov.set_to_index(to as i32);
    let mut op = Op::new();
    op.set_kind(Kind::MOV);
    op.mov = MessageField::some(mov);
    op
}

/// Ops that turn rows `0..len` into `keep` (the kept original indices, in their new order).
/// Removals go first, from the end, merged into ranges. Every move then lifts a block upward
/// (`to < from`), where "insert before" and "insert after removal" mean the same index, so the
/// edit can't be misread by the server.
fn edit_ops(len: usize, keep: &[usize]) -> Result<Vec<Op>, Error> {
    let kept: HashSet<usize> = keep.iter().copied().collect();
    if kept.len() != keep.len() || keep.iter().any(|&index| index >= len) {
        return Err(Error::invalid_argument("invalid playlist edit"));
    }
    let mut ops = Vec::new();
    let mut end = len;
    while end > 0 {
        if kept.contains(&(end - 1)) {
            end -= 1;
            continue;
        }
        let mut start = end - 1;
        while start > 0 && !kept.contains(&(start - 1)) {
            start -= 1;
        }
        ops.push(rem_range(start, end - start));
        end = start;
    }
    let mut current: Vec<usize> = (0..len).filter(|index| kept.contains(index)).collect();
    let mut at = 0;
    while at < keep.len() {
        if current[at] == keep[at] {
            at += 1;
            continue;
        }
        let from = current
            .iter()
            .position(|&index| index == keep[at])
            .ok_or_else(|| Error::internal("playlist edit lost a row"))?;
        let mut length = 1;
        while at + length < keep.len()
            && from + length < current.len()
            && current[from + length] == keep[at + length]
        {
            length += 1;
        }
        ops.push(mov_range(from, length, at));
        let block: Vec<usize> = current.drain(from..from + length).collect();
        current.splice(at..at, block);
        at += length;
    }
    Ok(ops)
}

/// Removes and reorders rows in one delta against the revision the caller saw.
/// `expected` is every item URI as the caller shows it; `keep` the original indices to keep, in
/// their new order. The result is read back and compared, so a success is what Spotify stored.
pub async fn apply_edit(
    session: &Session,
    id: &str,
    expected: &[String],
    keep: &[usize],
) -> Result<(), Error> {
    let id = playlist_id(id)?;
    let identity = collection_session::identity(session)?;
    let path = format!("/playlist/v2/playlist/{id}");
    let content = snapshot(session, &identity, &path).await?;
    let uris = item_uris(&content);
    let expected: Vec<String> = expected.iter().map(|uri| canonical_item(uri)).collect();
    if uris != expected {
        return Err(Error::failed_precondition(
            "the playlist changed on another device; refresh and try again",
        ));
    }
    let ops = edit_ops(uris.len(), keep)?;
    if ops.is_empty() {
        return Ok(());
    }
    edit(session, &identity, &path, &content, ops).await?;
    let wanted: Vec<String> = keep.iter().map(|&index| uris[index].clone()).collect();
    let stored = item_uris(&snapshot(session, &identity, &path).await?);
    if stored != wanted {
        return Err(Error::data_loss(
            "Spotify stored a different order than was sent; the playlist was reloaded",
        ));
    }
    Ok(())
}

/// Revision only: one item page, for attribute edits that don't need the contents.
async fn revision(
    session: &Session,
    expected: &CollectionSession,
    path: &str,
) -> Result<SelectedListContent, Error> {
    let endpoint = format!("{path}?from=0&length=1&decorate=revision,owner,capabilities");
    let raw = native_request::request(
        session,
        expected,
        Method::GET,
        &endpoint,
        "application/x-protobuf",
        &[],
    )
    .await?;
    let content = SelectedListContent::parse_from_bytes(&raw)?;
    if content.revision().is_empty() {
        return Err(Error::data_loss("playlist has no revision"));
    }
    Ok(content)
}

fn picture_op(picture: Option<Vec<u8>>) -> Op {
    let mut values = ListAttributes::new();
    let mut state = ListAttributesPartialState::new();
    match picture {
        Some(bytes) => values.set_picture(bytes),
        None => state.no_value.push(ListAttributeKind::LIST_PICTURE.into()),
    }
    state.values = MessageField::some(values);
    let mut update = UpdateListAttributes::new();
    update.new_attributes = MessageField::some(state);
    let mut op = Op::new();
    op.set_kind(Kind::UPDATE_LIST_ATTRIBUTES);
    op.update_list_attributes = MessageField::some(update);
    op
}

const IMAGE_UPLOAD: &str = "https://image-upload.spotify.com/v4/playlist";

/// The image itself goes to Spotify's upload host, signed like spclient requests.
async fn upload_image(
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
            .uri(IMAGE_UPLOAD)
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
    let reply: serde_json::Value = serde_json::from_slice(&raw)?;
    reply["uploadToken"]
        .as_str()
        .filter(|token| !token.is_empty())
        .map(str::to_owned)
        .ok_or_else(|| Error::data_loss("Spotify did not accept the image"))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

/// Sets a custom cover: upload, `register-image`, then the picture as a list attribute.
/// Returns the picture id as hex (the `i.scdn.co/image/<hex>` id).
pub async fn set_picture(session: &Session, id: &str, jpeg: &[u8]) -> Result<String, Error> {
    use base64::Engine;
    let id = playlist_id(id)?;
    if jpeg.is_empty() || jpeg.len() > 4 * 1024 * 1024 {
        return Err(Error::invalid_argument("cover image must be under 4 MB"));
    }
    let identity = collection_session::identity(session)?;
    let token = upload_image(session, &identity, jpeg).await?;
    let path = format!("/playlist/v2/playlist/{id}");
    let raw = native_request::request(
        session,
        &identity,
        Method::POST,
        &format!("{path}/register-image"),
        "application/json",
        &serde_json::to_vec(&serde_json::json!({ "uploadToken": token }))?,
    )
    .await?;
    let reply: serde_json::Value = serde_json::from_slice(&raw)?;
    let picture = reply["picture"]
        .as_str()
        .and_then(|value| base64::engine::general_purpose::STANDARD.decode(value).ok())
        .filter(|bytes| !bytes.is_empty())
        .ok_or_else(|| Error::data_loss("Spotify did not register the image"))?;
    let content = revision(session, &identity, &path).await?;
    edit(
        session,
        &identity,
        &path,
        &content,
        vec![picture_op(Some(picture.clone()))],
    )
    .await?;
    Ok(hex(&picture))
}

/// Back to Spotify's generated mosaic: the picture attribute marked as having no value.
pub async fn remove_picture(session: &Session, id: &str) -> Result<(), Error> {
    let id = playlist_id(id)?;
    let identity = collection_session::identity(session)?;
    let path = format!("/playlist/v2/playlist/{id}");
    let content = revision(session, &identity, &path).await?;
    edit(session, &identity, &path, &content, vec![picture_op(None)]).await
}

const INVITE_TTL_MS: u64 = 7 * 24 * 60 * 60 * 1000;

/// "Invite collaborators": mints a week-long contributor grant, shared as `?pt=<token>`.
pub async fn invite_link(session: &Session, id: &str) -> Result<String, Error> {
    let id = playlist_id(id)?;
    let identity = collection_session::identity(session)?;
    let body = serde_json::json!({
        "permission": { "permissionLevel": "CONTRIBUTOR" },
        "ttlMs": INVITE_TTL_MS,
    });
    let raw = native_request::request(
        session,
        &identity,
        Method::POST,
        &format!("/playlist-permission/v1/playlist/{id}/permission-grant"),
        "application/json",
        &serde_json::to_vec(&body)?,
    )
    .await?;
    let reply: serde_json::Value = serde_json::from_slice(&raw)?;
    let token = reply["token"]
        .as_str()
        .filter(|token| !token.is_empty())
        .ok_or_else(|| Error::data_loss("Spotify did not create an invite link"))?;
    Ok(format!(
        "https://open.spotify.com/playlist/{id}?pt={}",
        native_request::component(token)
    ))
}

/// "Recommended songs" under your own playlist (`playlistextender`). Raw JSON with
/// `recommendedTracks`; `skip` holds base62 ids already shown, for "Refresh".
pub async fn recommendations(
    session: &Session,
    id: &str,
    skip: &[String],
    count: usize,
) -> Result<String, Error> {
    let id = playlist_id(id)?;
    let identity = collection_session::identity(session)?;
    let body = serde_json::json!({
        "playlistURI": format!("spotify:playlist:{id}"),
        "trackSkipIDs": skip,
        "numResults": count.clamp(1, 50),
    });
    let raw = native_request::request(
        session,
        &identity,
        Method::POST,
        "/playlistextender/extendp/",
        "application/json",
        &serde_json::to_vec(&body)?,
    )
    .await?;
    let reply: serde_json::Value = serde_json::from_slice(&raw)?;
    Ok(serde_json::json!({ "recommendedTracks": reply["recommendedTracks"] }).to_string())
}

/// What the playlist page needs beyond metadata: library membership, visibility on the profile,
/// and what this account may change.
pub async fn state(session: &Session, id: &str) -> Result<String, Error> {
    let id = playlist_id(id)?;
    let identity = collection_session::identity(session)?;
    let uri = format!("spotify:playlist:{id}");
    let path = format!("/playlist/v2/playlist/{id}");
    let root_path = rootlist_path(&identity);
    let (root, content) = tokio::join!(
        snapshot(session, &identity, &root_path),
        revision(session, &identity, &path),
    );
    let root = root?;
    let content = content?;
    let entry = root
        .contents
        .items
        .iter()
        .find(|item| playlist_uri(item.uri()).ok().as_ref() == Some(&uri));
    let capabilities = &content.capabilities;
    let owner = content.owner_username() == identity.account_id;
    Ok(serde_json::json!({
        "inLibrary": entry.is_some(),
        "isPublic": entry.map(|item| item.attributes.public()).unwrap_or(false),
        "isOwner": owner,
        "canEditItems": capabilities.can_edit_items() || owner,
        "canEditMetadata": capabilities.can_edit_metadata() || owner,
        "canAdministratePermissions": capabilities.can_administrate_permissions() || owner,
    })
    .to_string())
}

/// The playlist's save count, as the web player's `fetchPlaylist` reports it.
pub async fn followers(session: &Session, id: &str) -> Result<i64, Error> {
    let id = playlist_id(id)?;
    let identity = &collection_session::identity(session)?;
    let uri = format!("spotify:playlist:{id}");
    let data = crate::pathfinder::query(
        session,
        identity,
        "fetchPlaylist",
        serde_json::json!({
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
    playlist["followers"]
        .as_i64()
        .ok_or_else(|| Error::not_found("no follower count"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;

    fn uri(kind: &str, value: u8) -> String {
        format!(
            "spotify:{kind}:{}",
            SpotifyId::from_raw(&[value; 16]).unwrap().to_base62()
        )
    }

    fn page(from: i32, length: i32, revision: &[u8], uris: &[String]) -> SelectedListContent {
        let mut page = SelectedListContent::new();
        page.set_length(length);
        page.set_revision(revision.to_vec());
        let contents = page.contents.mut_or_insert_default();
        contents.set_pos(from);
        contents.set_truncated(from + (uris.len() as i32) < length);
        contents.items = uris.iter().map(|uri| item(uri)).collect();
        page
    }

    #[test]
    fn appending_preserves_order_and_duplicates_and_accepts_podcast_episodes() {
        let uris = vec![uri("track", 1), uri("episode", 2), uri("track", 1)];
        playable_uris(&uris).unwrap();
        let op = add(&uris);
        assert!(op.add.add_last());
        assert_eq!(
            op.add
                .items
                .iter()
                .map(|item| item.uri())
                .collect::<Vec<_>>(),
            uris.iter().map(String::as_str).collect::<Vec<_>>()
        );
        assert!(playable_uris(&[uri("show", 1)]).is_err());
        assert!(playable_uris(&["spotify:track:bad".into()]).is_err());
    }

    #[test]
    fn removes_all_duplicate_occurrences_in_descending_order_with_a_base_revision() {
        let first = uri("track", 1);
        let second = uri("track", 2);
        let snapshot = page(
            0,
            4,
            b"revision",
            &[first.clone(), second.clone(), first.clone(), second.clone()],
        );
        let ops = removals(&snapshot, &HashSet::from([first]));
        assert_eq!(
            ops.iter().map(|op| op.rem.from_index()).collect::<Vec<_>>(),
            [2, 0]
        );
        assert!(
            ops.iter()
                .all(|op| op.rem.length() == 1 && !op.rem.items_as_key())
        );
        let raw = changes(snapshot.revision(), ops).write_to_bytes().unwrap();
        let decoded = ListChanges::parse_from_bytes(&raw).unwrap();
        assert_eq!(decoded.base_revision(), b"revision");
        assert!(decoded.want_resulting_revisions());
        assert!(removals(&snapshot, &HashSet::from([uri("track", 3)])).is_empty());
    }

    #[test]
    fn creation_uses_list_changes_without_a_base_revision() {
        let create = create_changes(attributes("日本語 🎧", "A description", true));
        let decoded = ListChanges::parse_from_bytes(&create.write_to_bytes().unwrap()).unwrap();
        assert!(!decoded.has_base_revision());
        assert!(decoded.want_resulting_revisions());
        assert_eq!(decoded.deltas.len(), 1);
        let delta = &decoded.deltas[0];
        assert_eq!(delta.info.source.client(), Client::CLIENT);
        assert_eq!(delta.ops.len(), 1);
        let op = &delta.ops[0];
        assert_eq!(op.kind(), Kind::UPDATE_LIST_ATTRIBUTES);
        let values = &op.update_list_attributes.new_attributes.values;
        assert_eq!(values.name(), "日本語 🎧");
        assert_eq!(values.description(), "A description");
        assert!(values.collaborative());
        assert!(validate_attributes("", false, false).is_err());
        assert!(validate_attributes("name", true, true).is_err());
        assert!(validate_attributes("name", false, true).is_ok());
    }

    #[tokio::test]
    async fn follows_with_a_fresh_revision_and_accepts_an_already_applied_insert() {
        use std::future::ready;

        let target = uri("playlist", 1);
        let legacy = target.replacen("spotify:playlist:", "spotify:user:owner:playlist:", 1);
        let mut reads = [
            page(0, 0, b"before", &[]),
            page(0, 0, b"before", &[]),
            page(0, 0, b"fresh", &[]),
            page(0, 1, b"applied", &[legacy]),
        ]
        .into_iter();
        let mut written_revisions = Vec::new();
        save_with_fresh_rootlist(
            &target,
            || ready(Ok(reads.next().unwrap())),
            |content| {
                written_revisions.push(content.revision().to_vec());
                ready(Err(Error::unavailable(RevisionConflict)))
            },
        )
        .await
        .unwrap();
        assert_eq!(written_revisions, [b"before".to_vec(), b"fresh".to_vec()]);
    }

    #[tokio::test]
    async fn reads_every_page_and_never_returns_partial_or_mixed_revision_snapshots() {
        let a = uri("playlist", 1);
        let b = uri("playlist", 2);
        let c = uri("playlist", 3);
        let mut pages = VecDeque::from([
            page(0, 3, b"revision", &[a.clone(), b.clone()]),
            page(2, 3, b"revision", &[c.clone()]),
        ]);
        let mut offsets = Vec::new();
        let content = read_pages(|from| {
            offsets.push(from);
            let page = pages.pop_front().unwrap();
            async move { Ok(page) }
        })
        .await
        .unwrap();
        assert_eq!(offsets, [0, 2]);
        assert_eq!(content.contents.items.len(), 3);
        assert!(!content.contents.truncated());
        for next in [
            page(2, 3, b"different", &[c.clone()]),
            page(2, 3, b"revision", &[]),
            page(0, 3, b"revision", &[c.clone()]),
        ] {
            let mut pages =
                VecDeque::from([page(0, 3, b"revision", &[a.clone(), b.clone()]), next]);
            assert!(
                read_pages(|_| {
                    let page = pages.pop_front().unwrap();
                    async move { Ok(page) }
                })
                .await
                .is_err()
            );
        }
        assert!(
            read_pages(|_| async { Err(Error::unavailable("offline")) })
                .await
                .is_err()
        );
    }

    fn apply(len: usize, ops: &[Op]) -> Vec<usize> {
        let mut rows: Vec<usize> = (0..len).collect();
        for op in ops {
            match op.kind() {
                Kind::REM => {
                    let from = op.rem.from_index() as usize;
                    rows.drain(from..from + op.rem.length() as usize);
                }
                Kind::MOV => {
                    let (from, length, to) = (
                        op.mov.from_index() as usize,
                        op.mov.length() as usize,
                        op.mov.to_index() as usize,
                    );
                    assert!(to < from, "every move lifts a block upward");
                    let block: Vec<usize> = rows.drain(from..from + length).collect();
                    rows.splice(to..to, block);
                }
                _ => unreachable!(),
            }
        }
        rows
    }

    #[test]
    fn edits_turn_rows_into_the_requested_order_with_upward_moves_only() {
        for keep in [
            vec![0, 1, 2, 3, 4],
            vec![0, 1, 3, 4, 2],
            vec![4, 0, 1, 2, 3],
            vec![1, 2, 3, 4, 0],
            vec![0, 2, 4],
            vec![3, 1],
            vec![],
            vec![4, 3, 2, 1, 0],
        ] {
            let ops = edit_ops(5, &keep).unwrap();
            assert_eq!(apply(5, &ops), keep, "{keep:?}");
        }
        assert!(edit_ops(5, &[0, 0]).is_err());
        assert!(edit_ops(5, &[5]).is_err());
        assert!(edit_ops(5, &[0, 1, 2, 3, 4]).unwrap().is_empty());
        // a single drag down is one block move, not one move per row passed
        assert_eq!(edit_ops(6, &[0, 2, 3, 4, 1, 5]).unwrap().len(), 1);
        // removals are merged ranges, highest first
        let ops = edit_ops(6, &[0, 3]).unwrap();
        assert_eq!(
            ops.iter()
                .map(|op| (op.rem.from_index(), op.rem.length()))
                .collect::<Vec<_>>(),
            [(4, 2), (1, 2)]
        );
    }

    #[test]
    fn cover_removal_marks_the_picture_as_having_no_value() {
        let removed = picture_op(None);
        let state = &removed.update_list_attributes.new_attributes;
        assert!(state.values.picture.is_none());
        assert_eq!(
            state.no_value,
            [ListAttributeKind::LIST_PICTURE.into()]
        );
        let set = picture_op(Some(vec![0xab, 0x67]));
        assert_eq!(set.update_list_attributes.new_attributes.values.picture(), [0xab, 0x67]);
        assert_eq!(hex(&[0xab, 0x67, 0x00]), "ab6700");
    }

    #[test]
    fn canonicalizes_legacy_playlist_uris_and_escapes_rootlist_usernames() {
        let plain = uri("playlist", 1);
        let legacy = plain.replace("spotify:playlist:", "spotify:user:owner:playlist:");
        assert_eq!(playlist_uri(&legacy).unwrap(), plain);
        assert!(playlist_id("../other").is_err());
        assert!(playlist_uri(&format!("{plain}:extra")).is_err());
        let expected = CollectionSession {
            account_id: "ö/a?b".into(),
            session_id: "session".into(),
        };
        assert_eq!(
            rootlist_path(&expected),
            "/playlist/v2/user/%C3%B6%2Fa%3Fb/rootlist"
        );
    }
}
