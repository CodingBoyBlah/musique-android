use crate::{network_rt, session::with_session};
use jni::{
    JNIEnv,
    objects::{JClass, JString},
    sys::{JNI_FALSE, JNI_TRUE, jboolean, jstring},
};
use librespot_connect::UpcomingQueueAction;
use librespot_core::{SpotifyId, SpotifyUri};
use librespot_protocol::autoplay_context_request::AutoplayContextRequest;
use std::ptr::null_mut;

#[unsafe(export_name = "Java_app_musique_ui_screens_player_QueueNative_snapshot")]
pub extern "system" fn snapshot(
    env: JNIEnv,
    _class: JClass,
    remote: jboolean,
) -> jstring {
    let player = if remote == JNI_TRUE {
        crate::native::connect::remote_upcoming_queue()
    } else {
        Some(crate::native::player::upcoming_snapshot())
    };
    json_string(&env, player)
}

#[unsafe(export_name = "Java_app_musique_ui_screens_player_QueueNative_update")]
pub extern "system" fn update(
    mut env: JNIEnv,
    _class: JClass,
    action: JString,
) -> jboolean {
    let Some(action) = string(&mut env, &action)
        .and_then(|json| serde_json::from_str::<UpcomingQueueAction>(&json).ok()) else {
        return JNI_FALSE;
    };
    let applied = crate::native::player::apply_upcoming_action(action);
    if applied { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(export_name = "Java_app_musique_ui_screens_player_QueueNative_recommendations")]
pub extern "system" fn recommendations(
    mut env: JNIEnv,
    _class: JClass,
    context: JString,
    track: JString,
) -> jstring {
    let (Some(context_uri), Some(current_uri), Ok(session)) = (
        string(&mut env, &context),
        string(&mut env, &track),
        with_session(Clone::clone),
    ) else { return null_mut() };
    let request = AutoplayContextRequest {
        context_uri: Some(context_uri),
        recent_track_uri: vec![current_uri],
        ..Default::default()
    };
    let result = network_rt().block_on(async {
        session.spclient().get_autoplay_context(&request).await
    });
    let uris = result.map(|context| context.pages.into_iter().flat_map(|page| page.tracks)
        .filter_map(|track| {
            let uri = track.uri.as_deref().and_then(|uri| SpotifyUri::from_uri(uri).ok())
                .or_else(|| {
                    let id = SpotifyId::from_raw(track.gid.as_deref()?).ok()?;
                    Some(SpotifyUri::Track { id })
                })?;
            matches!(uri, SpotifyUri::Track { .. }).then(|| uri.to_uri())
        }).take(40).collect::<Vec<_>>()).ok();
    json_string(&env, uris)
}

fn string(env: &mut JNIEnv, value: &JString) -> Option<String> {
    env.get_string(value).ok().map(Into::into)
}

fn json_string(env: &JNIEnv, value: Option<impl serde::Serialize>) -> jstring {
    value.and_then(|value| serde_json::to_string(&value).ok())
        .and_then(|json| env.new_string(json).ok())
        .map(JString::into_raw)
        .unwrap_or_else(null_mut)
}
