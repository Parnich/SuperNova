package dev.supernova.mobile

/**
 * JNI API implemented by crates/supernova-core/src/jni_bridge.rs.
 * Call every method that can wait for network IO from a background thread.
 */
object NativeBridge {
    init {
        System.loadLibrary("supernova_core")
    }

    external fun nativeStartHost(nickname: String, bindAddress: String): String
    external fun nativePollHostEvent(hostId: Long, timeoutMillis: Long): String
    external fun nativeHostApprove(hostId: Long, requestId: Long): String
    external fun nativeHostReject(hostId: Long, requestId: Long)
    external fun nativeStopHost(hostId: Long)

    external fun nativeConnect(nickname: String, address: String): String
    external fun nativeConfirmFingerprint(sessionId: Long, fingerprint: String)
    external fun nativeSendMessage(sessionId: Long, message: String)
    external fun nativeReceiveMessage(sessionId: Long, timeoutMillis: Long): String?
    external fun nativeCloseSession(sessionId: Long)
}
