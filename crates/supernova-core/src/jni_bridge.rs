//! Narrow JNI adapter for the Android application.
//!
//! All blocking JNI entry points are expected to be called from Android IO
//! threads, never from the Compose main thread. The Tokio runtime is owned by
//! this library and remains alive for the lifetime of the process.

use crate::{connect_address, Host, Identity, IncomingRequest, Session};
use anyhow::{anyhow, Context, Result};
use jni::{
    objects::{JObject, JString},
    sys::{jlong, jstring},
    JNIEnv,
};
use serde::Serialize;
use std::{
    collections::HashMap,
    ptr,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex, OnceLock,
    },
    time::Duration,
};
use tokio::{
    runtime::{Builder, Runtime},
    sync::{mpsc, oneshot, Mutex as AsyncMutex},
    time::timeout,
};

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
static NEXT_ID: AtomicU64 = AtomicU64::new(1);

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("supernova-tokio")
            .build()
            .expect("failed to create SuperNova Tokio runtime")
    })
}

fn registry() -> &'static Mutex<Registry> {
    REGISTRY.get_or_init(|| Mutex::new(Registry::default()))
}

fn next_id() -> u64 {
    NEXT_ID.fetch_add(1, Ordering::Relaxed)
}

#[derive(Default)]
struct Registry {
    hosts: HashMap<u64, HostEntry>,
    sessions: HashMap<u64, Arc<Session>>,
}

struct HostEntry {
    identity: Identity,
    pending: Arc<Mutex<HashMap<u64, IncomingRequest>>>,
    events: Arc<AsyncMutex<mpsc::UnboundedReceiver<HostEvent>>>,
    cancel: Option<oneshot::Sender<()>>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct HostEvent {
    #[serde(rename = "type")]
    event_type: &'static str,
    request_id: u64,
    peer_name: String,
    peer_address: String,
    message: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct HostStarted {
    host_id: u64,
    bind_address: String,
    port: u16,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SessionInfo {
    session_id: u64,
    peer_name: String,
    fingerprint: String,
}

fn add_session(session: Session) -> Result<SessionInfo> {
    let info = SessionInfo {
        session_id: next_id(),
        peer_name: session.peer_name().to_owned(),
        fingerprint: session.fingerprint().to_owned(),
    };
    registry()
        .lock()
        .map_err(|_| anyhow!("session registry is unavailable"))?
        .sessions
        .insert(info.session_id, Arc::new(session));
    Ok(info)
}

fn get_session(session_id: jlong) -> Result<Arc<Session>> {
    let id = u64::try_from(session_id).context("invalid session handle")?;
    registry()
        .lock()
        .map_err(|_| anyhow!("session registry is unavailable"))?
        .sessions
        .get(&id)
        .cloned()
        .ok_or_else(|| anyhow!("session is closed or does not exist"))
}

fn get_host_channels(
    host_id: jlong,
) -> Result<(
    Identity,
    Arc<Mutex<HashMap<u64, IncomingRequest>>>,
    Arc<AsyncMutex<mpsc::UnboundedReceiver<HostEvent>>>,
)> {
    let id = u64::try_from(host_id).context("invalid host handle")?;
    let registry = registry()
        .lock()
        .map_err(|_| anyhow!("host registry is unavailable"))?;
    let host = registry
        .hosts
        .get(&id)
        .ok_or_else(|| anyhow!("host is stopped or does not exist"))?;
    Ok((host.identity.clone(), host.pending.clone(), host.events.clone()))
}

fn java_string(env: &mut JNIEnv<'_>, value: JString<'_>) -> Result<String> {
    let value: String = env
        .get_string(&value)
        .context("reading Java string")?
        .into();
    Ok(value)
}

fn throw_error(env: &mut JNIEnv<'_>, error: impl std::fmt::Display) {
    let _ = env.throw_new("java/lang/IllegalStateException", error.to_string());
}

fn return_json(env: &mut JNIEnv<'_>, value: Result<String>) -> jstring {
    match value {
        Ok(value) => match env.new_string(value) {
            Ok(value) => value.into_raw(),
            Err(error) => {
                throw_error(env, error);
                ptr::null_mut()
            }
        },
        Err(error) => {
            throw_error(env, error);
            ptr::null_mut()
        }
    }
}

fn json<T: Serialize>(value: &T) -> Result<String> {
    serde_json::to_string(value).context("encoding native response")
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeStartHost(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    nickname: JString<'_>,
    bind_address: JString<'_>,
) -> jstring {
    let result = (|| -> Result<String> {
        let nickname = java_string(&mut env, nickname)?;
        let bind_address = java_string(&mut env, bind_address)?;
        let identity = Identity::new(nickname)?;
        let host = Arc::new(runtime().block_on(Host::bind(bind_address.as_str()))?);
        let actual_bind = host.local_addr()?;
        let host_id = next_id();
        let pending = Arc::new(Mutex::new(HashMap::<u64, IncomingRequest>::new()));
        let (event_tx, event_rx) = mpsc::unbounded_channel::<HostEvent>();
        let (cancel_tx, mut cancel_rx) = oneshot::channel::<()>();

        let task_host = host.clone();
        let task_pending = pending.clone();
        runtime().spawn(async move {
            loop {
                tokio::select! {
                    _ = &mut cancel_rx => break,
                    result = task_host.accept_request() => {
                        match result {
                            Ok(request) => {
                                let request_id = next_id();
                                let peer_name = request.peer_name().to_owned();
                                let peer_address = request.peer_address().to_string();
                                match task_pending.lock() {
                                    Ok(mut pending) => { pending.insert(request_id, request); }
                                    Err(_) => {
                                        let _ = event_tx.send(HostEvent {
                                            event_type: "error",
                                            request_id: 0,
                                            peer_name: String::new(),
                                            peer_address: String::new(),
                                            message: "pending request queue is unavailable".into(),
                                        });
                                        break;
                                    }
                                }
                                if event_tx.send(HostEvent {
                                    event_type: "peer_request",
                                    request_id,
                                    peer_name,
                                    peer_address,
                                    message: String::new(),
                                }).is_err() {
                                    break;
                                }
                            }
                            Err(error) => {
                                let _ = event_tx.send(HostEvent {
                                    event_type: "error",
                                    request_id: 0,
                                    peer_name: String::new(),
                                    peer_address: String::new(),
                                    message: error.to_string(),
                                });
                            }
                        }
                    }
                }
            }
        });

        registry()
            .lock()
            .map_err(|_| anyhow!("host registry is unavailable"))?
            .hosts
            .insert(host_id, HostEntry {
                identity,
                pending,
                events: Arc::new(AsyncMutex::new(event_rx)),
                cancel: Some(cancel_tx),
            });

        json(&HostStarted {
            host_id,
            bind_address: actual_bind.ip().to_string(),
            port: actual_bind.port(),
        })
    })();
    return_json(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativePollHostEvent(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    host_id: jlong,
    timeout_ms: jlong,
) -> jstring {
    let result = (|| -> Result<String> {
        let (_, _, events) = get_host_channels(host_id)?;
        let timeout_duration = Duration::from_millis(timeout_ms.clamp(0, 30_000) as u64);
        let event = runtime().block_on(async {
            let mut receiver = events.lock().await;
            timeout(timeout_duration, receiver.recv()).await.ok().flatten()
        });
        match event {
            Some(event) => json(&event),
            None => Ok(String::new()),
        }
    })();
    return_json(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeHostApprove(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    host_id: jlong,
    request_id: jlong,
) -> jstring {
    let result = (|| -> Result<String> {
        let (identity, pending, _) = get_host_channels(host_id)?;
        let request_id = u64::try_from(request_id).context("invalid request handle")?;
        let request = pending
            .lock()
            .map_err(|_| anyhow!("pending request queue is unavailable"))?
            .remove(&request_id)
            .ok_or_else(|| anyhow!("request is no longer pending"))?;
        let session = runtime().block_on(request.accept(&identity))?;

        // This fork is deliberately one-to-one: close the listener after the
        // first approved peer so the host cannot accidentally create extra sessions.
        let host_handle = u64::try_from(host_id).context("invalid host handle")?;
        if let Some(host) = registry()
            .lock()
            .map_err(|_| anyhow!("host registry is unavailable"))?
            .hosts
            .remove(&host_handle)
        {
            if let Some(cancel) = host.cancel {
                let _ = cancel.send(());
            }
        }

        json(&add_session(session)?)
    })();
    return_json(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeHostReject(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    host_id: jlong,
    request_id: jlong,
) {
    let result = (|| -> Result<()> {
        let (_, pending, _) = get_host_channels(host_id)?;
        let request_id = u64::try_from(request_id).context("invalid request handle")?;
        let request = pending
            .lock()
            .map_err(|_| anyhow!("pending request queue is unavailable"))?
            .remove(&request_id)
            .ok_or_else(|| anyhow!("request is no longer pending"))?;
        runtime().block_on(request.reject())?;
        Ok(())
    })();
    if let Err(error) = result {
        throw_error(&mut env, error);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeStopHost(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    host_id: jlong,
) {
    let result = (|| -> Result<()> {
        let host_id = u64::try_from(host_id).context("invalid host handle")?;
        let entry = registry()
            .lock()
            .map_err(|_| anyhow!("host registry is unavailable"))?
            .hosts
            .remove(&host_id)
            .ok_or_else(|| anyhow!("host is already stopped"))?;
        if let Some(cancel) = entry.cancel {
            let _ = cancel.send(());
        }
        Ok(())
    })();
    if let Err(error) = result {
        throw_error(&mut env, error);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeConnect(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    nickname: JString<'_>,
    address: JString<'_>,
) -> jstring {
    let result = (|| -> Result<String> {
        let nickname = java_string(&mut env, nickname)?;
        let address = java_string(&mut env, address)?;
        let identity = Identity::new(nickname)?;
        let address = address.trim();
        if address.is_empty() {
            anyhow::bail!("address must not be empty");
        }
        let session = runtime().block_on(connect_address(address, &identity))?;
        json(&add_session(session)?)
    })();
    return_json(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeConfirmFingerprint(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    session_id: jlong,
    fingerprint: JString<'_>,
) {
    let result = (|| -> Result<()> {
        let fingerprint = java_string(&mut env, fingerprint)?;
        let session = get_session(session_id)?;
        session.confirm_peer_fingerprint(&fingerprint)
    })();
    if let Err(error) = result {
        throw_error(&mut env, error);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeSendMessage(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    session_id: jlong,
    message: JString<'_>,
) {
    let result = (|| -> Result<()> {
        let message = java_string(&mut env, message)?;
        let session = get_session(session_id)?;
        runtime().block_on(session.send(message))
    })();
    if let Err(error) = result {
        throw_error(&mut env, error);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeReceiveMessage(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    session_id: jlong,
    timeout_ms: jlong,
) -> jstring {
    let result = (|| -> Result<Option<String>> {
        let session = get_session(session_id)?;
        let timeout_duration = Duration::from_millis(timeout_ms.clamp(0, 30_000) as u64);
        let outcome = runtime().block_on(async {
            match timeout(timeout_duration, session.recv()).await {
                Ok(Some(message)) => Some(message),
                Ok(None) => None,              // The peer disconnected.
                Err(_) => Some(String::new()), // No message during this poll interval.
            }
        });
        Ok(outcome)
    })();
    match result {
        Ok(Some(message)) => match env.new_string(message) {
            Ok(message) => message.into_raw(),
            Err(error) => {
                throw_error(&mut env, error);
                ptr::null_mut()
            }
        },
        Ok(None) => ptr::null_mut(),
        Err(error) => {
            throw_error(&mut env, error);
            ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_supernova_mobile_NativeBridge_nativeCloseSession(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    session_id: jlong,
) {
    let result = (|| -> Result<()> {
        let session_id = u64::try_from(session_id).context("invalid session handle")?;
        registry()
            .lock()
            .map_err(|_| anyhow!("session registry is unavailable"))?
            .sessions
            .remove(&session_id)
            .ok_or_else(|| anyhow!("session is already closed"))?;
        Ok(())
    })();
    if let Err(error) = result {
        throw_error(&mut env, error);
    }
}
