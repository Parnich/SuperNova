//! SuperNova's transport/security core for a one-to-one local Wi-Fi chat.
//!
//! This crate deliberately does not manage Android Wi-Fi hotspots. Android owns
//! hotspot activation; the host binds a TCP listener and the peer joins by IP.
//! Before sending messages, both users must compare the displayed fingerprint
//! out-of-band and confirm it with `Session::confirm_peer_fingerprint`.

use anyhow::{anyhow, bail, Context, Result};
use chacha20poly1305::{
    aead::{Aead, KeyInit},
    ChaCha20Poly1305, Nonce,
};
use hkdf::Hkdf;
use rand_core::OsRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    net::SocketAddr,
    sync::{atomic::{AtomicBool, Ordering}, Mutex as StdMutex},
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::{lookup_host, TcpListener, TcpStream},
    sync::{mpsc, oneshot, Mutex as AsyncMutex},
    time::{timeout, Duration},
};
use x25519_dalek::{PublicKey, StaticSecret};
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

const PROTOCOL_VERSION: u8 = 1;
const MAX_FRAME_SIZE: usize = 64 * 1024;
const MAX_MESSAGE_SIZE: usize = 8 * 1024;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);
const HANDSHAKE_MAGIC: &str = "SUPERNOVA-LAN";

/// The nickname that is announced to the other device.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Identity {
    name: String,
}

impl Identity {
    pub fn new(name: impl Into<String>) -> Result<Self> {
        let name = name.into().trim().to_owned();
        let chars = name.chars().count();
        if chars == 0 || chars > 32 || name.chars().any(char::is_control) {
            bail!("nickname must contain 1–32 visible characters");
        }
        Ok(Self { name })
    }

    pub fn name(&self) -> &str {
        &self.name
    }
}

/// A TCP listener for a host phone. One accepted request is handled at a time;
/// the caller can call `accept_request` again to wait for the next peer.
pub struct Host {
    listener: TcpListener,
}

impl Host {
    pub async fn bind(address: impl tokio::net::ToSocketAddrs) -> Result<Self> {
        let listener = TcpListener::bind(address).await.context("binding local TCP listener")?;
        Ok(Self { listener })
    }

    pub fn local_addr(&self) -> Result<SocketAddr> {
        self.listener.local_addr().context("reading listener address")
    }

    pub async fn accept_request(&self) -> Result<IncomingRequest> {
        let (mut stream, address) = self.listener.accept().await.context("accepting TCP peer")?;
        stream.set_nodelay(true).ok();

        let frame = timeout(HANDSHAKE_TIMEOUT, read_frame(&mut stream))
            .await
            .context("peer handshake timed out")??;
        let message: HandshakeMessage = serde_json::from_slice(&frame)
            .context("invalid handshake message")?;

        let HandshakeMessage::Hello {
            magic,
            version,
            name,
            public_key,
        } = message
        else {
            bail!("expected a hello message");
        };

        if magic != HANDSHAKE_MAGIC || version != PROTOCOL_VERSION {
            let _ = write_handshake(
                &mut stream,
                &HandshakeMessage::Reject {
                    reason: "unsupported protocol".into(),
                },
            )
            .await;
            bail!("peer uses an unsupported protocol");
        }

        let peer_identity = Identity::new(name).context("invalid peer nickname")?;
        let public_bytes = decode_public_key(&public_key)?;

        Ok(IncomingRequest {
            stream,
            address,
            peer_identity,
            peer_public_key: public_bytes,
        })
    }
}

/// A connection request awaiting explicit host approval.
pub struct IncomingRequest {
    stream: TcpStream,
    address: SocketAddr,
    peer_identity: Identity,
    peer_public_key: [u8; 32],
}

impl IncomingRequest {
    pub fn peer_name(&self) -> &str {
        self.peer_identity.name()
    }

    pub fn peer_address(&self) -> SocketAddr {
        self.address
    }

    pub async fn reject(mut self) -> Result<()> {
        write_handshake(
            &mut self.stream,
            &HandshakeMessage::Reject {
                reason: "connection declined".into(),
            },
        )
        .await
    }

    pub async fn accept(mut self, identity: &Identity) -> Result<Session> {
        let local_secret = StaticSecret::random_from_rng(OsRng);
        let local_public = PublicKey::from(&local_secret);
        let peer_public = PublicKey::from(self.peer_public_key);
        let shared = local_secret.diffie_hellman(&peer_public);
        if shared.as_bytes().iter().all(|byte| *byte == 0) {
            bail!("peer supplied an invalid X25519 public key");
        }

        let material = derive_material(
            shared.as_bytes(),
            &self.peer_public_key,
            local_public.as_bytes(),
            self.peer_identity.name(),
            identity.name(),
        )?;

        write_handshake(
            &mut self.stream,
            &HandshakeMessage::Welcome {
                magic: HANDSHAKE_MAGIC.into(),
                version: PROTOCOL_VERSION,
                name: identity.name().into(),
                public_key: hex::encode(local_public.as_bytes()),
            },
        )
        .await?;

        Session::start(
            self.stream,
            material,
            self.peer_identity.name().to_owned(),
            true,
        )
    }
}

/// Join a host by its already-resolved IPv4/IPv6 socket address.
pub async fn connect(address: SocketAddr, identity: &Identity) -> Result<Session> {
    let mut stream = timeout(HANDSHAKE_TIMEOUT, TcpStream::connect(address))
        .await
        .context("connection timed out")??;
    stream.set_nodelay(true).ok();

    let local_secret = StaticSecret::random_from_rng(OsRng);
    let local_public = PublicKey::from(&local_secret);

    write_handshake(
        &mut stream,
        &HandshakeMessage::Hello {
            magic: HANDSHAKE_MAGIC.into(),
            version: PROTOCOL_VERSION,
            name: identity.name().into(),
            public_key: hex::encode(local_public.as_bytes()),
        },
    )
    .await?;

    let response_frame = timeout(HANDSHAKE_TIMEOUT, read_frame(&mut stream))
        .await
        .context("host did not answer the handshake")??;
    let response: HandshakeMessage = serde_json::from_slice(&response_frame)
        .context("invalid host response")?;

    let (magic, version, name, public_key) = match response {
        HandshakeMessage::Welcome { magic, version, name, public_key } => {
            (magic, version, name, public_key)
        }
        HandshakeMessage::Reject { reason } => {
            bail!("host rejected the connection: {reason}");
        }
        HandshakeMessage::Hello { .. } => bail!("unexpected hello message from host"),
    };

    if magic != HANDSHAKE_MAGIC || version != PROTOCOL_VERSION {
        bail!("host uses an unsupported protocol");
    }
    let peer_identity = Identity::new(name).context("invalid host nickname")?;
    let peer_public_bytes = decode_public_key(&public_key)?;
    let peer_public = PublicKey::from(peer_public_bytes);
    let shared = local_secret.diffie_hellman(&peer_public);
    if shared.as_bytes().iter().all(|byte| *byte == 0) {
        bail!("host supplied an invalid X25519 public key");
    }

    let material = derive_material(
        shared.as_bytes(),
        local_public.as_bytes(),
        &peer_public_bytes,
        identity.name(),
        peer_identity.name(),
    )?;

    Session::start(
        stream,
        material,
        peer_identity.name().to_owned(),
        false,
    )
}

/// Resolve and connect to an address such as `100.80.0.10:9099` or
/// `phone.example.ts.net:9099`. This lets Android use addresses supplied by
/// mesh VPNs (Tailscale, ZeroTier, NetBird) without embedding a VPN client.
pub async fn connect_address(address: &str, identity: &Identity) -> Result<Session> {
    let resolved = timeout(HANDSHAKE_TIMEOUT, lookup_host(address))
        .await
        .context("address lookup timed out")??;
    let addresses: Vec<SocketAddr> = resolved.collect();
    if addresses.is_empty() {
        bail!("address did not resolve to any IP addresses");
    }

    let mut last_error = None;
    for socket_address in addresses {
        match connect(socket_address, identity).await {
            Ok(session) => return Ok(session),
            Err(error) => last_error = Some(error),
        }
    }

    Err(last_error.unwrap_or_else(|| anyhow!("could not connect to the supplied address")))
}

#[derive(Serialize, Deserialize, Debug)]
#[serde(tag = "type", rename_all = "snake_case")]
enum HandshakeMessage {
    Hello {
        magic: String,
        version: u8,
        name: String,
        public_key: String,
    },
    Welcome {
        magic: String,
        version: u8,
        name: String,
        public_key: String,
    },
    Reject {
        reason: String,
    },
}

async fn write_handshake(stream: &mut TcpStream, message: &HandshakeMessage) -> Result<()> {
    let bytes = serde_json::to_vec(message).context("encoding handshake")?;
    write_frame(stream, &bytes).await
}

fn decode_public_key(encoded: &str) -> Result<[u8; 32]> {
    let bytes = hex::decode(encoded).context("public key is not valid hex")?;
    let key: [u8; 32] = bytes
        .try_into()
        .map_err(|_| anyhow!("public key must be exactly 32 bytes"))?;
    Ok(key)
}

async fn write_frame<W>(writer: &mut W, payload: &[u8]) -> Result<()>
where
    W: AsyncWrite + Unpin,
{
    if payload.is_empty() || payload.len() > MAX_FRAME_SIZE {
        bail!("frame size is outside the permitted range");
    }
    let length = u32::try_from(payload.len()).context("frame is too large")?;
    writer.write_u32(length).await?;
    writer.write_all(payload).await?;
    writer.flush().await?;
    Ok(())
}

async fn read_frame<R>(reader: &mut R) -> Result<Vec<u8>>
where
    R: AsyncRead + Unpin,
{
    let length = reader.read_u32().await.context("reading frame length")? as usize;
    if length == 0 || length > MAX_FRAME_SIZE {
        bail!("received invalid frame length: {length}");
    }
    let mut payload = vec![0_u8; length];
    reader.read_exact(&mut payload).await.context("reading frame payload")?;
    Ok(payload)
}

#[derive(Zeroize, ZeroizeOnDrop)]
struct SessionKey([u8; 32]);

struct SessionMaterial {
    key: SessionKey,
    fingerprint: String,
}

fn derive_material(
    shared_secret: &[u8; 32],
    client_public: &[u8; 32],
    host_public: &[u8; 32],
    client_name: &str,
    host_name: &str,
) -> Result<SessionMaterial> {
    // Canonical ordering is always client then host, on both sides.
    let mut transcript = Vec::with_capacity(96 + client_name.len() + host_name.len());
    transcript.extend_from_slice(HANDSHAKE_MAGIC.as_bytes());
    transcript.push(PROTOCOL_VERSION);
    transcript.extend_from_slice(client_public);
    transcript.extend_from_slice(host_public);
    transcript.extend_from_slice(&(client_name.len() as u16).to_be_bytes());
    transcript.extend_from_slice(client_name.as_bytes());
    transcript.extend_from_slice(&(host_name.len() as u16).to_be_bytes());
    transcript.extend_from_slice(host_name.as_bytes());

    let salt = Sha256::digest(&transcript);
    let hkdf = Hkdf::<Sha256>::new(Some(&salt), shared_secret);
    let mut key = [0_u8; 32];
    hkdf.expand(b"SuperNova LAN chat session key v1", &mut key)
        .map_err(|_| anyhow!("unable to derive session key"))?;

    let mut digest = Sha256::new();
    digest.update(b"SuperNova peer fingerprint v1");
    digest.update(key);
    digest.update(&transcript);
    let fingerprint_bytes = digest.finalize();
    let fingerprint = fingerprint_bytes[..12]
        .iter()
        .map(|byte| format!("{byte:02X}"))
        .collect::<Vec<_>>()
        .chunks(4)
        .map(|chunk| chunk.join(""))
        .collect::<Vec<_>>()
        .join("-");

    transcript.zeroize();
    Ok(SessionMaterial {
        key: SessionKey(key),
        fingerprint,
    })
}

struct OutgoingMessage {
    text: String,
    result: oneshot::Sender<std::result::Result<(), String>>,
}

/// An encrypted one-to-one session. Sending remains locked until the user
/// compares the displayed fingerprint with the other device and confirms it.
pub struct Session {
    peer_name: String,
    fingerprint: String,
    trusted: AtomicBool,
    outgoing: mpsc::Sender<OutgoingMessage>,
    incoming: AsyncMutex<mpsc::Receiver<String>>,
    tasks: StdMutex<Option<(tokio::task::JoinHandle<()>, tokio::task::JoinHandle<()>)>>,
}

impl Session {
    fn start(
        stream: TcpStream,
        material: SessionMaterial,
        peer_name: String,
        local_is_host: bool,
    ) -> Result<Self> {
        let (mut reader, mut writer) = stream.into_split();
        let send_prefix = if local_is_host { *b"HOST" } else { *b"CLNT" };
        let recv_prefix = if local_is_host { *b"CLNT" } else { *b"HOST" };
        let write_key = Zeroizing::new(material.key.0);
        let read_key = Zeroizing::new(material.key.0);
        let (out_tx, mut out_rx) = mpsc::channel::<OutgoingMessage>(64);
        let (in_tx, in_rx) = mpsc::channel::<String>(64);

        let send_task = tokio::spawn(async move {
            let cipher = match ChaCha20Poly1305::new_from_slice(&write_key[..]) {
                Ok(cipher) => cipher,
                Err(_) => return,
            };
            let mut counter = 0_u64;
            while let Some(message) = out_rx.recv().await {
                let result = async {
                    if message.text.as_bytes().len() > MAX_MESSAGE_SIZE {
                        bail!("message exceeds the 8 KiB limit");
                    }
                    let nonce_bytes = make_nonce(send_prefix, counter);
                    let ciphertext = cipher
                        .encrypt(Nonce::from_slice(&nonce_bytes), message.text.as_bytes())
                        .map_err(|_| anyhow!("message encryption failed"))?;
                    write_frame(&mut writer, &ciphertext).await?;
                    counter = counter.checked_add(1).ok_or_else(|| anyhow!("nonce counter exhausted"))?;
                    Ok::<(), anyhow::Error>(())
                }
                .await;
                match result {
                    Ok(()) => { let _ = message.result.send(Ok(())); }
                    Err(error) => {
                        let reason = error.to_string();
                        let _ = message.result.send(Err(reason));
                        break;
                    }
                }
            }
        });

        let receive_task = tokio::spawn(async move {
            let cipher = match ChaCha20Poly1305::new_from_slice(&read_key[..]) {
                Ok(cipher) => cipher,
                Err(_) => return,
            };
            let mut counter = 0_u64;
            loop {
                let ciphertext = match read_frame(&mut reader).await {
                    Ok(frame) => frame,
                    Err(_) => break,
                };
                let nonce_bytes = make_nonce(recv_prefix, counter);
                let plaintext = match cipher.decrypt(Nonce::from_slice(&nonce_bytes), ciphertext.as_ref()) {
                    Ok(plaintext) => plaintext,
                    Err(_) => break,
                };
                counter = match counter.checked_add(1) {
                    Some(next) => next,
                    None => break,
                };
                let text = match String::from_utf8(plaintext) {
                    Ok(text) => text,
                    Err(_) => break,
                };
                if in_tx.send(text).await.is_err() {
                    break;
                }
            }
        });

        // The original key and the task-owned copies are zeroized when their
        // respective owners are dropped.
        Ok(Self {
            peer_name,
            fingerprint: material.fingerprint,
            trusted: AtomicBool::new(false),
            outgoing: out_tx,
            incoming: AsyncMutex::new(in_rx),
            tasks: StdMutex::new(Some((send_task, receive_task))),
        })
    }

    pub fn peer_name(&self) -> &str {
        &self.peer_name
    }

    pub fn fingerprint(&self) -> &str {
        &self.fingerprint
    }

    pub fn is_trusted(&self) -> bool {
        self.trusted.load(Ordering::Acquire)
    }

    /// Confirm only after the user has compared fingerprints on both phones
    /// through a separate trusted channel or face-to-face.
    pub fn confirm_peer_fingerprint(&self, other_device_fingerprint: &str) -> Result<()> {
        let entered = normalize_fingerprint(other_device_fingerprint);
        let expected = normalize_fingerprint(&self.fingerprint);
        if entered != expected {
            bail!("fingerprint mismatch; do not send messages on this session");
        }
        self.trusted.store(true, Ordering::Release);
        Ok(())
    }

    pub async fn send(&self, text: impl Into<String>) -> Result<()> {
        if !self.is_trusted() {
            bail!("verify the peer fingerprint before sending messages");
        }
        let text = text.into();
        if text.trim().is_empty() {
            bail!("message cannot be empty");
        }
        if text.as_bytes().len() > MAX_MESSAGE_SIZE {
            bail!("message exceeds the 8 KiB limit");
        }
        let (result_tx, result_rx) = oneshot::channel();
        self.outgoing
            .send(OutgoingMessage {
                text,
                result: result_tx,
            })
            .await
            .map_err(|_| anyhow!("connection is closed"))?;
        result_rx
            .await
            .map_err(|_| anyhow!("connection closed before the message was sent"))?
            .map_err(|reason| anyhow!(reason))
    }

    pub async fn recv(&self) -> Option<String> {
        self.incoming.lock().await.recv().await
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        // Both TCP halves are owned by background tasks. Abort them when the
        // mobile UI closes a session so repeated reconnects do not leak tasks
        // waiting on a peer that may never send another frame.
        if let Ok(tasks) = self.tasks.get_mut() {
            if let Some((send_task, receive_task)) = tasks.take() {
                send_task.abort();
                receive_task.abort();
            }
        }
    }
}

fn make_nonce(prefix: [u8; 4], counter: u64) -> [u8; 12] {
    let mut nonce = [0_u8; 12];
    nonce[..4].copy_from_slice(&prefix);
    nonce[4..].copy_from_slice(&counter.to_be_bytes());
    nonce
}

fn normalize_fingerprint(value: &str) -> String {
    value
        .chars()
        .filter(|character| character.is_ascii_hexdigit())
        .flat_map(char::to_uppercase)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_invalid_nicknames() {
        assert!(Identity::new(" ").is_err());
        assert!(Identity::new("a\nb").is_err());
        assert!(Identity::new("x".repeat(33)).is_err());
        assert!(Identity::new("Nova").is_ok());
    }

    #[test]
    fn nonce_prefixes_are_directional() {
        assert_ne!(make_nonce(*b"HOST", 0), make_nonce(*b"CLNT", 0));
        assert_ne!(make_nonce(*b"HOST", 0), make_nonce(*b"HOST", 1));
    }

    #[test]
    fn fingerprint_normalization_accepts_spacing() {
        assert_eq!(normalize_fingerprint("AA BB-cc"), "AABBCC");
    }

    #[tokio::test]
    async fn mesh_address_connects_through_hostname_resolution() -> Result<()> {
        let host_identity = Identity::new("Host")?;
        let client_identity = Identity::new("Client")?;
        let host = Host::bind("127.0.0.1:0").await?;
        let address = format!("localhost:{}", host.local_addr()?.port());

        let client_task = tokio::spawn(async move {
            connect_address(&address, &client_identity).await
        });
        let request = timeout(Duration::from_secs(5), host.accept_request())
            .await
            .context("hostname client did not reach the host")??;
        let host_session = request.accept(&host_identity).await?;
        let client_session = client_task.await??;

        assert_eq!(host_session.fingerprint(), client_session.fingerprint());
        Ok(())
    }

    #[tokio::test]
    async fn two_local_peers_derive_same_fingerprint_and_exchange_message() -> Result<()> {
        let host_identity = Identity::new("Host")?;
        let client_identity = Identity::new("Client")?;
        let host = Host::bind("127.0.0.1:0").await?;
        let address = host.local_addr()?;

        let client_task = tokio::spawn(async move { connect(address, &client_identity).await });
        let request = host.accept_request().await?;
        assert_eq!(request.peer_name(), "Client");
        let host_session = request.accept(&host_identity).await?;
        let client_session = client_task.await??;

        assert_eq!(host_session.fingerprint(), client_session.fingerprint());
        assert!(host_session.send("blocked before verification").await.is_err());
        let host_fp = host_session.fingerprint().to_owned();
        let client_fp = client_session.fingerprint().to_owned();
        host_session.confirm_peer_fingerprint(&client_fp)?;
        client_session.confirm_peer_fingerprint(&host_fp)?;

        client_session.send("hello from client").await?;
        assert_eq!(host_session.recv().await.as_deref(), Some("hello from client"));
        host_session.send("hello from host").await?;
        assert_eq!(client_session.recv().await.as_deref(), Some("hello from host"));
        Ok(())
    }
}

// Android JNI adapter. Kept in a separate module so the transport core stays readable.
mod jni_bridge;
