//! JNI for Your Library (LibraryNative.kt): libraryV3 pages, pins and Spotify playlist folders.
//! Every call blocks and throws IllegalStateException with Spotify's reason on failure.
use jni::{
    JNIEnv,
    objects::{JObject, JObjectArray, JString},
    sys::{jboolean, jint, jstring},
};
use librespot_core::Error;

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, Error> {
    env.get_string(value).map(Into::into).map_err(Error::invalid_argument)
}

fn optional(env: &mut JNIEnv, value: &JString) -> Result<Option<String>, Error> {
    if value.is_null() {
        return Ok(None);
    }
    Ok(Some(string(env, value)?).filter(|s| !s.is_empty()))
}

fn strings(env: &mut JNIEnv, array: &JObjectArray) -> Result<Vec<String>, Error> {
    let length = env.get_array_length(array).map_err(Error::internal)?;
    let mut out = Vec::with_capacity(length as usize);
    for index in 0..length {
        let element = env.get_object_array_element(array, index).map_err(Error::internal)?;
        let element = JString::from(element);
        let value = string(env, &element)?;
        env.delete_local_ref(element).map_err(Error::internal)?;
        out.push(value);
    }
    Ok(out)
}

fn block<T>(future: impl Future<Output = Result<T, Error>>) -> Result<T, Error> {
    crate::network_rt().block_on(future)
}

fn session() -> Result<librespot_core::Session, Error> {
    crate::session::with_session(Clone::clone)
}

fn finish(env: &mut JNIEnv, what: &str, result: Result<String, Error>) -> jstring {
    match result {
        Ok(json) => env.new_string(json).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut()),
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalStateException", format!("Cannot {what}: {error}"));
            std::ptr::null_mut()
        }
    }
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_page")]
pub extern "system" fn page(
    mut env: JNIEnv,
    _this: JObject,
    filters: JObjectArray,
    order: JString,
    text_filter: JString,
    folder_uri: JString,
    offset: jint,
    limit: jint,
) -> jstring {
    crate::jni_utils::guard("LibraryNative.page", std::ptr::null_mut(), || {
        let result = (|| {
            let filters = strings(&mut env, &filters)?;
            let order = optional(&mut env, &order)?;
            let text = optional(&mut env, &text_filter)?.unwrap_or_default();
            let folder = optional(&mut env, &folder_uri)?;
            let session = session()?;
            block(crate::library_v3::page(
                &session,
                &filters,
                order.as_deref(),
                &text,
                folder.as_deref(),
                offset.max(0) as u32,
                limit.max(1) as u32,
            ))
        })();
        finish(&mut env, "load Your Library", result)
    })
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_playlistContents")]
pub extern "system" fn playlist_contents(
    mut env: JNIEnv,
    _this: JObject,
    playlist_id: JString,
    track_uris: JObjectArray,
) -> jstring {
    crate::jni_utils::guard("LibraryNative.playlistContents", std::ptr::null_mut(), || {
        let result = (|| {
            let id = string(&mut env, &playlist_id)?;
            let uris = strings(&mut env, &track_uris)?;
            let session = session()?;
            block(crate::library_v3::playlist_contents(&session, &id, &uris))
        })();
        finish(&mut env, "check playlist contents", result)
    })
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_setPinned")]
pub extern "system" fn set_pinned(mut env: JNIEnv, _this: JObject, uri: JString, pinned: jboolean) -> jstring {
    crate::jni_utils::guard("LibraryNative.setPinned", std::ptr::null_mut(), || {
        let result = (|| {
            let uri = string(&mut env, &uri)?;
            let session = session()?;
            block(crate::library_v3::set_pinned(&session, &uri, pinned != 0))
        })();
        finish(&mut env, "change the pin", result)
    })
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_createFolder")]
pub extern "system" fn create_folder(mut env: JNIEnv, _this: JObject, name: JString) -> jstring {
    crate::jni_utils::guard("LibraryNative.createFolder", std::ptr::null_mut(), || {
        let result = (|| {
            let name = string(&mut env, &name)?;
            let session = session()?;
            block(crate::library_v3::create_folder(&session, &name))
        })();
        finish(&mut env, "create the folder", result)
    })
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_renameFolder")]
pub extern "system" fn rename_folder(
    mut env: JNIEnv,
    _this: JObject,
    folder_uri: JString,
    name: JString,
) -> jstring {
    crate::jni_utils::guard("LibraryNative.renameFolder", std::ptr::null_mut(), || {
        let result = (|| {
            let folder = string(&mut env, &folder_uri)?;
            let name = string(&mut env, &name)?;
            let session = session()?;
            block(crate::library_v3::rename_folder(&session, &folder, &name)).map(|_| String::new())
        })();
        finish(&mut env, "rename the folder", result)
    })
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_deleteFolder")]
pub extern "system" fn delete_folder(mut env: JNIEnv, _this: JObject, folder_uri: JString) -> jstring {
    crate::jni_utils::guard("LibraryNative.deleteFolder", std::ptr::null_mut(), || {
        let result = (|| {
            let folder = string(&mut env, &folder_uri)?;
            let session = session()?;
            block(crate::library_v3::delete_folder(&session, &folder)).map(|_| String::new())
        })();
        finish(&mut env, "delete the folder", result)
    })
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_moveToFolder")]
pub extern "system" fn move_to_folder(
    mut env: JNIEnv,
    _this: JObject,
    item_uri: JString,
    folder_uri: JString,
) -> jstring {
    crate::jni_utils::guard("LibraryNative.moveToFolder", std::ptr::null_mut(), || {
        let result = (|| {
            let item = string(&mut env, &item_uri)?;
            let folder = optional(&mut env, &folder_uri)?;
            let session = session()?;
            block(crate::library_v3::move_to_folder(&session, &item, folder.as_deref()))
                .map(|_| String::new())
        })();
        finish(&mut env, "move the item", result)
    })
}

/// Episodes marked as played, as a JSON array of uris.
#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_finishedEpisodes")]
pub extern "system" fn finished_episodes(mut env: JNIEnv, _this: JObject) -> jstring {
    crate::jni_utils::guard("LibraryNative.finishedEpisodes", std::ptr::null_mut(), || {
        let result = (|| {
            let session = session()?;
            let items = block(crate::collection_api::finished_episodes(&session))?;
            let uris: Vec<&str> = items.iter().map(|item| item.uri.as_str()).collect();
            serde_json::to_string(&uris).map_err(Error::internal)
        })();
        finish(&mut env, "load played episodes", result)
    })
}

#[unsafe(export_name = "Java_app_musique_core_library_LibraryNative_setFinished")]
pub extern "system" fn set_finished(
    mut env: JNIEnv,
    _this: JObject,
    uris: JObjectArray,
    finished: jboolean,
) -> jstring {
    crate::jni_utils::guard("LibraryNative.setFinished", std::ptr::null_mut(), || {
        let result = (|| {
            let uris = strings(&mut env, &uris)?;
            let session = session()?;
            block(crate::collection_api::set_finished(&session, &uris, finished != 0))?;
            Ok(String::new())
        })();
        finish(&mut env, "mark the episode", result)
    })
}
