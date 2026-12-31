//! Experimental JNI wrapper around the pinned OpenECG INT8 codec (codec_v7).
//!
//! Research code only: not for diagnosis or any clinical use. The model is embedded
//! exactly once (the `MODEL` static below); `Codec::v7()` is used in tests only, because
//! calling it from the library would embed a second copy of the model.

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::OnceLock;

use jni_sys::{jbyteArray, jclass, jdoubleArray, jfloatArray, jint, jsize, JNIEnv, JNI_TRUE};
use openecg_core::codec::{Codec, Logits};

/// The pinned INT8 model, embedded exactly once. Provided by the build script through
/// `SWEEPWAVE_ECG_MODEL` (tools/Build-EcgNative.ps1); never committed.
static MODEL: &[u8] = include_bytes!(env!("SWEEPWAVE_ECG_MODEL"));

/// Samples in one window: 10 s at 500 Hz.
pub const SAMPLES: usize = 5000;
const N_FRAME: usize = 4;
const N_BEAT: usize = 6;
const N_RHYTHM: usize = 6;

/// Status codes shared with the Kotlin wrapper (dev.sweepwave.ecg.EcgFailure).
pub const STATUS_OK: i32 = 0;
pub const STATUS_WRONG_LENGTH: i32 = 1;
pub const STATUS_NONFINITE_INPUT: i32 = 2;
pub const STATUS_MODEL_INVALID: i32 = 3;
pub const STATUS_INFERENCE_FAILED: i32 = 4;
pub const STATUS_PANIC: i32 = 5;
pub const STATUS_JNI_ERROR: i32 = 6;

/// The network, parsed once per process from the embedded model.
static CODEC: OnceLock<Option<Codec>> = OnceLock::new();

fn codec() -> Result<&'static Codec, i32> {
    CODEC
        .get_or_init(|| Codec::from_int8_bytes(MODEL).ok())
        .as_ref()
        .ok_or(STATUS_MODEL_INVALID)
}

/// Validate `x` and run the network, or return a status code.
///
/// Upstream `Codec::logits` accepts 1 to 5120 samples and interpolates NaN; we must not.
/// The length must be exactly [`SAMPLES`] and every sample finite before the codec sees
/// anything, and the output is checked (shape and finiteness) before it is returned.
pub fn infer(x: &[f64]) -> Result<Logits, i32> {
    if x.len() != SAMPLES {
        return Err(STATUS_WRONG_LENGTH);
    }
    if !x.iter().all(|v| v.is_finite()) {
        return Err(STATUS_NONFINITE_INPUT);
    }
    let out = codec()?.logits(x).map_err(|_| STATUS_INFERENCE_FAILED)?;
    let all_finite = out
        .frame
        .iter()
        .chain(out.beat.iter())
        .chain(out.rhythm.iter())
        .all(|v| v.is_finite());
    if out.n != SAMPLES
        || out.frame.len() != SAMPLES * N_FRAME
        || out.beat.len() != SAMPLES * N_BEAT
        || out.rhythm.len() != SAMPLES * N_RHYTHM
        || !all_finite
    {
        return Err(STATUS_INFERENCE_FAILED);
    }
    Ok(out)
}

// ---------------------------------------------------------------------------------------------
// JNI: dev.sweepwave.ecg.NativeEcgBridge, whose methods are @JvmStatic external, so the
// second parameter of every export is a jclass.

/// True when the JVM has an exception pending for this thread.
fn exception_pending(env: *mut JNIEnv) -> bool {
    // SAFETY: in jni-sys 0.3, `JNIEnv` is `*const JNINativeInterface_` and native methods
    // receive `*mut JNIEnv`: a pointer to that pointer. The JVM guarantees `env` is valid
    // and `(*env)` is a valid function table for the whole native call. ExceptionCheck only
    // reads the thread's exception state and mutates nothing.
    unsafe {
        let check = (**env).ExceptionCheck.expect("ExceptionCheck missing from the JNI function table");
        check(env) == JNI_TRUE
    }
}

/// Build the byte array of the embedded model, or null on any failure.
unsafe fn model_inner(env: *mut JNIEnv) -> jbyteArray {
    // SAFETY: `env` is the `*mut JNIEnv` the JVM passes to native methods (a pointer to the
    // function-table pointer); `(*env)` is the JVM-provided function table, valid for the
    // duration of this call. NewByteArray/SetByteArrayRegion are the only calls; MODEL is a
    // static byte slice, valid for the whole process.
    let new_array = (**env).NewByteArray.expect("NewByteArray missing from the JNI function table");
    let out = new_array(env, MODEL.len() as jsize);
    if out.is_null() {
        return out;
    }
    let set_region = (**env).SetByteArrayRegion.expect("SetByteArrayRegion missing from the JNI function table");
    set_region(env, out, 0, MODEL.len() as jsize, MODEL.as_ptr() as *const jni_sys::jbyte);
    if exception_pending(env) {
        return std::ptr::null_mut();
    }
    out
}

/// Copy `x` out of the JVM, run the network, and write the three heads back.
/// No output array is written unless inference succeeded.
unsafe fn logits_inner(
    env: *mut JNIEnv,
    x: jdoubleArray,
    frame: jfloatArray,
    beat: jfloatArray,
    rhythm: jfloatArray,
) -> jint {
    // SAFETY: `env` is the `*mut JNIEnv` the JVM passes to native methods; `(*env)` is the
    // JVM-provided function table, valid for the duration of this call. All four arrays are
    // checked non-null and all four lengths are read before any copy. The buffers below are
    // owned by this frame, and the head slices live as long as `logits`. Only
    // Get/SetArrayRegion are used (never the *Critical or *Elements variants), so the JVM may
    // move the arrays at any time.
    if x.is_null() || frame.is_null() || beat.is_null() || rhythm.is_null() {
        return STATUS_JNI_ERROR;
    }
    let get_length = (**env).GetArrayLength.expect("GetArrayLength missing from the JNI function table");
    let n_in = get_length(env, x);
    let n_frame = get_length(env, frame);
    let n_beat = get_length(env, beat);
    let n_rhythm = get_length(env, rhythm);
    if n_in != SAMPLES as jsize {
        return STATUS_WRONG_LENGTH;
    }
    if n_frame != (SAMPLES * N_FRAME) as jsize || n_beat != (SAMPLES * N_BEAT) as jsize || n_rhythm != (SAMPLES * N_RHYTHM) as jsize {
        return STATUS_JNI_ERROR;
    }
    let mut input = vec![0.0f64; n_in as usize];
    let get_region = (**env).GetDoubleArrayRegion.expect("GetDoubleArrayRegion missing from the JNI function table");
    get_region(env, x, 0, n_in, input.as_mut_ptr());
    if exception_pending(env) {
        return STATUS_JNI_ERROR;
    }
    let logits = match infer(&input) {
        Ok(l) => l,
        Err(code) => return code,
    };
    let set_region = (**env).SetFloatArrayRegion.expect("SetFloatArrayRegion missing from the JNI function table");
    set_region(env, frame, 0, n_frame, logits.frame.as_ptr());
    if exception_pending(env) {
        return STATUS_JNI_ERROR;
    }
    set_region(env, beat, 0, n_beat, logits.beat.as_ptr());
    if exception_pending(env) {
        return STATUS_JNI_ERROR;
    }
    set_region(env, rhythm, 0, n_rhythm, logits.rhythm.as_ptr());
    if exception_pending(env) {
        return STATUS_JNI_ERROR;
    }
    STATUS_OK
}

/// nativeModel(): a new byte array with the model bytes, null on failure.
#[no_mangle]
pub extern "system" fn Java_dev_sweepwave_ecg_NativeEcgBridge_nativeModel(env: *mut JNIEnv, _this: jclass) -> jbyteArray {
    // SAFETY: the JVM calls this export with a `*mut JNIEnv` (a pointer to the function-table
    // pointer, valid for the calling thread) and the jclass of the declaring class (the method
    // is @JvmStatic). catch_unwind keeps any panic from crossing the boundary; the release
    // profile uses panic = "unwind" for this reason.
    catch_unwind(AssertUnwindSafe(|| unsafe { model_inner(env) })).unwrap_or(std::ptr::null_mut())
}

/// nativeLogits(double[] x, float[] frame, float[] beat, float[] rhythm): a status code.
#[no_mangle]
pub extern "system" fn Java_dev_sweepwave_ecg_NativeEcgBridge_nativeLogits(
    env: *mut JNIEnv,
    _this: jclass,
    x: jdoubleArray,
    frame: jfloatArray,
    beat: jfloatArray,
    rhythm: jfloatArray,
) -> jint {
    // SAFETY: same as nativeModel; the four array handles belong to the caller's frame.
    // A panic yields STATUS_PANIC (5) instead of crossing the boundary.
    catch_unwind(AssertUnwindSafe(|| unsafe { logits_inner(env, x, frame, beat, rhythm) })).unwrap_or(STATUS_PANIC)
}

// ---------------------------------------------------------------------------------------------
// Tests: run on the host only. Codec::v7() embeds the model a second time in the test
// binary, which is why it never appears above.

#[cfg(test)]
mod tests {
    use super::*;

    /// Deterministic synthetic window: a slow sine plus Gaussian pulses every 60 samples.
    /// No random crate, so every run sees the same input.
    fn synth() -> Vec<f64> {
        let mut x = vec![0.0f64; SAMPLES];
        for (i, v) in x.iter_mut().enumerate() {
            *v = 0.2 * (2.0 * std::f64::consts::PI * (i as f64) / 500.0).sin();
        }
        for k in 0..SAMPLES / 60 {
            let centre = k * 60 + 17;
            for (j, v) in x.iter_mut().enumerate() {
                let d = j as f64 - centre as f64;
                *v += 1.5 * (-0.5 * d * d / 9.0).exp();
            }
        }
        x
    }

    fn bits(l: &Logits) -> (Vec<u32>, Vec<u32>, Vec<u32>) {
        (
            l.frame.iter().map(|v| v.to_bits()).collect(),
            l.beat.iter().map(|v| v.to_bits()).collect(),
            l.rhythm.iter().map(|v| v.to_bits()).collect(),
        )
    }

    #[test]
    fn infer_rejects_wrong_lengths() {
        for &n in &[0usize, 1, 4999, 5001, 5120] {
            assert_eq!(infer(&vec![0.0f64; n]).err(), Some(STATUS_WRONG_LENGTH), "length {n}");
        }
    }

    #[test]
    fn infer_rejects_nonfinite_samples() {
        for &i in &[0usize, 2500, 4999] {
            for bad in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
                let mut x = synth();
                x[i] = bad;
                assert_eq!(infer(&x).err(), Some(STATUS_NONFINITE_INPUT), "index {i}, value {bad}");
            }
        }
    }

    #[test]
    fn infer_shapes_and_bit_parity_with_v7() {
        let x = synth();
        let got = infer(&x).expect("a synthetic finite 5000-sample window must be accepted");
        assert_eq!(got.n, 5000);
        assert_eq!(got.frame.len(), 5000 * 4);
        assert_eq!(got.beat.len(), 5000 * 6);
        assert_eq!(got.rhythm.len(), 5000 * 6);
        let want = Codec::v7().expect("the embedded v7 model").logits(&x).expect("logits on finite input");
        assert_eq!(bits(&got), bits(&want));
    }

    #[test]
    fn two_calls_are_bit_equal() {
        let x = synth();
        let a = bits(&infer(&x).expect("first call"));
        let b = bits(&infer(&x).expect("second call"));
        assert_eq!(a, b);
    }

    #[test]
    fn four_threads_share_the_codec_with_identical_bits() {
        let x = synth();
        let want = bits(&infer(&x).expect("single-thread reference"));
        std::thread::scope(|s| {
            for _ in 0..4 {
                s.spawn(|| {
                    for _ in 0..2 {
                        assert_eq!(bits(&infer(&x).expect("threaded call")), want);
                    }
                });
            }
        });
    }

    #[test]
    fn from_int8_bytes_rejects_a_truncated_or_extended_model() {
        assert!(Codec::from_int8_bytes(&MODEL[..MODEL.len() - 1]).is_err(), "truncated model");
        let mut extended = MODEL.to_vec();
        extended.push(0);
        assert!(Codec::from_int8_bytes(&extended).is_err(), "trailing byte");
    }
}