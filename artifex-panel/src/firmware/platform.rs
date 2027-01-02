//! Android owns HTTPS trust, package inspection and PackageInstaller sessions.
#[cfg(target_os = "android")]
pub use android::{call, init};

#[cfg(not(target_os = "android"))]
pub fn call(_: serde_json::Value) -> Result<String, String> {
    Err("Panel installation and online checks require Android.".into())
}

#[cfg(target_os = "android")]
#[allow(unsafe_code)]
mod android {
    use jni::{
        JValue, JavaVM, jni_sig, jni_str,
        objects::{JObject, JString},
        refs::Global,
    };
    use std::sync::OnceLock;
    // Keep an application-context service, never a reference to a destroyed Activity.
    static SERVICE: OnceLock<(JavaVM, Global<JObject>)> = OnceLock::new();
    pub fn init(app: &android_activity::AndroidApp) -> Result<(), String> {
        if SERVICE.get().is_some() {
            return Ok(());
        }
        // SAFETY: AndroidApp owns the activity and VM during this call.
        let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
        let service = vm
            .attach_current_thread(|env| -> jni::errors::Result<_> {
                let raw: jni::sys::jobject = app.activity_as_ptr().cast();
                let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
                let obj = env
                    .call_method(
                        activity,
                        jni_str!("updateService"),
                        jni_sig!("()Ljava/lang/Object;"),
                        &[],
                    )?
                    .l()?;
                env.new_global_ref(obj)
            })
            .map_err(|e| e.to_string())?;
        let _ = SERVICE.set((vm, service));
        Ok(())
    }

    pub fn call(request: serde_json::Value) -> Result<String, String> {
        let (vm, service) = SERVICE.get().ok_or("Android updates unavailable")?;
        let text = vm
            .attach_current_thread(|env| -> jni::errors::Result<String> {
                let arg = env.new_string(request.to_string())?;
                let result = env
                    .call_method(
                        service,
                        jni_str!("request"),
                        jni_sig!("(Ljava/lang/String;)Ljava/lang/String;"),
                        &[JValue::Object(&arg)],
                    )?
                    .l()?;
                env.cast_local::<JString>(result)?.try_to_string(env)
            })
            .map_err(|e| e.to_string())?;
        if let Some(message) = text.strip_prefix("error:") {
            return Err(message.into());
        }
        Ok(text)
    }
}
