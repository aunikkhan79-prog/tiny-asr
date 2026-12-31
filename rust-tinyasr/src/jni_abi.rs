//! Minimal zero-dependency Android JNI ABI bindings verified against NDK r27c `jni.h`.
//! Using `NewString` (UTF-16) guarantees lossless Bangla Unicode transport with zero MUTF-8 quirks.

use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int, c_void};

pub type JNIEnv = *mut *const *const c_void;
pub type JClass = *mut c_void;
pub type JString = *mut c_void;
pub type JFloatArray = *mut c_void;
pub type JBoolean = u8;
pub type JInt = i32;
pub type JLong = i64;
pub type JSize = i32;
pub type JChar = u16;

pub const JNI_TRUE: JBoolean = 1;

const SLOT_EXCEPTION_CLEAR: usize = 17;
const SLOT_NEW_STRING: usize = 163;
const SLOT_GET_STRING_UTF_CHARS: usize = 169;
const SLOT_RELEASE_STRING_UTF_CHARS: usize = 170;
const SLOT_GET_ARRAY_LENGTH: usize = 171;
const SLOT_GET_FLOAT_ARRAY_REGION: usize = 205;
const SLOT_EXCEPTION_CHECK: usize = 228;

#[inline]
unsafe fn vtable_fn(env: JNIEnv, slot: usize) -> *const c_void {
    unsafe { *(*env).add(slot) }
}

pub unsafe fn exception_check(env: JNIEnv) -> bool {
    let f: extern "system" fn(JNIEnv) -> JBoolean =
        unsafe { std::mem::transmute(vtable_fn(env, SLOT_EXCEPTION_CHECK)) };
    f(env) != 0
}

pub unsafe fn exception_clear(env: JNIEnv) {
    let f: extern "system" fn(JNIEnv) =
        unsafe { std::mem::transmute(vtable_fn(env, SLOT_EXCEPTION_CLEAR)) };
    f(env);
}

pub unsafe fn get_string(env: JNIEnv, s: JString) -> Result<String, String> {
    if env.is_null() || s.is_null() {
        return Err("Null JNI string argument".to_string());
    }
    let get_fn: extern "system" fn(JNIEnv, JString, *mut JBoolean) -> *const c_char =
        unsafe { std::mem::transmute(vtable_fn(env, SLOT_GET_STRING_UTF_CHARS)) };
    let rel_fn: extern "system" fn(JNIEnv, JString, *const c_char) =
        unsafe { std::mem::transmute(vtable_fn(env, SLOT_RELEASE_STRING_UTF_CHARS)) };

    let ptr = get_fn(env, s, std::ptr::null_mut());
    if ptr.is_null() {
        return Err("GetStringUTFChars returned null".to_string());
    }
    let owned = unsafe { CStr::from_ptr(ptr) }.to_string_lossy().into_owned();
    rel_fn(env, s, ptr);
    Ok(owned)
}

pub unsafe fn new_string_utf16(env: JNIEnv, value: &str) -> JString {
    if env.is_null() {
        return std::ptr::null_mut();
    }
    let utf16: Vec<JChar> = value.encode_utf16().collect();
    let f: extern "system" fn(JNIEnv, *const JChar, JSize) -> JString =
        unsafe { std::mem::transmute(vtable_fn(env, SLOT_NEW_STRING)) };
    f(env, utf16.as_ptr(), utf16.len() as JSize)
}

pub unsafe fn get_float_array_region(
    env: JNIEnv,
    arr: JFloatArray,
    dst: &mut [f32],
) -> Result<(), String> {
    if env.is_null() || arr.is_null() {
        return Err("Null PCM float array".to_string());
    }
    let len_fn: extern "system" fn(JNIEnv, JFloatArray) -> JSize =
        unsafe { std::mem::transmute(vtable_fn(env, SLOT_GET_ARRAY_LENGTH)) };
    let total = len_fn(env, arr);
    if total < dst.len() as JSize {
        return Err(format!(
            "Requested {} samples from float array of length {total}",
            dst.len()
        ));
    }
    let get_fn: extern "system" fn(JNIEnv, JFloatArray, JSize, JSize, *mut f32) =
        unsafe { std::mem::transmute(vtable_fn(env, SLOT_GET_FLOAT_ARRAY_REGION)) };
    get_fn(env, arr, 0, dst.len() as JSize, dst.as_mut_ptr());
    if unsafe { exception_check(env) } {
        unsafe { exception_clear(env) };
        return Err("GetFloatArrayRegion threw JVM exception".to_string());
    }
    Ok(())
}

// Android logcat integration directly via liblog.so
#[cfg(target_os = "android")]
#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_print(prio: c_int, tag: *const c_char, fmt: *const c_char, ...) -> c_int;
}

const LOG_INFO: c_int = 4;
const LOG_ERROR: c_int = 6;
const TAG: &[u8] = b"TinyAsrJni\0";
const FMT: &[u8] = b"%s\0";

pub fn log_info(msg: &str) {
    #[cfg(target_os = "android")]
    if let Ok(c) = CString::new(msg.replace('\0', "")) {
        unsafe {
            __android_log_print(
                LOG_INFO,
                TAG.as_ptr() as *const c_char,
                FMT.as_ptr() as *const c_char,
                c.as_ptr(),
            );
        }
    }
    #[cfg(not(target_os = "android"))]
    let _ = msg;
}

pub fn log_error(msg: &str) {
    #[cfg(target_os = "android")]
    if let Ok(c) = CString::new(msg.replace('\0', "")) {
        unsafe {
            __android_log_print(
                LOG_ERROR,
                TAG.as_ptr() as *const c_char,
                FMT.as_ptr() as *const c_char,
                c.as_ptr(),
            );
        }
    }
    #[cfg(not(target_os = "android"))]
    let _ = msg;
}
