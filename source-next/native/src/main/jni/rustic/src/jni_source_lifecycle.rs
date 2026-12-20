use jni::ids::JMethodID;
use jni::objects::{JClass, JObject, JString};
use jni::refs::Global;
use jni::signature::{Primitive, ReturnType};
use jni::{Env, JValue, JavaVM, jni_sig, jni_str};

use crate::mapped_source::SourceLifecycleCallback;

#[derive(Debug)]
pub(crate) struct JniSourceLifecycleCallback {
    vm: JavaVM,
    callback: Global<JObject<'static>>,
    // Keeps the callback class loaded for the cached method IDs.
    _callback_class: Global<JClass<'static>>,
    on_enter_method: JMethodID,
    on_leave_method: JMethodID,
    validate_method: JMethodID,
    read_error_method: JMethodID,
}

impl JniSourceLifecycleCallback {
    pub(crate) fn new(
        env: &mut Env<'_>,
        vm: JavaVM,
        callback: Global<JObject<'static>>,
    ) -> jni::errors::Result<Self> {
        let callback_class = env.get_object_class(&callback)?;
        let on_enter_method = env.get_method_id(
            &callback_class,
            jni_str!("tryEnterSource"),
            jni_sig!("(Ljava/lang/String;)Z"),
        )?;
        let read_error_method = env.get_method_id(
            &callback_class,
            jni_str!("onSourceReadError"),
            jni_sig!("(Ljava/lang/String;)V"),
        )?;
        let on_leave_method = env.get_method_id(
            &callback_class,
            jni_str!("onLeaveSource"),
            jni_sig!("(Ljava/lang/String;)V"),
        )?;
        let validate_method = env.get_method_id(
            &callback_class,
            jni_str!("validateBeforeCommit"),
            jni_sig!("()V"),
        )?;
        let callback_class = env.new_global_ref(&callback_class)?;

        Ok(Self {
            vm,
            callback,
            _callback_class: callback_class,
            on_enter_method,
            on_leave_method,
            validate_method,
            read_error_method,
        })
    }

    fn take_pending_exception_message(env: &mut Env<'_>) -> String {
        let Some(throwable) = env.exception_occurred() else {
            return "Source lifecycle callback failed".to_string();
        };
        env.exception_clear();
        let message = env
            .call_method(
                &throwable,
                jni_str!("getMessage"),
                jni_sig!("()Ljava/lang/String;"),
                &[],
            )
            .ok()
            .and_then(|value| value.l().ok())
            .filter(|object| !object.is_null())
            .and_then(|object| env.cast_local::<JString>(object).ok())
            .map(|text| text.to_string())
            .filter(|text| !text.is_empty());
        if let Some(message) = message {
            return message;
        }
        // getMessage() can itself throw. JNI forbids calling toString() with a pending exception.
        if env.exception_check() {
            env.exception_clear();
        }
        let summary = env
            .call_method(
                &throwable,
                jni_str!("toString"),
                jni_sig!("()Ljava/lang/String;"),
                &[],
            )
            .ok()
            .and_then(|value| value.l().ok())
            .filter(|object| !object.is_null())
            .and_then(|object| env.cast_local::<JString>(object).ok())
            .map(|text| text.to_string())
            .filter(|text| !text.is_empty());
        // Clear any secondary exception raised while formatting the original exception.
        if env.exception_check() {
            env.exception_clear();
        }
        summary.unwrap_or_else(|| "Source lifecycle callback failed".to_string())
    }
}

enum SourceLifecycleError {
    Message(String),
    Jni(jni::errors::Error),
}

impl From<jni::errors::Error> for SourceLifecycleError {
    fn from(error: jni::errors::Error) -> Self {
        Self::Jni(error)
    }
}

impl SourceLifecycleError {
    fn into_message(self) -> String {
        match self {
            Self::Message(message) => message,
            Self::Jni(error) => error.to_string(),
        }
    }
}

impl JniSourceLifecycleCallback {
    fn invoke(
        &self,
        method: JMethodID,
        source: Option<&str>,
        result_type: Primitive,
    ) -> Result<bool, String> {
        self.vm
            .attach_current_thread(|env| -> Result<bool, SourceLifecycleError> {
                let path = source.map(|value| env.new_string(value)).transpose()?;
                let args = path.as_ref().map(|path| JValue::Object(path).as_jni());
                // SAFETY: only tryEnterSource returns a boolean. All except validation take a String.
                // The global class reference pins the method IDs.
                let is_enter = matches!(result_type, Primitive::Boolean);
                let result = unsafe {
                    env.call_method_unchecked(
                        &self.callback,
                        method,
                        ReturnType::Primitive(result_type),
                        args.as_slice(),
                    )
                };
                if env.exception_check() {
                    return Err(SourceLifecycleError::Message(
                        Self::take_pending_exception_message(env),
                    ));
                }
                let value = result?;
                Ok(!is_enter || value.z()?)
            })
            .map_err(SourceLifecycleError::into_message)
    }
}

impl SourceLifecycleCallback for JniSourceLifecycleCallback {
    fn on_enter(&self, source_path: &str) -> Result<bool, String> {
        self.invoke(self.on_enter_method, Some(source_path), Primitive::Boolean)
    }

    fn on_read_error(&self, source_path: &str) -> Result<(), String> {
        self.invoke(self.read_error_method, Some(source_path), Primitive::Void)
            .map(|_| ())
    }

    fn on_leave(&self, source_path: &str) -> Result<(), String> {
        self.invoke(self.on_leave_method, Some(source_path), Primitive::Void)
            .map(|_| ())
    }

    fn validate_before_commit(&self) -> Result<(), String> {
        self.invoke(self.validate_method, None, Primitive::Void)
            .map(|_| ())
    }
}
