//! JNI entry points for ch.threema.app.offline.SpeechNative.

use jni::JNIEnv;
use jni::objects::{JFloatArray, JObject, JString};
use jni::sys::{jfloat, jlong, jstring};
use std::collections::BTreeMap;
use std::fs;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex};
use tinyasr::{Files, Models, Session, Transcription, Vad, VadState, json};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

// Neither errors nor Rust unwinding may cross JNI. Preserve an exception already raised by ART.
fn call<T: Default>(mut env: JNIEnv, f: impl FnOnce(&mut JNIEnv) -> Result<T>) -> T {
    let message = match catch_unwind(AssertUnwindSafe(|| f(&mut env))) {
        Ok(Ok(value)) => return value,
        Ok(Err(err)) => err.to_string(),
        Err(_) => "Speech inference failed".to_owned(),
    };
    if matches!(env.exception_check(), Ok(false)) {
        let _ = env.throw_new("java/lang/IllegalStateException", message);
    }
    T::default()
}

// IDs, not pointers: release invalidates the handle without invalidating in-flight calls.
// Only operations on the same live session need to serialize during inference.
static NEXT_ID: AtomicI64 = AtomicI64::new(1);
struct Handles<T>(Mutex<BTreeMap<jlong, Arc<T>>>);

impl<T> Handles<T> {
    const fn new() -> Self {
        Self(Mutex::new(BTreeMap::new()))
    }

    fn insert(&self, value: T) -> jlong {
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        self.0.lock().unwrap().insert(id, Arc::new(value));
        id
    }

    fn get(&self, id: jlong) -> Result<Arc<T>> {
        self.0
            .lock()
            .unwrap()
            .get(&id)
            .cloned()
            .ok_or_else(|| "Invalid speech handle".into())
    }

    fn remove(&self, id: jlong) -> Result<()> {
        let removed = self.0.lock().unwrap().remove(&id);
        removed.ok_or("Invalid speech handle")?;
        Ok(())
    }
}

// Session borrows the model's weights. Drop the session before its owning reference,
// including when the caller frees the original model handle first.
self_cell::self_cell! {
    struct Stream {
        owner: Arc<Models>,
        #[not_covariant]
        dependent: Session,
    }
}

static MODELS: Handles<Models> = Handles::new();
static STREAMS: Handles<Mutex<Stream>> = Handles::new();

fn read_model(env: &mut JNIEnv, path: JString) -> Result<Vec<u8>> {
    let path: String = env.get_string(&path)?.into();
    Ok(fs::read(path)?)
}

fn recognizer(env: &mut JNIEnv, id: jlong, language: JString) -> Result<(Arc<Models>, String)> {
    let model = MODELS.get(id)?;
    let language: String = env.get_string(&language)?.into();
    // TinyASR silently tries every language when given an unknown code.
    if !language.is_empty()
        && !model
            .langs()
            .iter()
            .any(|l| l.eq_ignore_ascii_case(&language))
    {
        return Err("Language not available in this speech model".into());
    }
    Ok((model, language))
}

fn samples(env: &JNIEnv, pcm: JFloatArray, limit: usize) -> Result<Vec<f32>> {
    // Copy before running inference so the VM never has to pin a managed array for a long call.
    let n = (env.get_array_length(&pcm)? as usize).min(limit);
    let mut audio = vec![0.0; n];
    if n > 0 {
        env.get_float_array_region(&pcm, 0, &mut audio)?;
    }
    Ok(audio)
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_detect")]
pub extern "system" fn detect(
    env: JNIEnv,
    _: JObject,
    path: JString,
    vad: JString,
    pcm: JFloatArray,
    min_confidence: jfloat,
) -> jstring {
    call(env, |env| {
        // Scan the full caption window, including speech after a long silent lead-in.
        // TinyLID itself limits the *voiced* input to 30 seconds.
        let audio = samples(env, pcm, 37 * tinylid::SAMPLE_RATE as usize)?;
        // Only probe speech: room noise at the start of a recording must not trigger
        // a language download. Preserve a little context around each voiced region.
        const FRAME: usize = 512;
        let vad = Vad::from_onnx(&read_model(env, vad)?)?;
        let mut state = VadState::new();
        let mut speech = Vec::new();
        let mut end = 0;
        let mut voiced = 0;
        for (i, frame) in audio.chunks_exact(FRAME).enumerate() {
            if vad.chunk(&mut state, frame) >= 0.5 {
                let start = end.max(i.saturating_sub(2) * FRAME);
                end = ((i + 3) * FRAME).min(audio.len());
                speech.extend_from_slice(&audio[start..end]);
                voiced += 1;
            }
        }
        if voiced < 4 {
            return Ok(env.new_string("")?.into_raw());
        }
        let model = tinylid::Model::from_bytes(&read_model(env, path)?)?;
        let probs = model.predict(&speech, tinylid::Mode::Fast);
        let code = match model.top(&probs, 1).first() {
            Some(("other" | "nospeech", _)) => "",
            Some(&(code, p)) if p >= min_confidence => code,
            _ => "",
        };
        Ok(env.new_string(code)?.into_raw())
    })
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_load")]
pub extern "system" fn load(
    env: JNIEnv,
    _: JObject,
    model: JString,
    vad: JString,
    paragraphs: JString,
) -> jlong {
    call(env, |env| {
        let mut model = Models::load(Files {
            asr: &read_model(env, model)?,
            vad: &read_model(env, vad)?,
        })?;
        if !paragraphs.is_null() {
            model.set_para(Some(&read_model(env, paragraphs)?))?;
        }
        model.set_threads(2);
        Ok(MODELS.insert(model))
    })
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_free")]
pub extern "system" fn free(env: JNIEnv, _: JObject, model: jlong) {
    call(env, |_| MODELS.remove(model))
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_transcribe")]
pub extern "system" fn transcribe(
    env: JNIEnv,
    _: JObject,
    model: jlong,
    language: JString,
    pcm: JFloatArray,
) -> jstring {
    call(env, |env| {
        let (model, language) = recognizer(env, model, language)?;
        let file = Transcription::new(
            &model,
            &samples(env, pcm, usize::MAX)?,
            &[&language],
            tinyasr::DEFAULT_BEAM,
        );
        let mut output = String::new();
        json::words(&file.flatten().collect::<Vec<_>>(), &mut output);
        Ok(env.new_string(output)?.into_raw())
    })
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_start")]
pub extern "system" fn start(env: JNIEnv, _: JObject, model: jlong, language: JString) -> jlong {
    call(env, |env| {
        let (model, language) = recognizer(env, model, language)?;
        let stream = Stream::new(model, |m| Session::new(m, &[&language], Default::default()));
        Ok(STREAMS.insert(Mutex::new(stream)))
    })
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_push")]
pub extern "system" fn push(env: JNIEnv, _: JObject, id: jlong, pcm: JFloatArray) -> jstring {
    call(env, |env| {
        let stream = STREAMS.get(id)?;
        let audio = samples(env, pcm, usize::MAX)?;
        let events = stream
            .lock()
            .map_err(|_| "Failed speech session")?
            .with_dependent_mut(|_, s| s.push(&audio));
        Ok(env.new_string(json::events_json(&events))?.into_raw())
    })
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_finish")]
pub extern "system" fn finish(env: JNIEnv, _: JObject, id: jlong) -> jstring {
    call(env, |env| {
        let stream = STREAMS.get(id)?;
        let events = stream
            .lock()
            .map_err(|_| "Failed speech session")?
            .with_dependent_mut(|_, s| s.finish());
        Ok(env.new_string(json::events_json(&events))?.into_raw())
    })
}

#[unsafe(export_name = "Java_ch_threema_app_offline_SpeechNative_close")]
pub extern "system" fn close(env: JNIEnv, _: JObject, id: jlong) {
    call(env, |_| STREAMS.remove(id))
}
