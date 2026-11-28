# xrcam protocol v2

The wire protocol between this Android camera app (the **server**) and the OpenXR app (the `node-openxr-android-camera-demo` project, the **client**). One WebSocket, `ws://<phone>:<port>/xrcam`, default port **8787**.

Both sides implement it independently: `app/src/main/java/com/nodexr/xrcam/Crypto.kt` + `XrCamServer.kt` on Android, `src/camera-stream/protocol.ts` + `stream-worker.ts` in Node. The test vectors at the end are checked by both test suites (`CryptoTest.kt`, `tests/camera-protocol-smoke.ts`); change them together.

Other clients are the web relays (the `node-openxr-android-camera-web` and `node-openxr-android-camera-ai-web` projects, in their `server/`; the second adds transcription). Each has its own copy of the client code (`shared/xrcam/protocol.ts`, from the demo), so a protocol change is made in each. Each relay holds one link per paired phone and passes the FRAME and AUDIO_DATA plaintexts on to its pages.

## 1. Shared key

`K` is the key typed in the Android settings, as UTF-8 bytes (at least 16 characters; the app's "Generate" button makes 32 random ones). It never crosses the wire.

## 2. Handshake (text frames, JSON)

| Step | Direction | Message |
|---|---|---|
| 1 | s → c | `{"type":"hello","v":2,"serverNonce":"<32 random bytes, base64>"}` |
| 2 | c → s | `{"type":"auth","clientNonce":"<32 random bytes, base64>","mac":"<base64 HMAC-SHA256(K, "xrcam-c" ‖ sN ‖ cN)>"}` |
| 3 | s → c | `{"type":"auth-ok","mac":"<base64 HMAC-SHA256(K, "xrcam-s" ‖ sN ‖ cN)>"}` |

- `sN`, `cN` are the raw nonce bytes; the labels are ASCII.
- The server compares the client's MAC in constant time; on mismatch it closes with code **4401** ("auth failed"). The client checks the server's MAC the same way and closes with 4401 if it is wrong (wrong key, or not an xrcam server).
- A client that has not authenticated within 5 s is closed with **4408**.
- Only one client streams at a time: when a second client authenticates, the first is closed with **4409** ("replaced").
- Any other message before `auth-ok` is a protocol error: close **4400**.
- The client checks `v` and closes with **4400** if it is not the version it speaks (v1 servers chose the stream themselves and started it at once; see section 6).

## 3. Session keys

```
prk  = HMAC-SHA256(salt = sN ‖ cN, K)                       (HKDF-Extract)
kS2C = HMAC-SHA256(prk, "xrcam-v1 s2c" ‖ 0x01)              (HKDF-Expand, 32 bytes)
kC2S = HMAC-SHA256(prk, "xrcam-v1 c2s" ‖ 0x01)
```

## 4. Records (binary frames, after `auth-ok`)

```
counter (8 bytes, big-endian, unsigned) ‖ AES-256-GCM ciphertext ‖ tag (16 bytes)
nonce = 00 00 00 00 ‖ counter        (12 bytes)
no additional authenticated data
```

- Each direction has its own key and its own counter, starting at 0 and increasing by 1 per record.
- A receiver closes with **4400** on a tag failure or a counter that is not exactly the next one (replay, reorder, loss: WebSocket over TCP never legitimately reorders or loses).
- After `auth-ok` text frames are a protocol error.

## 5. Payloads (record plaintext)

First byte is the type. JSON bodies are UTF-8.

| Type | Dir | Body |
|---|---|---|
| `0x03 CAPABILITIES` | s → c | What the phone can stream (section 6). Sent right after `auth-ok`, in answer to `GET_CAPABILITIES`, and again unprompted when a microphone is connected or disconnected (`audio.inputs` changed). A later one updates the client's copy; it is not a new connection, and running streams go on. |
| `0x04 STATE` | s → c | `{"streaming":true,"error":null}`: whether frames are being sent, and why not when something failed (`error` is a sentence for the user, or null). Sent after every `START` (accepted or refused) and `STOP`, and when the camera is lost (another app took it: `streaming` false, `error` says so) or comes back. |
| `0x01 CONFIG` | s → c | `{"codec":"h264","width":960,"height":540,"fps":15,"bitrateBps":2000000,"profile":"high","rotation":90,"native":false}`. Sent when a `START` is accepted, before its first frame, and again whenever the stream changes; frames after it use the new parameters. `fps` is the rate actually sent. When `width`, `height` or `profile` change, the next frame is a keyframe and the client restarts its decoder there. `rotation` is how many degrees clockwise (0, 90, 180, 270) to turn the pictures to show them upright: with `START`'s `"rotation":"auto"` the sensor's mounting plus how the phone is held (as for `JPEG_ORIENTATION`), sent again when the phone turns; with a fixed value, that value. The pictures are always encoded as the sensor gives them. A CONFIG that only changes `rotation` has no keyframe after it, and the client keeps decoding. `native` says whether the camera makes this size itself (section 6). |
| `0x02 FRAME` | s → c | `flags` (1 byte, bit 0 = keyframe) ‖ `ptsUs` (8 bytes, big-endian, microseconds) ‖ one H.264 access unit in Annex-B (start codes). Every keyframe carries SPS and PPS in front of its IDR slice, so any keyframe is a clean entry point. No B-frames: decode order = display order. |
| `0x05 AUDIO_STATE` | s → c | `{"on":true,"codec":"opus","sampleRate":48000,"bitrateBps":24000,"source":"voice_recognition","input":"builtin","thresholdDbfs":-45,"prerollMs":300,"hangoverMs":600,"levels":false,"opusHead":"T3B1c0hlYWQB…","silenced":false,"error":null}`: the audio as it now runs (section 8). Sent after every `AUDIO_START` (accepted or refused) and `AUDIO_STOP`, and when the microphone fails, Android silences it, or its input is disconnected. Off: `{"on":false,"error":null}` (or the reason). |
| `0x06 AUDIO_DATA` | s → c | `flags` (1 byte: bit 0 = first record of a segment, bit 1 = last) ‖ `segment` (4 bytes, big-endian) ‖ `seq` (4 bytes, big-endian) ‖ `ptsUs` (8 bytes, big-endian: capture time of the first sample, microseconds, the phone's monotonic clock) ‖ audio (section 8). |
| `0x07 AUDIO_LEVEL` | s → c | `{"rmsDbfs":-52.3,"peakDbfs":-38.0,"gateOpen":false}`, every ~250 ms while audio runs with `levels` on, whether or not the gate is open: for choosing a threshold. |
| `0x10 REQUEST_KEYFRAME` | c → s | empty. The server asks the encoder for an IDR (`PARAMETER_KEY_REQUEST_SYNC_FRAME`). |
| `0x11 STATS` | c → s | `{"decodedFps":59.8,"droppedFrames":3,"decoder":"vaapi"}`, every ~2 s; shown in the phone's UI. |
| `0x12 GET_CAPABILITIES` | c → s | empty. The server answers with `CAPABILITIES`. |
| `0x13 START` | c → s | `{"width":960,"height":540,"fps":15,"bitrateBps":2000000,"profile":"high","rotation":"auto"}`: start streaming, or change a running stream. `width`/`height` must be one of the capabilities' modes, `fps` a whole number in its `fps` range, `bitrateBps` in `bitrateBps`, `profile` one of `profiles`, `rotation` one of `rotation`. The server answers with `CONFIG` then `STATE` (streaming), or with `STATE` (not streaming, `error` says what was wrong). |
| `0x14 STOP` | c → s | empty. Stop streaming (the connection stays); the server answers with `STATE`. |
| `0x15 AUDIO_START` | c → s | `{"codec":"pcm_s16le","sampleRate":16000,"source":"voice_recognition","input":"builtin","thresholdDbfs":-45,"prerollMs":300,"hangoverMs":600,"levels":false}` (Opus: `"codec":"opus","bitrateBps":24000`): start sending audio, or change it while it runs (section 8). Independent of `START`/`STOP`: audio runs with or without video. The server answers with `AUDIO_STATE`. |
| `0x16 AUDIO_STOP` | c → s | empty. Stop the audio (the microphone is released); the server answers with `AUDIO_STATE`. |

Unknown types are ignored (forward compatibility).

## 6. Capabilities

Nothing is streamed until the client sends `START`, and the client picks the stream from `CAPABILITIES`:

```json
{
  "name": "Living room phone",
  "camera": {"id": "0", "facing": "back", "sensorOrientation": 90},
  "codec": "h264",
  "encoder": "c2.mtk.avc.encoder",
  "profiles": ["high", "baseline"],
  "bitrateBps": {"min": 500000, "max": 50000000},
  "rotation": ["auto", 0, 90, 180, 270],
  "video": {"enabled": true},
  "audio": {"enabled": true, "codecs": ["pcm_s16le", "opus"], "sampleRates": [16000, 24000, 48000],
            "opusBitrateBps": {"min": 6000, "max": 64000}, "sources": ["voice_recognition", "mic"],
            "inputs": [{"id": "builtin", "type": "builtin", "name": "Phone microphone"},
                       {"id": "bt:00:1A:7D:DA:71:13", "type": "bluetooth", "name": "Jabra Elite", "sampleRate": 16000}],
            "thresholdDbfs": {"min": -90, "max": 0}},
  "modes": [
    {"width": 1920, "height": 1080, "native": true, "captureFps": [30], "fps": {"min": 1, "max": 30}},
    {"width": 960, "height": 540, "native": false, "source": {"width": 1920, "height": 1080}, "captureFps": [30], "fps": {"min": 1, "max": 30}}
  ]
}
```

- **`name`** is the one set in the phone's settings (default: the phone's device name), to tell phones apart; free text, at most 64 characters. A client treats a missing one as "".
- **`camera`** is the one chosen in the phone's settings; `sensorOrientation` is how it is mounted (degrees clockwise).
- **A native mode** is a size the camera itself delivers to the encoder (its image processor scales the sensor's whole field of view to it, at no cost).
- **A non-native mode** is a smaller size the encoder accepts but the camera does not offer: the phone captures its `source` (a native mode of exactly the same aspect) and scales it down on the GPU before encoding. Never scaled up. Only offered in common aspects (16:9, 16:10, 4:3, 3:2, 1:1), and not within 8 pixels of a mode already offered (cameras list twins such as 1920x1080 and 1920x1088). Every native mode is offered.
- **`captureFps`** are the rates the camera holds at that size (auto-exposure pinned to them). **`fps`** is the range of whole rates that can be sent: below a capture rate the phone drops frames before encoding, evenly (15 of 30, 10 of 30, …), so a lower rate also saves the encoder's work.
- **Bandwidth** is set by `bitrateBps` (constant bitrate where the encoder allows it): a lower `fps` or a smaller size alone gives each frame more bits rather than sending fewer. Lower the bitrate with them.
- **`video`** says whether the client may ask for video (`START`). Off in the phone's settings: `{"enabled": false, "reason": "off in settings"}` (or `"no camera permission"`); every `START` is then refused (`STATE` error "video is off in the phone's settings"), while `modes` and the rest still describe what the phone could stream. A phone that sends no `video` streams video as before. The phone serves the connection with video and audio both off too: the capabilities then say so.
- **`audio`** says whether the client may turn on the microphone (section 8). Off in the phone's settings: `{"enabled": false, "reason": "off in settings", "codecs": [...], ...}` (or `"no microphone permission"`): the codecs, rates and sources are listed whether it is on or not, and only `enabled` says whether `AUDIO_START` is accepted. A phone without audio support sends no `audio`, which a client treats as not enabled.
- Modes are sorted by area, largest first. The document is the same text the phone's "Show capabilities" button shows.

## 7. Flow control

Neither side queues video without bound; both drop to the next keyframe. Audio is never dropped for video.

- **Server:** when the socket's send buffer holds more than ~2 frames, it drops non-key frames until the next keyframe and requests one from the encoder.
- **Client:** when the oldest frame waiting for the decoder has waited more than 100 ms (or 30 frames wait), it drops every queued frame up to the next keyframe, flushes the decoder and sends `REQUEST_KEYFRAME`. (Age, not count: frames arrive in bursts.)
- **Audio** records are never dropped to make room for video. While audio runs, the server lets one more record wait before it drops video.
- **Audio backlog:** when the socket's send buffer holds more than ~2 s of records, the server ends the current segment (a record with only the last-segment flag) and sends no audio until it has drained; the next speech starts a new segment.

## 8. Audio stream

The phone's microphone, off unless the phone's settings allow it (`audio.enabled`) and the client sends `AUDIO_START`. Meant for speech: a voice gate on the phone sends audio only while someone speaks.

- **Codecs.** `pcm_s16le`: mono, signed 16-bit little-endian samples at `sampleRate` (one of `audio.sampleRates`; 16000 is what speech recognisers such as Whisper take). `opus`: mono, 48 kHz, 20 ms packets at `bitrateBps` (in `audio.opusBitrateBps`); `sampleRate` is always 48000. Opus sends about a tenth of the bytes; the client decodes it (`AUDIO_STATE.opusHead`: the RFC 7845 identification header, base64, for the decoder).
- **Source.** `voice_recognition` (default: Android's capture tuned for speech recognition, little processing) or `mic`.
- **Input.** Which microphone: an `id` from `audio.inputs`, default `builtin` (the phone's own; Android picks among its microphones). The list holds what is connected now, and CAPABILITIES is sent again when it changes. Headsets are listed only when the phone's settings allow them ("Audio (Bluetooth/USB microphones)", off by default); otherwise the list is just `builtin`. An input that is not connected is refused (`input bt:… is not connected`).
  - **Types:** `builtin`, `bluetooth` (a headset's microphone over SCO/HFP, or LE Audio), `usb`, `wired`. Ids are stable while the headset is paired: `builtin`, `wired`, `bt:<address>`, `ble:<address>`, `usb:<address>` (a dual-mode headset can appear as both `bt:` and `ble:`). `name` is the device's name, for people. `sampleRate`, when present, is the link's own rate.
  - **Bluetooth is recorded as a call.** The phone opens the headset's call link (which takes a second or two before audio starts) and records with Android's `voice_communication` source, whatever `source` asks for; `AUDIO_STATE.source` says `voice_communication`. While it runs, the headset is in call mode: music on it pauses and its sound is call quality. SCO carries 8 kHz (CVSD) or 16 kHz (mSBC) audio: any `sampleRate` works, but more than the link's rate adds nothing. Stopping the audio gives the headset back.
  - **Disconnected while it runs:** the audio stops and `AUDIO_STATE` is `{"on":false,"error":"input Jabra Elite disconnected"}`. The phone does not switch to another microphone by itself.
- **Records.** One `AUDIO_DATA` per ~100 ms of audio. PCM: the samples. Opus: up to 5 packets, each `length` (2 bytes, big-endian) ‖ packet. `seq` counts records from 0 since the capture started; `ptsUs` is the capture time of the record's first sample.
- **Voice gate.** The level is the RMS of each 20 ms of audio, in dBFS (0 = full scale; silence floors at -90). The gate opens on a 20 ms frame at or above `thresholdDbfs`, and then sends the `prerollMs` of audio before it first (so the first syllable is not lost), and stays open until the level has stayed below the threshold for `hangoverMs`. Each opening is a **segment**: numbered from 1 in each capture (an `AUDIO_START` that restarts the capture starts again at 1), its first record has flag bit 0, its last bit 1 (possibly a record with no audio, e.g. on `AUDIO_STOP`). Nothing is sent while the gate is closed. `thresholdDbfs: null` sends everything, as one segment from `AUDIO_START` to `AUDIO_STOP`. Ranges: `thresholdDbfs` in `audio.thresholdDbfs`, `prerollMs` 0..1000, `hangoverMs` 0..5000 (multiples of 20 ms are used).
- **Changing it.** An `AUDIO_START` while audio runs changes it: the threshold, pre-roll, hangover and `levels` at once without a break; another codec, rate, bitrate, source or input restarts the capture (an open segment ends first).
- **Silenced.** Android may silence the microphone (its privacy toggle, or another app with priority): the capture then gets zeros, so nothing passes the gate. `AUDIO_STATE.silenced` says so, sent again when it changes.
- **One client.** Audio stops when its client disconnects or is replaced; a new client starts it again.

## 9. Test vectors

```
K          = "xrcam-test-key-0123456789"   (UTF-8)
sN         = 00 01 02 … 1f                 (32 bytes)
cN         = 20 21 22 … 3f                 (32 bytes)
client mac = ba5a851eb600ec9b8bfc4942d977e6451cef278176bf15af61575279d9235c2e
server mac = 68d8db7d7f813172abfd9a46bb960ed2077d58a29dcdd1f37cb2ba53970e9405
kS2C       = 39a423fa59c5392aea65b2b81bd3a065b3e6748b1417f2c3a9d3a83b59f757e3
kC2S       = 265ceb79a2aa534d0d1c9a641fa89d55d006b8319aca59589a20df1477dc3a26
records sealed with kS2C, plaintext 01 ‖ "hello":
  counter 0 = 00000000000000005134384b22f82a3653da3fe724d90c01b6eca1f8e9ad
  counter 1 = 0000000000000001892d20d52ff930c28d7bbd5976b2a199b22811e1b40d
```

kS2C was cross-checked against a stock HKDF (Python `cryptography`).

AUDIO_DATA, flags 01 (segment start), segment 7, seq 258, ptsUs 1000000, PCM samples 1, 32767:

```
06 01 00000007 00000102 00000000000f4240 0100 ff7f
```
