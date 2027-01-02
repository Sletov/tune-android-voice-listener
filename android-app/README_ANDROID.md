# tune-android-voice-listener (Android 7+ offline port)

Offline Android port of the GigaAM streaming recognition logic: connects to one or more TCP audio sources (raw PCM **s16le, mono, 16 kHz**, no headers — same format as this repo) and transcribes on-device using a GigaAM streaming ONNX model (no mic recording).

## What it does
- **Not a microphone app.** It connects as a TCP client to configured sources (`host:port`) and reads raw PCM.
- Supports **multiple sources at once**. Each source is read in its own coroutine; recognized text is tagged with `[host:port]`.
- **Offline** inference via `onnxruntime-android` (CPU). Model files are stored on the device.
- **Text relay by code words**: as soon as a configured code word appears in the recognized speech, the app opens a dialogue with the remote server (`POST /start`) and streams the transcript to it (`POST /text`) until that server ends the dialogue with `POST /stop` back to the app. See [Text relay servers](#text-relay-servers-code-word--dialogue) below.

## Build
1. Open `android-app/` in Android Studio (Giraffe+), JDK 17, Android SDK 34.
2. Build APK: `Build > Build APK(s)`. For CLI builds, generate the wrapper once (`gradle wrapper`) and run `gradlew assembleDebug`.

Min SDK 24 (Android 7) / target SDK 31, compileSdk 34.

## Export the model (one-time, on a PC)
The app needs the **streaming ONNX** export (frontend + step graphs) plus the mel filterbank. From this repo, with the GigaAM env available:

```powershell
# from android-gigaam-voice-relay/android-app
python export_mobile_onnx.py --model v4_rnnt --out model --future-context-ms 320
```

This produces (in `android-app/model/`): `mel_config.json`, `mel_filterbank.json`, `*.streaming.json`, `*_stream_frontend.onnx`, `*_stream_step.onnx`, `*_decoder.onnx`, `*_joint.onnx`, tokenizer `.model`, etc.

The app reads exactly these 8 files from the model directory (prefix `v4_rnnt_dynamic` for `v4_rnnt` with default dynamic context):

```
mel_config.json
mel_filterbank.json
v4_rnnt_dynamic.streaming.json
v4_rnnt_dynamic_stream_frontend.onnx
v4_rnnt_dynamic_stream_step.onnx
v4_rnnt_dynamic_e2e_decoder.onnx
v4_rnnt_dynamic_e2e_joint.onnx
v4_rnnt_dynamic_e2e_tokenizer.model
```

Everything else the export creates (`*_encoder.onnx`, `*_raw_*.onnx`, `*.yaml`, `mel_filterbank.npy`) is not needed on the phone. A ready-to-copy archive `gigaam-v4_rnnt-phone-model.zip` (~227 MB, int8 step graph) with these 8 files is in the repo root.

> Note: the export uses the GigaAM package (sibling `../GigaAM` is auto-detected via `PYTHONPATH`, or set it manually). The export must be done on a machine with torch+gigaam installed; inference on the phone is ONNX-only. With torch ≥ 2.16 (TorchScript removed) the export automatically skips the unused `advance` graph.

## Install model on the phone
Copy the exported `model/` contents anywhere readable by the app (e.g. app's private external dir, no permission needed):

```
/sdcard/Android/data/net.sletov.tunevoicelistener/files/model/
```

(via `adb push model /sdcard/Android/data/net.sletov.tunevoicelistener/files/` or any file manager.)

Alternatively, in **Settings**:
- tap **Import archive** and pick a ZIP file (e.g. `gigaam-v4_rnnt-phone-model.zip`) — it is extracted into the app's own model directory;
- tap **Import folder** and pick the exported model directory using the system file picker: the files are copied into the app's own model directory (no storage permission needed).

You can also type any readable absolute path into **Model directory** and tap **Save**.

## Use
1. Launch the app and open **Settings**. An in-app **Import model instructions** panel (Russian) explains the export/import steps; it can be collapsed with the button above it.
2. Set **Model directory** (type a path), tap **Import folder** to copy a folder via the file picker, or tap **Default path**.
3. Add one or more audio sources (`host`, `port`, default 6000) — the source list is persisted immediately when you add or remove entries (tap a list entry to remove it). Optionally adjust **Speech segmentation → Silence pause, ms** — the pause (default 800, `0` disables) after which a recognition line is closed; it applies immediately, even while recognition is running. Optionally configure **Text relay servers** (host, port, code words, stop words), **End dialogue timeout, s** and **Stop callback port** — the timeout and port values are persisted as soon as you leave the screen, even without pressing Save; see below. **Save** stores the model path, sources and pause, and closes the screen.
4. Tap **Start** on the main screen. The service connects to each configured source. Recognized text appears immediately in the **Recognized text** area and is accumulated in the **Transcription** log, tagged by `[host:port]`; the latest line is also shown in the notification. Reconnects automatically on drops. **Clear** resets the displayed text.

Settings are saved in the app (SharedPreferences) and can be changed while running; saving restarts recognition with the new sources/model.

## Text relay servers (code word → dialogue)

In **Settings → Text relay servers** you can configure any number of remote servers that receive the recognized transcript:

- fields: **host**, **port** (default 80), **code words** and optional **stop words** (each comma separated). One server may have many code/stop words; adding the same `host:port` again merges the new words into the existing entry. Tap a list entry to remove it. The list is persisted immediately and applies to a running service without restart.

### Protocol

The full interaction sequence — microphone source → processor phone → text server (dialogue start, word-by-word streaming, stop-word / server-stop / timeout endings, control-endpoint sound forwarding) — is illustrated in [sequence-diagram.svg](docs/sequence-diagram.svg).

When a code word appears in the recognized text (case-insensitive substring match):

1. `POST http://<host>:<port>/start` — no body. The request is sent **immediately** as soon as the code word appears in the streaming recognition of the current utterance — the app does not wait for the utterance to be finalized. The response must contain the dialogue id: either a bare UUID string or JSON `{"dialogueId": "..."}`. The app remembers it.
2. When the utterance that contained the code word is finalized (silence pause), its full text is sent as `POST http://<host>:<port>/text?id={dialogueId}` with the raw text as the body (`Content-Type: text/plain; charset=utf-8`).
3. Every following finalized line is sent the same way (`POST /text?id={dialogueId}`) **to the same server**.
4. The dialogue ends when the server sends `POST /stop?id={dialogueId}` back to the app. The app listens for that callback on the **stop callback port** of the phone (Settings → *Stop callback port*, default **8080**; `http://<phone-ip>:<port>/stop?id={dialogueId}`). The listener runs only while recognition is active (from Start until Stop); the server side must be able to reach the phone on the local network.
5. While a dialogue is active, no other code word triggers a new dialogue — all text simply continues to the active server.
6. **Stop words**: while a dialogue is active, saying one of the server's code words followed **immediately** by one of the server's stop words ends the dialogue locally, with exactly the same behavior as the server's `POST /stop` (the dialogue is interrupted, the "dialogue finished" signal plays). The pattern is checked as the speech is recognized, so the dialogue is interrupted right away — without waiting for the utterance to be finalized. Only spaces and punctuation may stand between the code word and the stop word — any other word in between invalidates the match (e.g. «железяка отбой» stops the dialogue, «железяка включи свет и отбой» does not). The phrase that contained the received stop word is **not** sent to the server. The app also notifies the server about the interruption: `POST /stop?id={dialogueId}` is sent to the server's host:port (best effort, with retries), so the server side can release the dialogue — the relay server should accept `POST /stop` on its port. Said without an active dialogue, a code word simply starts a new dialogue as usual.
7. **Source control endpoints**: an audio source can carry an optional control endpoint (`controlHost:controlPort`, Settings → Configured sources). When set, `POST /start` is sent to `http://<controlHost>:<controlPort>/start` at the moment the code word is detected (the dialogue start), carrying the detected code word as a URL-encoded query parameter: `.../start?word=<code word>` — a microphone-mode device receiving it plays that word's deterministic R2-D2 sound (see Reliability below). `POST /stop` / `POST /error` / `POST /do` received on the stop callback port for the dialogue this source feeds are forwarded to `.../stop` / `.../error` / `.../do`. The processor-mode phone stays silent for such dialogues — the control host plays the sounds instead.
8. **Action start (`POST /do`)**: before executing a skill matched by the server's code-phrase mapping, the server sends `POST /do` (no body) to the app's stop callback port. The app plays the "action start" sound (three ascending major triad tones) on the device where the dialogue's audio was captured: on the processor phone when the source is local (e.g. the phone's own microphone), otherwise `/do` is forwarded to the source's control endpoint (item 7) — a microphone-mode device plays the sound there. With no dialogue active, the sound plays on the processor phone.

### Reliability

- Each request is attempted up to **3 times** (1 + 2 retries) with a **50 ms** delay between attempts. If `POST /start` never succeeds, the dialogue is not started. If a `POST /text` fails all attempts, the dialogue is terminated.
- Audio signals (R2-D2 style frequency warbles and musical triads) are generated by one shared engine (`R2d2Sounds`), so the same event sounds the same in processor mode and in microphone mode. Blips of every sound are separated by a fixed **150 ms** gap — signals never overlap (playback is serialized on both phones):
  - **Code word detected**: a sound derived from the code word itself — no per-word sound is hardcoded anywhere. The word is normalized (trim, case-insensitive — matching is case-insensitive too), its UTF-8 bytes are hashed (FNV-1a 64-bit) to seed a SplitMix64 PRNG that draws the blip sequence: **exactly 3 frequency sweeps** (mostly rising, durations 60–159 ms — the last one sometimes a longer 220–339 ms "whine" — vibrato), separated by 150 ms. The same word always produces the same sound, on any device, in either mode; the specs of all configured code words are precomputed when the relay starts.
  - **Dialogue finished** (server's `POST /stop` or a stop word): three ascending **major** triad tones (G4–B4–D5).
  - **Dialogue terminated due to an error** (`/start` or `/text` failed): three descending **minor** triad tones (G4–E♭4–C4).
  - **Action start** (server's `POST /do` before executing a mapped skill): three ascending **major** triad tones (C5–E5–G5), quick and high — distinct from the slower, lower done triad (Protocol item 8).
  - Microphone mode plays the same engine's sounds on its HTTP API: `POST /start` plays the generic start pair, or — with `?word=<code word>` (as forwarded by Protocol item 7) — that word's deterministic sound; `POST /stop`, `POST /error` and `POST /do` play the finished / error / action-start signals.
  - When the audio source feeding the dialogue has a control endpoint (Protocol item 7), the corresponding event (`/start` with `?word=`, `/stop`, `/error`, `/do`) is forwarded to it instead of playing on the processor-mode phone — the control host plays the sound there.
- **End dialogue timeout** (Settings → *End dialogue timeout, s*; default 60, `0` = off): if no new text is recognized within this window and the server has not sent `POST /stop`, the dialogue is closed locally (silently, without a signal). The window restarts on every new line streamed to the server, so an active conversation is not cut off. The value is persisted as soon as you leave the Settings screen (even without pressing Save).
- Stopping recognition (Stop button / service stop) also closes an open dialogue.

### Notes

- Relay traffic is plain **HTTP** (the manifest sets `android:usesCleartextTraffic="true"`); prefer servers on the local network or put TLS in front of the server if needed.
- The app must reach the server (`host:port`) outbound, and the server must reach the phone on the configured stop-callback port (default 8080) for `/stop` callbacks. Wi-Fi AP isolation can block the second direction.
- Only one dialogue is active at a time; other code words are ignored while it runs (except the stop-word pattern, which ends the dialogue).

## Background operation & troubleshooting

- **Auto-resume after a kill.** The service remembers whether recognition was running (`was_running` in the app settings). When the system restarts the service (START_STICKY after an OEM battery kill or a "remove task" swipe) or the app is launched again, recognition resumes automatically; an explicit **Stop** clears the flag so an idle app stays idle. On Huawei/Honor and other aggressive OEMs, additionally exempt the app from battery optimization (and allow autostart if the launcher offers it) so the kill itself does not happen in the first place.
- **"Hollow" UI on EMUI (buttons/labels invisible).** Observed in the field on a Huawei (EMUI 10) phone after ~23 h of continuous recognition: the view hierarchy and the audio pipeline stayed alive, but no glyph was drawn in the app window (empty pills, empty log) while the system UI kept rendering normally. Restarting the app process restores the text; the transcript history is kept in the service and reappears after relaunch. If you see this, just restart the app.
- **diag.log size.** The diagnostic log (`Android/data/<pkg>/files/diag.log`) is capped at 4 MB with a single rotation (`diag.log.1`) and is reset on every launch; the high-frequency per-chunk breadcrumbs are written in debuggable builds only. (An older debug build let it grow to 364 MB over 23 h.)
- **Debug logging setting.** Settings → "Debug logging" (off by default). When on, breadcrumbs go to diag.log and the main screen shows the Transcription log. When off, nothing is written to diag.log and the Transcription section is hidden (the recognition itself keeps running); turning it on starts a fresh log.
- **Ambient display setting.** Settings → "Ambient display" (off by default). When on: after 60 s without any touch the whole interface goes pure black (status/navigation bars hidden, AMOLED stays dark) until the next tap; and during an active code-word dialogue a white ring (outline, hollow centre, fully bright) appears in the centre of the screen on the device that owns the dialogue's audio source — it grows out of the screen centre when the dialogue starts, pops (a quick scale pulse) while words are recognized, and shrinks back into the centre and disappears when the dialogue stops (/stop). The processor forwards ring events to the source's control host (POST /circle?event=show|hide|word); a local mic source shows the ring on the processor itself. Recognition is unaffected in both states. Two sub-settings control brightness: "Dim screen to minimum during the idle blackout" (on by default — the window brightness drops to the minimum while the blackout is up) and "Screen brightness with the dialogue ring, %" (default 50 — while the ring is shown the brightness rises to this percentage; outside both states the system brightness is left alone).
- **Microphone capture gain setting.** Settings → "Microphone capture gain, ×" (range 0.5–4.0, default 1.0 = off). Multiplies the amplitude of the samples captured from the phone microphone before recognition / streaming — Android (and Flyme) expose no hardware mic gain to apps, so the boost is done in software (rounded, clamped to the s16 range). Raise it on a device whose mic path is quiet and whose quiet speech is not recognized. Applies in both modes: the microphone-mode stream pushed to the receivers and the processor-mode phone-mic source; applied live, without restarting. With debug logging on, diag.log gets a `mic capture: source=… gain=… rms=… peak=…` line every 5 s (the post-gain level) — a handy reference when picking the value.

## Notes / limitations
- This is a direct port of the streaming/segmentation logic (silence RMS + VAD-by-text heuristic; the silence pause defaults to 800 ms and is configurable in **Settings** → "Silence pause, ms", where 0 disables line closing) but the RNNT greedy decoder in Kotlin is a compact implementation aligned with GigaAM's ONNX streaming graphs; verify on your device/model variant.
- `v4_rnnt` is ~large (hundreds of MB of weights). On-device CPU inference may be slow on low-end phones; prefer a mid/high-end device. Quantized (int8) export can be added if needed.
- The model runs fully offline. Network is used only for the TCP audio source connections and the text relay servers you configure.
- ONNX inputs/outputs are bound positionally in the exact order of GigaAM's Python runtime (`_build_inputs` / `_run`). If you export a different GigaAM model variant whose graph signature differs, check logcat and adapt `runStep` / `runOrdered` in `GigaamOnnxRecognizer.kt`.
