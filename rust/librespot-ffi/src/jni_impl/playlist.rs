//! JNI for playlist editing (`app.musique.core.PlaylistEditApi`). Every call throws
//! IllegalStateException with Spotify's reason on failure, so Kotlin can roll back an optimistic edit.
use jni::{
    JNIEnv,
    objects::{JByteArray, JClass, JIntArray, JObjectArray, JString},
    sys::{jlong, jstring},
};
use librespot_core::{Error, Session};

use crate::playlist_api;

fn fail(env: &mut JNIEnv, error: impl std::fmt::Display) {
    let _ = env.throw_new("java/lang/IllegalStateException", error.to_string());
}

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, Error> {
    env.get_string(value)
        .map(Into::into)
        .map_err(|e| Error::invalid_argument(format!("bad string argument: {e}")))
}

fn strings(env: &mut JNIEnv, array: &JObjectArray) -> Result<Vec<String>, Error> {
    let length = env.get_array_length(array).map_err(Error::internal)?;
    let mut out = Vec::with_capacity(length as usize);
    for index in 0..length {
        let element = env
            .get_object_array_element(array, index)
            .map_err(Error::internal)?;
        out.push(string(env, &JString::from(element))?);
    }
    Ok(out)
}

fn session() -> Result<Session, Error> {
    crate::session::with_session(Clone::clone)
}

fn block<T>(future: impl Future<Output = Result<T, Error>>) -> Result<T, Error> {
    crate::network_rt().block_on(future)
}

fn to_jstring(env: &mut JNIEnv, result: Result<String, Error>) -> jstring {
    match result {
        Ok(value) => match env.new_string(value) {
            Ok(value) => value.into_raw(),
            Err(e) => {
                fail(env, e);
                std::ptr::null_mut()
            }
        },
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

#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_applyEdit")]
pub extern "system" fn apply_edit(
    mut env: JNIEnv,
    _class: JClass,
    id: JString,
    expected: JObjectArray,
    keep: JIntArray,
) {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let expected = strings(&mut env, &expected)?;
        let length = env.get_array_length(&keep).map_err(Error::internal)? as usize;
        let mut raw = vec![0i32; length];
        env.get_int_array_region(&keep, 0, &mut raw)
            .map_err(Error::internal)?;
        let keep: Vec<usize> = raw
            .into_iter()
            .map(|index| usize::try_from(index).map_err(Error::invalid_argument))
            .collect::<Result<_, _>>()?;
        let session = session()?;
        block(playlist_api::apply_edit(&session, &id, &expected, &keep))
    })();
    unit(&mut env, result);
}

#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_setPicture")]
pub extern "system" fn set_picture(
    mut env: JNIEnv,
    _class: JClass,
    id: JString,
    jpeg: JByteArray,
) -> jstring {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let jpeg = env.convert_byte_array(&jpeg).map_err(Error::internal)?;
        let session = session()?;
        block(playlist_api::set_picture(&session, &id, &jpeg))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_removePicture")]
pub extern "system" fn remove_picture(mut env: JNIEnv, _class: JClass, id: JString) {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let session = session()?;
        block(playlist_api::remove_picture(&session, &id))
    })();
    unit(&mut env, result);
}

#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_inviteLink")]
pub extern "system" fn invite_link(mut env: JNIEnv, _class: JClass, id: JString) -> jstring {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let session = session()?;
        block(playlist_api::invite_link(&session, &id))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_recommendations")]
pub extern "system" fn recommendations(
    mut env: JNIEnv,
    _class: JClass,
    id: JString,
    skip: JObjectArray,
    count: jni::sys::jint,
) -> jstring {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let skip = strings(&mut env, &skip)?;
        let session = session()?;
        block(playlist_api::recommendations(
            &session,
            &id,
            &skip,
            count.max(1) as usize,
        ))
    })();
    to_jstring(&mut env, result)
}

#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_state")]
pub extern "system" fn state(mut env: JNIEnv, _class: JClass, id: JString) -> jstring {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let session = session()?;
        block(playlist_api::state(&session, &id))
    })();
    to_jstring(&mut env, result)
}

/// -1 when Spotify doesn't report a count; never throws, the count is decoration.
#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_followers")]
pub extern "system" fn followers(mut env: JNIEnv, _class: JClass, id: JString) -> jlong {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let session = session()?;
        block(playlist_api::followers(&session, &id))
    })();
    match result {
        Ok(count) => count,
        Err(e) => {
            warn!("playlist follower count unavailable: {e}");
            -1
        }
    }
}

#[unsafe(export_name = "Java_app_musique_core_PlaylistEditApi_setInLibrary")]
pub extern "system" fn set_in_library(
    mut env: JNIEnv,
    _class: JClass,
    id: JString,
    saved: jni::sys::jboolean,
) {
    let result = (|| {
        let id = string(&mut env, &id)?;
        let uri = format!("spotify:playlist:{}", playlist_api::playlist_id(&id)?);
        let session = session()?;
        block(playlist_api::set_saved(&session, &[uri], saved != 0))
    })();
    unit(&mut env, result);
}
