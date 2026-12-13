//! Widevine license and sample-decryption bridge for the AM++ Audio Enhancer
//! "Atmos" module (`com.excent.audioenhancer.atmos.AmdlNative`).
//!
//! Derived from Kyant0/AMDL (https://github.com/Kyant0/AMDL) at commit 01b373d:
//! `rust/src/lib.rs` (JNI exports), `rust/src/drm.rs`, `rust/src/decrypt.rs` and
//! the bundled `test.wvd` device file. AMDL is GPL-3.0; this file is part of
//! Audio Enhancer for AM++ (GPL-3.0).
//!
//! Differences from upstream:
//!   - JNI symbols are bound to `com.excent.audioenhancer.atmos.AmdlNative`;
//!   - every export contains Rust panics (they never unwind into the JVM) and
//!     records a diagnostic message retrievable through `nativeLastError`;
//!   - m4a tagging (mp4ameta) is dropped, and `decrypt_track_samples` returns
//!     the raw sample payloads instead of a rebuilt m4a;
//!   - Java never sees raw pointers: every CDM, license request and decrypted
//!     track lives in an id-keyed table, so a stale or repeated release is
//!     refused instead of freeing memory twice;
//!   - the protection boxes are read more strictly (`decrypt.rs`): a `tenc` box
//!     of 16 bytes or more yields its per-sample IV size, the standard and the
//!     upstream constant-IV layouts are both accepted, a `senc` box must be
//!     consumed exactly by the IV size, and a `cenc` constant IV is honoured;
//!   - `stream.rs` (not present upstream) decrypts an asset while it is received:
//!     `nativeOpenTrackStream`, `nativeFeedTrackStream`, `nativeFinishTrackStream`,
//!     `nativeTakeStreamPayload` and `nativeTakeStreamSizes` release every sample as
//!     soon as its bytes have arrived, whatever the size of the fragments.
//!
//! None of these exports throws; a failure yields a null handle / null array so
//! the Kotlin caller can log the reason and fall back to native playback.

#![allow(non_snake_case)]

mod decrypt;
mod drm;
mod stream;

use jni::objects::{JByteArray, JClass, JIntArray, JString};
use jni::sys::{jboolean, jint, jlong};
use jni::{AttachGuard, EnvUnowned};
use std::any::Any;
use std::cell::RefCell;
use std::collections::HashMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock};
use widevine::{Cdm, CdmLicenseRequest};

/// Ownership transferred to Java in steps: the payload and the sample-size table
/// are taken separately, then the box is released.
struct DecryptedTrack {
    payload: Option<Vec<u8>>,
    sizes: Option<Vec<jint>>,
}

thread_local! {
    static LAST_ERROR: RefCell<Option<String>> = const { RefCell::new(None) };
}

type NativeResult<T> = Result<T, String>;

fn record(message: String) {
    LAST_ERROR.with_borrow_mut(|slot| *slot = Some(message));
}

/// Runs `operation`, turning every error and every panic into a diagnostic
/// message and returning `fallback` instead.
fn guarded<T>(fallback: T, operation: impl FnOnce() -> NativeResult<T>) -> T {
    LAST_ERROR.with_borrow_mut(|slot| *slot = None);
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(value)) => value,
        Ok(Err(message)) => {
            record(message);
            fallback
        }
        Err(panic) => {
            let detail = if let Some(text) = panic.downcast_ref::<&str>() {
                (*text).to_string()
            } else if let Some(text) = panic.downcast_ref::<String>() {
                text.clone()
            } else {
                "unknown panic payload".to_string()
            };
            record(format!("native panic: {detail}"));
            fallback
        }
    }
}

fn get_env(env: EnvUnowned) -> AttachGuard {
    unsafe { AttachGuard::from_unowned(env.into_raw()) }
}

fn describe(error: impl std::fmt::Display) -> String {
    error.to_string()
}

/// Objects handed to Java live in this table under ids that only grow, so a
/// stale id can never alias a newer object. Releasing twice is a no-op and
/// using a released handle reports an error instead of touching freed memory.
fn handles() -> &'static Mutex<HashMap<u64, Box<dyn Any + Send>>> {
    static LIVE: OnceLock<Mutex<HashMap<u64, Box<dyn Any + Send>>>> = OnceLock::new();
    LIVE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn lock_handles() -> MutexGuard<'static, HashMap<u64, Box<dyn Any + Send>>> {
    handles().lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn insert_handle(value: Box<dyn Any + Send>) -> jlong {
    static NEXT_ID: AtomicU64 = AtomicU64::new(1);
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    lock_handles().insert(id, value);
    id as jlong
}

fn handle_id(ptr: jlong) -> NativeResult<u64> {
    u64::try_from(ptr)
        .ok()
        .filter(|id| *id != 0)
        .ok_or_else(|| "handle is null or invalid".to_string())
}

/// Runs `operation` on the live object behind a handle. The table stays locked
/// for the call, so a concurrent release cannot free the object in use; the
/// lock is not reentrant, so `operation` must not register another handle.
fn with_handle<T: 'static, R>(
    ptr: jlong,
    operation: impl FnOnce(&mut T) -> NativeResult<R>,
) -> NativeResult<R> {
    let mut table = lock_handles();
    let value = table
        .get_mut(&handle_id(ptr)?)
        .ok_or_else(|| "stale handle (already released)".to_string())?;
    let typed = value
        .downcast_mut::<T>()
        .ok_or_else(|| "handle refers to a different kind of object".to_string())?;
    operation(typed)
}

fn release(ptr: jlong) {
    if let Ok(id) = handle_id(ptr) {
        lock_handles().remove(&id);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeCreateCdm<'a>(
    _env: EnvUnowned<'a>,
    _class: JClass<'a>,
) -> jlong {
    guarded(0, || {
        drm::create_cdm()
            .map(|cdm| insert_handle(Box::new(cdm)))
            .ok_or_else(|| "CDM creation failed (device file rejected)".to_string())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeReleaseCdm<'a>(
    _env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) {
    release(ptr);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeCreateLicenseRequest<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    cdm_ptr: jlong,
    pssh: JByteArray<'a>,
) -> jlong {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(0, || {
        let pssh = env.convert_byte_array(&pssh).map_err(describe)?;
        if pssh.is_empty() {
            return Err("PSSH is empty".to_string());
        }
        // The new request is registered after the lookup, never under the table lock.
        let request = with_handle(cdm_ptr, |cdm: &mut Cdm| {
            drm::create_cdm_license_request(cdm, &pssh)
                .map(Box::new)
                .ok_or_else(|| "license request creation failed".to_string())
        })?;
        Ok(insert_handle(request))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeReleaseLicenseRequest<'a>(
    _env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) {
    release(ptr);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeGetChallenge<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    request_ptr: jlong,
) -> JByteArray<'a> {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(JByteArray::null(), || {
        let challenge = with_handle(request_ptr, |request: &mut CdmLicenseRequest| {
            drm::get_challenge(request).ok_or_else(|| "challenge unavailable".to_string())
        })?;
        env.byte_array_from_slice(&challenge).map_err(describe)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeGetContentKey<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    request_ptr: jlong,
    license: JByteArray<'a>,
) -> JByteArray<'a> {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(JByteArray::null(), || {
        let license = env.convert_byte_array(&license).map_err(describe)?;
        let key = with_handle(request_ptr, |request: &mut CdmLicenseRequest| {
            drm::get_content_key(request, &license)
                .ok_or_else(|| "license response contained no content key".to_string())
        })?;
        env.byte_array_from_slice(&key).map_err(describe)
    })
}

/// Decrypts a whole asset and returns an owned handle; take the payload with
/// `nativeTakePayload` and the per-sample byte sizes with `nativeTakeSizes`,
/// then call `nativeReleaseTrack`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeDecryptTrack<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    key: JByteArray<'a>,
    data: JByteArray<'a>,
) -> jlong {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(0, || {
        let key: [u8; 16] = env
            .convert_byte_array(&key)
            .map_err(describe)?
            .try_into()
            .map_err(|_| "content key must be 16 bytes".to_string())?;
        let data = env.convert_byte_array(&data).map_err(describe)?;
        let (payload, sizes) = decrypt::decrypt_track_samples(&key, data).map_err(describe)?;
        let sizes = sizes.into_iter().map(|size| size as jint).collect();
        Ok(insert_handle(Box::new(DecryptedTrack {
            payload: Some(payload),
            sizes: Some(sizes),
        })))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeTakePayload<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) -> JByteArray<'a> {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(JByteArray::null(), || {
        let payload = with_handle(ptr, |track: &mut DecryptedTrack| {
            track
                .payload
                .take()
                .ok_or_else(|| "payload already taken".to_string())
        })?;
        env.byte_array_from_slice(&payload).map_err(describe)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeTakeSizes<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) -> JIntArray<'a> {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(JIntArray::null(), || {
        let sizes = with_handle(ptr, |track: &mut DecryptedTrack| {
            track
                .sizes
                .take()
                .ok_or_else(|| "sizes already taken".to_string())
        })?;
        let array = env.new_int_array(sizes.len()).map_err(describe)?;
        array.set_region(env, 0, &sizes).map_err(describe)?;
        Ok(array)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeReleaseTrack<'a>(
    _env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) {
    release(ptr);
}

/// Opens a decryptor for an asset that is still being received: feed it with
/// `nativeFeedTrackStream`, take what it decrypted with `nativeTakeStreamPayload` and
/// `nativeTakeStreamSizes`, close the input with `nativeFinishTrackStream`, then call
/// `nativeReleaseTrackStream`. The key is wiped once the cipher is built.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeOpenTrackStream<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    key: JByteArray<'a>,
) -> jlong {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(0, || {
        let mut key: [u8; 16] = env
            .convert_byte_array(&key)
            .map_err(describe)?
            .try_into()
            .map_err(|_| "content key must be 16 bytes".to_string())?;
        let stream = stream::TrackStream::new(&key);
        key.fill(0);
        Ok(insert_handle(Box::new(stream)))
    })
}

/// Appends `[offset, offset + length)` of `data` and returns how many samples became
/// available, or -1 with the reason in `nativeLastError`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeFeedTrackStream<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
    data: JByteArray<'a>,
    offset: jint,
    length: jint,
) -> jint {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(-1, || {
        let data = env.convert_byte_array(&data).map_err(describe)?;
        let start = usize::try_from(offset).map_err(|_| "offset is negative".to_string())?;
        let length = usize::try_from(length).map_err(|_| "length is negative".to_string())?;
        let end = start.checked_add(length).ok_or_else(|| "chunk range overflow".to_string())?;
        let chunk = data
            .get(start..end)
            .ok_or_else(|| "chunk lies outside the array".to_string())?;
        let count = with_handle(ptr, |stream: &mut stream::TrackStream| {
            stream.feed(chunk).map_err(describe)
        })?;
        jint::try_from(count).map_err(|_| "too many samples in one chunk".to_string())
    })
}

/// The last byte was fed. False, with the reason in `nativeLastError`, when the
/// asset ends inside a box or a fragment.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeFinishTrackStream<'a>(
    _env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) -> jboolean {
    guarded(false, || {
        with_handle(ptr, |stream: &mut stream::TrackStream| {
            stream.finish().map_err(describe)
        })?;
        Ok(true)
    })
}

/// The bytes of the samples decrypted since the last call; empty when there are none.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeTakeStreamPayload<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) -> JByteArray<'a> {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(JByteArray::null(), || {
        let payload = with_handle(ptr, |stream: &mut stream::TrackStream| {
            Ok(stream.take_output())
        })?;
        env.byte_array_from_slice(&payload).map_err(describe)
    })
}

/// The byte sizes of the samples of the payload just taken, in the same order.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeTakeStreamSizes<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) -> JIntArray<'a> {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    guarded(JIntArray::null(), || {
        let sizes: Vec<jint> =
            with_handle(ptr, |stream: &mut stream::TrackStream| Ok(stream.take_sizes()))?
                .into_iter()
                .map(|size| size as jint)
                .collect();
        let array = env.new_int_array(sizes.len()).map_err(describe)?;
        array.set_region(env, 0, &sizes).map_err(describe)?;
        Ok(array)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeReleaseTrackStream<'a>(
    _env: EnvUnowned<'a>,
    _class: JClass<'a>,
    ptr: jlong,
) {
    release(ptr);
}

/// Human-readable reason for the most recent failed call on this thread.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_excent_audioenhancer_atmos_AmdlNative_nativeLastError<'a>(
    env: EnvUnowned<'a>,
    _class: JClass<'a>,
) -> JString<'a> {
    let mut guard = get_env(env);
    let env = guard.borrow_env_mut();
    let message = LAST_ERROR.with_borrow(|slot| slot.clone());
    guarded(JString::null(), || match message {
        Some(text) => env.new_string(text).map_err(describe),
        None => Ok(JString::null()),
    })
}
