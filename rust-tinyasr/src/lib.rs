//! Zero-dependency Android JNI bridge embedding Telegram's `tinyasr` Rust runtime
//! (`https://github.com/dkaraush/tinyasr`).
//!
//! Memory & lifecycle invariants for 4 GB RAM Android devices:
//! - Streams `bn.tzf` from disk via `tinyasr::Models::load_file`, avoiding holding the raw
//!   38 MB checkpoint alongside quantized packed weights in RAM.
//! - Uses `Options { beam: 1, low_cpu: true, .. }` for low-latency CPU-only decoding.
//! - Reuses `pcm_scratch` and `event_scratch` across `transcribeChunk` calls.
//! - Emits compact UTF-16 newline-delimited lines (`C\t<sMs>\t<eMs>\t<text>`, `P\t...`, `E\t...`).
//! - Drops `Session` strictly BEFORE `Models` inside `shutdown()` / `Drop`.
//! - Wraps every JNI entry point in `std::panic::catch_unwind`.

mod jni_abi;

use jni_abi::{
    get_float_array_region, get_string, log_error, log_info, new_string_utf16, JBoolean, JClass,
    JFloatArray, JInt, JLong, JNIEnv, JString, JNI_TRUE,
};
use std::cell::RefCell;
use std::fs;
use std::os::raw::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::Mutex;
use std::time::Instant;
use tinyasr::{Event, Models, Options, Session, Word};

const EXPECTED_SAMPLE_RATE: i32 = 16_000;
const MAX_CHUNK_SAMPLES: usize = EXPECTED_SAMPLE_RATE as usize * 15; // 15 s hard cap
const SCRATCH_INITIAL_CAPACITY: usize = EXPECTED_SAMPLE_RATE as usize * 2;
const BRIDGE_VERSION: &str = "tinyasr-jni/0.2.0 (tinyasr-v10)";

thread_local! {
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

fn set_last_error(msg: impl Into<String>) {
    let s = msg.into();
    log_error(&s);
    LAST_ERROR.with(|cell| *cell.borrow_mut() = s);
}

fn clear_last_error() {
    LAST_ERROR.with(|cell| cell.borrow_mut().clear());
}

fn take_last_error() -> String {
    LAST_ERROR.with(|cell| cell.borrow().clone())
}

fn join_words(words: &[Word]) -> (u64, u64, String) {
    let mut out = String::new();
    let mut start_ms = 0u64;
    let mut end_ms = 0u64;
    for (i, w) in words.iter().enumerate() {
        let s = (w.start.max(0.0) * 1000.0) as u64;
        let e = (w.end.max(0.0) * 1000.0) as u64;
        if i == 0 {
            start_ms = s;
        }
        if e > end_ms {
            end_ms = e;
        }
        if i > 0 && !w.join && !w.text.is_empty() {
            out.push(' ');
        }
        out.push_str(w.text.trim());
    }
    (start_ms, end_ms.max(start_ms), out.trim().to_string())
}

fn format_events(events: Vec<Event>, out: &mut String) {
    out.clear();
    for event in events {
        match event {
            Event::Commit(words) | Event::Replace(words) if !words.is_empty() => {
                let (s, e, txt) = join_words(&words);
                if !txt.is_empty() {
                    if !out.is_empty() {
                        out.push('\n');
                    }
                    out.push_str(&format!("C\t{s}\t{e}\t{}", txt.replace(['\t', '\n'], " ")));
                }
            }
            Event::Partial { open, tail } => {
                let mut combined = Vec::with_capacity(open.len() + tail.len());
                combined.extend_from_slice(&open);
                combined.extend_from_slice(&tail);
                if !combined.is_empty() {
                    let (s, e, txt) = join_words(&combined);
                    if !txt.is_empty() {
                        if !out.is_empty() {
                            out.push('\n');
                        }
                        out.push_str(&format!("P\t{s}\t{e}\t{}", txt.replace(['\t', '\n'], " ")));
                    }
                }
            }
            Event::Eou { at, p } => {
                let at_ms = (at.max(0.0) * 1000.0) as u64;
                if !out.is_empty() {
                    out.push('\n');
                }
                out.push_str(&format!("E\t{at_ms}\t{p:.2}"));
            }
            _ => {}
        }
    }
}

struct EngineSession {
    session: Option<Box<Session<'static>>>,
    models: *mut Models,
    pcm_scratch: Vec<f32>,
    event_scratch: String,
    released: bool,
}

unsafe impl Send for EngineSession {}

impl EngineSession {
    fn open(model_dir: &Path, sample_rate: i32, threads: i32) -> Result<Self, String> {
        if sample_rate != EXPECTED_SAMPLE_RATE {
            return Err(format!(
                "Unsupported sample rate {sample_rate} Hz (TinyASR requires {EXPECTED_SAMPLE_RATE} Hz mono PCM)"
            ));
        }
        if !model_dir.exists() || !model_dir.is_dir() {
            return Err(format!("Model directory does not exist: {}", model_dir.display()));
        }

        let asr_file = find_model_checkpoint(model_dir).ok_or_else(|| {
            format!("No TinyASR .tzf checkpoint found inside {}", model_dir.display())
        })?;
        let vad_file = find_vad_model(model_dir).ok_or_else(|| {
            format!(
                "No silero_vad.onnx found in {} or its parent directory",
                model_dir.display()
            )
        })?;

        let clamped_threads = threads.clamp(1, 4) as usize;
        log_info(&format!(
            "Loading TinyASR: asr={}, vad={}, threads={clamped_threads}",
            asr_file.display(),
            vad_file.display()
        ));

        let mut models = Models::load_file(&asr_file, &vad_file)
            .map_err(|e| format!("Models::load_file failed: {e}"))?;
        models.set_threads(clamped_threads);

        let available_langs = models.langs();
        let chosen_lang = if available_langs.iter().any(|l| l.eq_ignore_ascii_case("bn")) {
            "bn".to_string()
        } else {
            available_langs
                .first()
                .map(|s| (*s).to_string())
                .ok_or_else(|| "Model pack declares no supported languages".to_string())?
        };
        log_info(&format!(
            "TinyASR ready: languages={available_langs:?}, selected={chosen_lang}"
        ));

        let models_ptr = Box::into_raw(Box::new(models));
        let models_ref: &'static Models = unsafe { &*models_ptr };

        let start_clock = Instant::now();
        let opt = Options {
            clock: Some(Box::new(move || start_clock.elapsed().as_secs_f64())),
            decode_rtf: 0.15,
            beam: 1,
            low_cpu: true,
        };

        let session = match Session::new(models_ref, &chosen_lang, opt) {
            Ok(s) => s,
            Err(err) => {
                unsafe { drop(Box::from_raw(models_ptr)) };
                return Err(format!("Session::new failed for '{chosen_lang}': {err}"));
            }
        };

        Ok(Self {
            session: Some(Box::new(session)),
            models: models_ptr,
            pcm_scratch: Vec::with_capacity(SCRATCH_INITIAL_CAPACITY),
            event_scratch: String::with_capacity(512),
            released: false,
        })
    }

    fn push_audio(&mut self, samples: &[f32], is_final: bool) -> Result<String, String> {
        if self.released {
            return Err("TinyASR engine has already been released".to_string());
        }
        let session = self
            .session
            .as_mut()
            .ok_or_else(|| "TinyASR session is not active".to_string())?;

        let events = if is_final {
            if !samples.is_empty() {
                let mut ev = session.push(samples);
                ev.extend(session.finish());
                ev
            } else {
                session.finish()
            }
        } else if samples.is_empty() {
            return Ok(String::new());
        } else {
            session.push(samples)
        };

        format_events(events, &mut self.event_scratch);
        Ok(self.event_scratch.clone())
    }

    fn reset_session(&mut self) -> Result<(), String> {
        if self.released || self.models.is_null() {
            return Ok(());
        }
        self.session.take();
        let models_ref: &'static Models = unsafe { &*self.models };
        let available_langs = models_ref.langs();
        let chosen_lang = if available_langs.iter().any(|l| l.eq_ignore_ascii_case("bn")) {
            "bn"
        } else {
            available_langs.first().copied().unwrap_or("bn")
        };
        let start_clock = Instant::now();
        let opt = Options {
            clock: Some(Box::new(move || start_clock.elapsed().as_secs_f64())),
            decode_rtf: 0.15,
            beam: 1,
            low_cpu: true,
        };
        let next = Session::new(models_ref, chosen_lang, opt)
            .map_err(|e| format!("Session reset failed: {e}"))?;
        self.session = Some(Box::new(next));
        Ok(())
    }

    fn shutdown(&mut self) {
        if self.released {
            return;
        }
        self.released = true;

        // STRICT ORDER: drop Session borrowing Models BEFORE freeing Models.
        if let Some(session) = self.session.take() {
            drop(session);
        }
        if !self.models.is_null() {
            log_info("Releasing TinyASR models from memory");
            unsafe { drop(Box::from_raw(self.models)) };
            self.models = ptr::null_mut();
        }
        self.pcm_scratch.clear();
        self.pcm_scratch.shrink_to_fit();
        self.event_scratch.clear();
        self.event_scratch.shrink_to_fit();
    }
}

impl Drop for EngineSession {
    fn drop(&mut self) {
        self.shutdown();
    }
}

struct EngineHandle {
    session: Mutex<EngineSession>,
}

fn find_model_checkpoint(dir: &Path) -> Option<PathBuf> {
    let preferred = dir.join("bn.tzf");
    if preferred.is_file() {
        return Some(preferred);
    }
    let entries = fs::read_dir(dir).ok()?;
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_file()
            && path
                .extension()
                .and_then(|e| e.to_str())
                .is_some_and(|e| e.eq_ignore_ascii_case("tzf"))
        {
            return Some(path);
        }
    }
    None
}

fn find_vad_model(model_dir: &Path) -> Option<PathBuf> {
    let inside = model_dir.join("silero_vad.onnx");
    if inside.is_file() {
        return Some(inside);
    }
    if let Some(parent) = model_dir.parent() {
        let sibling = parent.join("silero_vad.onnx");
        if sibling.is_file() {
            return Some(sibling);
        }
    }
    None
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_nativebridge_TinyAsrEngine_initEngine(
    env: JNIEnv,
    _class: JClass,
    model_dir: JString,
    sample_rate: JInt,
    threads: JInt,
) -> JLong {
    clear_last_error();

    let result = catch_unwind(AssertUnwindSafe(|| -> Result<JLong, String> {
        let dir_str = unsafe { get_string(env, model_dir) }?;
        let session = EngineSession::open(Path::new(&dir_str), sample_rate, threads)?;
        let handle = Box::new(EngineHandle {
            session: Mutex::new(session),
        });
        Ok(Box::into_raw(handle) as JLong)
    }));

    match result {
        Ok(Ok(ptr_val)) => ptr_val,
        Ok(Err(err)) => {
            set_last_error(err);
            0
        }
        Err(_) => {
            set_last_error("Unexpected panic inside native initEngine");
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_nativebridge_TinyAsrEngine_transcribeChunk(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    pcm_samples: JFloatArray,
    length: JInt,
    is_final_segment: JBoolean,
) -> JString {
    if handle == 0 {
        set_last_error("transcribeChunk called with null native handle");
        return ptr::null_mut();
    }

    let result = catch_unwind(AssertUnwindSafe(|| -> Result<String, String> {
        let len = length.max(0) as usize;
        if len > MAX_CHUNK_SAMPLES {
            return Err(format!(
                "Chunk length {len} exceeds maximum allowed {MAX_CHUNK_SAMPLES} samples"
            ));
        }

        let engine_ref = unsafe { &*(handle as *const c_void as *const EngineHandle) };
        let mut guard = engine_ref
            .session
            .lock()
            .map_err(|_| "TinyASR engine mutex poisoned".to_string())?;

        if len > 0 {
            if guard.pcm_scratch.len() < len {
                guard.pcm_scratch.resize(len, 0.0f32);
            }
            unsafe { get_float_array_region(env, pcm_samples, &mut guard.pcm_scratch[..len]) }?;
        }

        let sample_ptr = guard.pcm_scratch.as_ptr();
        let samples = unsafe { std::slice::from_raw_parts(sample_ptr, len) };
        let is_final = is_final_segment == JNI_TRUE;
        let payload = guard.push_audio(samples, is_final)?;

        if is_final {
            guard.reset_session()?;
        }

        Ok(payload)
    }));

    match result {
        Ok(Ok(payload)) => {
            clear_last_error();
            unsafe { new_string_utf16(env, &payload) }
        }
        Ok(Err(err)) => {
            set_last_error(err);
            ptr::null_mut()
        }
        Err(_) => {
            set_last_error("Unexpected panic inside native transcribeChunk");
            ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_nativebridge_TinyAsrEngine_releaseEngine(
    _env: JNIEnv,
    _class: JClass,
    handle: JLong,
) {
    if handle == 0 {
        return;
    }

    let _ = catch_unwind(AssertUnwindSafe(|| {
        let mut boxed = unsafe { Box::from_raw(handle as *mut c_void as *mut EngineHandle) };
        if let Ok(session) = boxed.session.get_mut() {
            session.shutdown();
        }
        drop(boxed);
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_nativebridge_TinyAsrEngine_nativeGetLastError(
    env: JNIEnv,
    _class: JClass,
) -> JString {
    let err = take_last_error();
    unsafe { new_string_utf16(env, &err) }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_nativebridge_TinyAsrEngine_nativeGetVersion(
    env: JNIEnv,
    _class: JClass,
) -> JString {
    unsafe { new_string_utf16(env, BRIDGE_VERSION) }
}
