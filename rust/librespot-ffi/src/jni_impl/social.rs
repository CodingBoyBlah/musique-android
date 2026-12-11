//! JNI for Blends, special playlists and profiles (`app.musique.core.SocialApi`). Every call blocks
//! and throws IllegalStateException with Spotify's reason on failure.
use jni::{
    JNIEnv,
    objects::{JByteArray, JClass, JString},
    sys::{jboolean, jstring},
};
use librespot_core::{Error, Session};

use crate::social_api;

fn fail(env: &mut JNIEnv, error: impl std::fmt::Display) {
    let _ = env.throw_new("java/lang/IllegalStateException", error.to_string());
}

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, Error> {
    if value.is_null() {
        return Ok(String::new());
    }
    env.get_string(value)
        .map(Into::into)
        .map_err(|e| Error::invalid_argument(format!("bad string argument: {e}")))
}

fn session() -> Result<Session, Error> {
    crate::session::with_session(Clone::clone)
}

fn block<T>(future: impl Future<Output = Result<T, Error>>) -> Result<T, Error> {
    crate::network_rt().block_on(future)
}

fn to_jstring(env: &mut JNIEnv, result: Result<String, Error>) -> jstring {
    match result.and_then(|value| env.new_string(value).map_err(Error::internal)) {
        Ok(value) => value.into_raw(),
        Err(e) => {
            fail(env, e);
            std::ptr::null_mut()
        }
    }
}

fn unit(env: &mut JNIEnv, result: Result<(), Error>) {
    if let Err(e) = result {
        fail(env, e);
    }
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_playlistFormat")]
pub extern "system" fn playlist_format(mut env: JNIEnv, _class: JClass, id: JString) -> jstring {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let session = session()?;
        block(social_api::playlist_format(&session, &id))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_playlistMembers")]
pub extern "system" fn playlist_members(mut env: JNIEnv, _class: JClass, id: JString) -> jstring {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let session = session()?;
        block(social_api::playlist_members(&session, &id))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_blendInvite")]
pub extern "system" fn blend_invite(mut env: JNIEnv, _class: JClass) -> jstring {
    let result = session().and_then(|session| block(social_api::blend_invite(&session)));
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_viewBlendInvitation")]
pub extern "system" fn view_blend_invitation(
    mut env: JNIEnv,
    _class: JClass,
    invitation: JString,
) -> jstring {
    let result = (|| {
        let invitation = string(&mut env, &invitation)?;
        let session = session()?;
        block(social_api::view_blend_invitation(&session, &invitation))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_joinBlend")]
pub extern "system" fn join_blend(mut env: JNIEnv, _class: JClass, invitation: JString) -> jstring {
    let result = (|| {
        let invitation = string(&mut env, &invitation)?;
        let session = session()?;
        block(social_api::join_blend(&session, &invitation))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_profileView")]
pub extern "system" fn profile_view(mut env: JNIEnv, _class: JClass, user: JString) -> jstring {
    let result = (|| {
        let user = string(&mut env, &user)?;
        let session = session()?;
        block(social_api::profile_view(&session, &user))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_followList")]
pub extern "system" fn follow_list(
    mut env: JNIEnv,
    _class: JClass,
    user: JString,
    following: jboolean,
) -> jstring {
    let result = (|| {
        let user = string(&mut env, &user)?;
        let session = session()?;
        block(social_api::follow_list(&session, &user, following != 0))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_setDisplayName")]
pub extern "system" fn set_display_name(mut env: JNIEnv, _class: JClass, name: JString) {
    let result = (|| {
        let name = string(&mut env, &name)?;
        let session = session()?;
        block(social_api::set_display_name(&session, &name))
    })();
    unit(&mut env, result);
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_setProfileImage")]
pub extern "system" fn set_profile_image(mut env: JNIEnv, _class: JClass, jpeg: JByteArray) {
    let result = (|| {
        let jpeg = env.convert_byte_array(&jpeg).map_err(Error::internal)?;
        let session = session()?;
        block(social_api::set_profile_image(&session, &jpeg))
    })();
    unit(&mut env, result);
}

#[unsafe(export_name = "Java_app_musique_core_SocialApi_removeProfileImage")]
pub extern "system" fn remove_profile_image(mut env: JNIEnv, _class: JClass) {
    let result = session().and_then(|session| block(social_api::remove_profile_image(&session)));
    unit(&mut env, result);
}
