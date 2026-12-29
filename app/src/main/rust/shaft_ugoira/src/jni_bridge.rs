use std::io::{self, Write};
use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JByteArray, JIntArray, JObject, JObjectArray, JString, JValue};
use jni::sys::{jint, jsize};
use jni::JNIEnv;

use crate::decode::DecodedFrame;
use crate::gif_encode::{encode_frames_to_gif, EncodeCallbacks, EncodeError};

const WRITE_BUFFER_BYTES: usize = 64 * 1024;

struct JniStreamWriter<'local, 'a> {
    env: &'a mut JNIEnv<'local>,
    bridge: &'a JObject<'local>,
    jbuf: JByteArray<'local>,
    buf: Vec<u8>,
}

impl<'local, 'a> JniStreamWriter<'local, 'a> {
    fn new(env: &'a mut JNIEnv<'local>, bridge: &'a JObject<'local>) -> Result<Self, String> {
        let jbuf = env
            .new_byte_array(WRITE_BUFFER_BYTES as jsize)
            .map_err(|e| format!("new_byte_array failed: {e}"))?;
        Ok(Self {
            env,
            bridge,
            jbuf,
            buf: Vec::with_capacity(WRITE_BUFFER_BYTES),
        })
    }

    fn flush_inner(&mut self) -> io::Result<()> {
        if self.buf.is_empty() {
            return Ok(());
        }
        let len = self.buf.len();
        let signed: &[i8] =
            unsafe { std::slice::from_raw_parts(self.buf.as_ptr() as *const i8, len) };
        self.env
            .set_byte_array_region(&self.jbuf, 0, signed)
            .map_err(|e| io::Error::other(format!("set_byte_array_region: {e}")))?;
        self.buf.clear();

        let res = self.env.call_method(
            self.bridge,
            "writeChunk",
            "([BI)V",
            &[JValue::Object(&self.jbuf), JValue::Int(len as jint)],
        );
        match res {
            Ok(_) => Ok(()),
            Err(jni::errors::Error::JavaException) => {
                Err(io::Error::other("Java exception in writeChunk"))
            }
            Err(e) => Err(io::Error::other(format!("writeChunk call failed: {e}"))),
        }
    }
}

impl Write for JniStreamWriter<'_, '_> {
    fn write(&mut self, mut data: &[u8]) -> io::Result<usize> {
        let total = data.len();
        while !data.is_empty() {
            let space = WRITE_BUFFER_BYTES - self.buf.len();
            let take = space.min(data.len());
            self.buf.extend_from_slice(&data[..take]);
            data = &data[take..];
            if self.buf.len() == WRITE_BUFFER_BYTES {
                self.flush_inner()?;
            }
        }
        Ok(total)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.flush_inner()
    }
}

/// Separate JNI callback wrapper so we don't hold two `&mut JNIEnv` borrows simultaneously;
/// instead `JniBridge` implements both `Write` and `EncodeCallbacks` via a single state holder
/// or we pass a unified writer+callback wrapper. Since `encode_frames_to_gif` takes `&mut W` and
/// `&mut C` separately, we keep raw `JNIEnv` handle carefully ONLY on the single calling thread.
///
/// Even cleaner: expose a helper that copies the lightweight `JNIEnv` handle (which is just a
/// pointer to the thread's JNIEnv*) via `env.unsafe_clone()`, since all JNI calls happen strictly
/// sequentially on the single calling thread (never inside `rayon`).
struct JniCallbacks<'local> {
    env: JNIEnv<'local>,
    bridge: JObject<'local>,
}

impl<'local> EncodeCallbacks for JniCallbacks<'local> {
    fn on_progress(&mut self, percent: i32) -> Result<(), EncodeError> {
        match self.env.call_method(
            &self.bridge,
            "reportProgress",
            "(I)V",
            &[JValue::Int(percent as jint)],
        ) {
            Ok(_) => Ok(()),
            Err(jni::errors::Error::JavaException) => Err(EncodeError::Cancelled),
            Err(e) => Err(EncodeError::Internal(format!(
                "reportProgress failed: {e}"
            ))),
        }
    }

    fn fallback_decode(&mut self, path: &str) -> Result<Option<DecodedFrame>, EncodeError> {
        // Scope all JNI local references (jpath + returned byte[]) inside a local frame so
        // hundreds of fallback calls or corrupt frames can never overflow ART's local ref table.
        let bridge = &self.bridge;
        let maybe_bytes = self
            .env
            .with_local_frame(8, |env| -> jni::errors::Result<Option<Vec<u8>>> {
                let jpath = env.new_string(path)?;
                let ret = env.call_method(
                    bridge,
                    "decodeFallbackRgba",
                    "(Ljava/lang/String;)[B",
                    &[JValue::Object(&jpath)],
                )?;
                let obj = ret.l()?;
                if obj.is_null() {
                    return Ok(None);
                }
                let arr = JByteArray::from(obj);
                let bytes = env.convert_byte_array(&arr)?;
                Ok(Some(bytes))
            })
            .map_err(|e| match e {
                jni::errors::Error::JavaException => EncodeError::Cancelled,
                other => EncodeError::Internal(format!("decodeFallbackRgba failed: {other}")),
            })?;

        let Some(bytes) = maybe_bytes else {
            return Ok(None);
        };
        if bytes.len() < 8 {
            return Ok(None);
        }
        let width = u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
        let height = u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]);
        if width == 0 || height == 0 {
            return Ok(None);
        }
        DecodedFrame::from_rgba(width, height, &bytes[8..])
            .map(Some)
            .map_err(EncodeError::Internal)
    }
}

fn encode_impl<'local>(
    env: &mut JNIEnv<'local>,
    paths_arr: JObjectArray<'local>,
    delays_cs_arr: JIntArray<'local>,
    repeat: jint,
    bridge: JObject<'local>,
) -> Result<(), String> {
    let count = env
        .get_array_length(&paths_arr)
        .map_err(|e| format!("get_array_length(paths): {e}"))? as usize;
    let delay_len = env
        .get_array_length(&delays_cs_arr)
        .map_err(|e| format!("get_array_length(delays): {e}"))? as usize;

    if count == 0 || count != delay_len {
        return Err(format!(
            "invalid frame inputs: paths={count}, delays={delay_len}"
        ));
    }

    let mut paths = Vec::with_capacity(count);
    for i in 0..count {
        let elem = env
            .get_object_array_element(&paths_arr, i as jsize)
            .map_err(|e| format!("get_object_array_element({i}): {e}"))?;
        if elem.is_null() {
            return Err(format!("null path at index {i}"));
        }
        let jstr = JString::from(elem);
        let rust_str: String = env
            .get_string(&jstr)
            .map_err(|e| format!("get_string({i}): {e}"))?
            .into();
        let _ = env.delete_local_ref(jstr);
        paths.push(rust_str);
    }

    let mut raw_delays = vec![0i32; count];
    env.get_int_array_region(&delays_cs_arr, 0, &mut raw_delays)
        .map_err(|e| format!("get_int_array_region(delays): {e}"))?;
    let delays_cs: Vec<u16> = raw_delays
        .into_iter()
        .map(|d| d.clamp(1, u16::MAX as i32) as u16)
        .collect();

    let repeat_u16 = repeat.clamp(0, u16::MAX as i32) as u16;

    // Both writer and callbacks run strictly sequentially on this JNI thread.
    let cb_env = unsafe { env.unsafe_clone() };
    let bridge_ref = env
        .new_local_ref(&bridge)
        .map_err(|e| format!("new_local_ref(bridge): {e}"))?;
    let mut callbacks = JniCallbacks {
        env: cb_env,
        bridge: bridge_ref,
    };
    let mut writer = JniStreamWriter::new(env, &bridge)?;

    match encode_frames_to_gif(&paths, &delays_cs, repeat_u16, &mut writer, &mut callbacks) {
        Ok(()) => Ok(()),
        Err(EncodeError::Cancelled) => {
            // Preserve any pending Kotlin exception (e.g. CancellationException / IOException).
            Ok(())
        }
        Err(err) => {
            // If a Java exception is already pending (e.g. IOException from writeChunk), preserve it.
            if env.exception_check().unwrap_or(false) {
                Ok(())
            } else {
                Err(err.to_string())
            }
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_ceui_pixiv_ui_bulk_NativeUgoiraGifEncoder_nativeEncodeGif<'local>(
    mut env: JNIEnv<'local>,
    _class: JObject<'local>,
    paths: JObjectArray<'local>,
    delays_cs: JIntArray<'local>,
    repeat: jint,
    bridge: JObject<'local>,
) {
    let result = catch_unwind(AssertUnwindSafe(|| {
        encode_impl(&mut env, paths, delays_cs, repeat, bridge)
    }));

    match result {
        Ok(Ok(())) => {}
        Ok(Err(msg)) => {
            if !env.exception_check().unwrap_or(false) {
                let _ = env.throw_new("java/lang/IllegalStateException", msg);
            }
        }
        Err(_) => {
            if !env.exception_check().unwrap_or(false) {
                let _ = env.throw_new(
                    "java/lang/IllegalStateException",
                    "native GIF encoder panicked",
                );
            }
        }
    }
}
