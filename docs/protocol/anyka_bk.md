# Anyka and BK WiFi car protocol spec (clean-room reference)

Source root: `apk/src/sources/`. All paths below are relative to `com/netopsun/`.
Line numbers are those of the jadx output (`cat -n`).

**Native code:** none of these two families uses JNI. Everything here is plain Java sockets.
The only native piece is the decoder: frames are handed to ijkplayer/ffmpeg (`libijkffmpeg_gx.so`)
with `iformat` = `"h264"` or `"mjpeg"` (`ijkvideoview/widget/media/IjkVideoView.java:1389,1811`).
ffmpeg's raw `h264` demuxer expects an **Annex-B** byte stream (00 00 00 01 start codes). You can feed
the frames to `MediaCodec` (`video/avc`) or decode the JPEGs with `BitmapFactory`.

Integers are **little-endian** unless stated otherwise.

---

## 0. Common framework behaviour (deviceshub/base)

### ConnectHandler (`deviceshub/base/ConnectHandler.java`)
- There is a single looper thread, and it handles the messages for all three channels one at a time:
  CONNECT_VIDEO=101, DISCONNECT_VIDEO=102, RECONNECT_VIDEO=103, CONNECT_CMD=104/105/106, CONNECT_RxTx=107/108/109 (lines 11-19).
- CONNECT_x (lines 45-65, 89-105, 129-145): if `!isConnected()`, call `connectInternal()`. If it returns < 0,
  the handler re-posts CONNECT after **50 ms**, but only while `shouldRetryConnect()` is true (lines 182-188, 224-230, 266-272).
  `shouldRetryConnect` keeps a counter that `connect()` resets to 0. When `setShouldReconnectTimes(-1)` is set, retries are unlimited (1e9).
- RECONNECT_x (lines 77-88 etc.): call `disconnectInternal()`, then post CONNECT 10 ms later.
- Because it is one thread, a blocking `connectInternal` (for example a 5 s TCP connect timeout) holds up the other channels.

### How ControlActivity drives the families (`car/activitys/ControlActivity.java`)
`onCreate`:
- Line 302: `setVideoDefaultQuality(Constants.getIs720PPreview ? 1 : 2)`. The preference `is720p` **defaults to true**
  (`car/Constants.java:61-62`), so quality = **1 (720p)** by default. Anyka uses this value. BK ignores it (no-op in the base class).
- Lines 303-304: an Anyka "voice board" (IP contains 192.168.10) whose SSID contains `LH Voice Car-2.4G-` is forced to quality 2.
  In practice this rarely applies, because `wifiName` is still `""` at that point (it is only assigned at line 417).
- `isAnykaVoiceBoard()` = AnykaDevices whose IP contains `"192.168.10"` (line 425-428). This is the IP213 variant.
  `isBKVoiceBoard()` = BK whose IP contains `"192.168.20."` (line 430-433). Your 192.168.18.1 BK device is NOT one.

`onResume` (lines 522-567), in this order:
1. Not the IP213 board: `CMD.setShouldReconnectTimes(-1)`, `CMD.setAutoReconnect(true)`, `CMD.connect()`.
   IP213 board: `CMD.setShouldReconnectTimes(0)` and `setAutoReconnect(false)`, and **CMD.connect() is not called** (lines 525-534).
2. Video: `setShouldReconnectTimes(-1)`, `setReadFrameTimeOut(3000)` (in ms, compared against `currentTimeMillis`),
   then `ijkVideoView.start()` 300 ms later. The ijk protocol calls `video.connect()` (`ijkvideoview/protocols/VideoCommunicatorsProtocol.java:50`)
   and then polls `read()`.
3. RxTx: `setShouldReconnectTimes(-1)`, `setAutoReconnect(true)`, `connect()`,
   **`startSendHeartBeatPackage(1000, {0x00})`** (lines 550-553).
4. Control: `Observable.interval(70 ms)` (line 559). `rxTxProtocol.notifySend()` builds the 8-byte WLCar frame and queues it,
   but only while the finger is on the stick, or for < **3000 ms** after release (lines 562-564). When idle, **no control frames are sent**.
   The RxTxProtocol sender thread sends whatever is queued, polling every 5 ms (`rxtxcarprotocol/base/RxTxProtocol.java:65-90`).
   The frame is cloned before it is queued (`WLCarProtocol.java:43`), so in-place encryption is safe.
   `startAutomaticTimingSend` is never used by the car app.
- CMD onConnectSuccess (lines 572-617): if the "rotate video" pref is pending, call `rotateVideo` after 500 ms. Then `getRemoteSDCardStatus`.

`onPause` (lines 620-640): CMD.disconnect, stop the heartbeat, RxTx.disconnect, ijk stopPlayback (which leads to video.disconnect).

---

## 1. Anyka, standard variant (phone on 192.168.0.x)

URL `anyka://rxtxmode=tcp` (`car/DevicesUtil.java:97-108`), with `setUse720pCmdIp213(false)`.

| Item | Value | Source |
|---|---|---|
| Device IP | 192.168.0.1 (default) | `anykadevices/AnykaDevices.java:22` |
| Video | TCP **7060** | :23 |
| CMD | TCP **8060** | :25 |
| RxTx (control) | TCP **50000** (rxtxmode=tcp → `AnykaRxTxCommunicator`) | :26, :66-70 |
| Voice (out of scope) | TCP 6060 | :24 |
| connectCMDFirst | **true** (default) | :27 |
| CMD class | `AnykaCMDCommunicator` (IP != 192.168.10.1) | :71-75 |

### 1.1 "lewei_cmd" packet format (used on video and CMD sockets, both directions)

46-byte header plus an optional payload.

| Offset | Size | Meaning |
|---|---|---|
| 0 | 10 | Magic `6C 65 77 65 69 5F 63 6D 64 00` ("lewei_cmd\0") |
| 10 | 4 | Command (u32 LE). In replies, byte 10 = type and byte 11 = subtype (see below) |
| 14 | 4 | Param (u32 LE). For example 1 = 720p for start-video, 3 = rotate 180 |
| 18 | 4 | unused (0) |
| 22 | 4 | **Payload length L** (u32 LE) |
| 26 | 4 | Device type (u32 LE). For video frames, 1 means the frame is "encrypted" (see 1.3) |
| 30 | 16 | unused (0) |
| 46 | L | Payload |

Commands the app sends (`AnykaVideoCommunicator.java:52-56`, `AnykaCMDCommunicator.java:50-59`):

| Name | cmd | param | L | Full bytes |
|---|---|---|---|---|
| PING / SD status | 0x01 | 0 | 0 | `6C65776569 5F636D6400 01000000` + 32×`00` (46 B) |
| START_VIDEO_720P | 0x02 | 1 | 0 | `…magic… 02000000 01000000` + 28×`00` (46 B) |
| START_VIDEO_VGA | 0x02 | 0 | 0 | `…magic… 02000000` + 32×`00` (46 B) |
| START_VIDEO_720P_IP213 | 0x33 | 0 | 0 | `…magic… 33000000` + 32×`00` (46 B), IP213 variant only |
| SET_TIME | 0x04 | 0 | 8 | 46-B header with byte22=0x08, then `u32 LE unix_seconds` + `00 00 00 00` (54 B total) |
| ROTATE 180 / 0 | 0x22 | 3 / 0 | 0 | 46 B |
| (photo 0x13, record 0x11, list 0x08, download 0x12, delete 0x14, playback 0x09: out of scope) | | | | |

### 1.2 Connection sequence
1. **CMD channel (TCP 8060)**: `AnykaCMDCommunicator.connectInternal` (lines 132-204):
   - TCP connect with a **5 s** timeout (`connectSocket(5)`, lines 75-80).
   - Start the CMD heartbeat: send **PING (46 B) every 1000 ms** on the CMD socket. The first ping goes out 1 s after start (`startSendHeartBeatPackage(1000, ANYKA_PING)`, lines 93-109, 142).
   - Send **SET_TIME** right away (`syncDevicesTime`, lines 532-544). Every CMD write is followed by a 100 ms sleep (`socketSend`, lines 307-315).
   - Mark the channel connected and start the receive thread. That thread first sends one more PING (`getRemoteSDCardStatus`, line 148) and then
     parses replies with `AnykaDataExtractor`.
   - If connecting fails: sleep 100 ms, return -1, and the ConnectHandler retries after 50 ms, forever.
   - A send failure closes the socket and, if more than 3 s has passed since the last reconnect, calls notifyReconnectCMD (lines 245-256).
2. **Video channel (TCP 7060)**: `AnykaVideoCommunicator.connectInternal` (lines 209-310):
   - If CMD is not connected: notifyConnectCMD. With connectCMDFirst=true it then **returns -1**, so the ConnectHandler retries video every 50 ms
     until CMD is up (lines 218-223). **The app therefore never opens video before CMD is connected.**
   - TCP connect with a 5 s timeout (lines 372-377).
   - Send one start command based on quality (lines 228-238): quality 1 → START_VIDEO_720P (cmd 2, param 1); quality 2 → START_VIDEO_VGA
     (cmd 2, param 0). **Any other quality value sends nothing.** Default = 720p.
   - Start the receive loop (1024-byte reads, passed to `AnykaVideoFrameDataExtractor`), lines 257-276.
   - Start the **video keepalive: PING (46 B) every 1 s on the video socket** (lines 277-288; the first ping goes out after 1 s).
   - On IOException: close, sleep 500 ms, return -1, and retry.
3. **RxTx (TCP 50000)**: see 1.4.

**Reconnect triggers:**
- Video: `read()` sees no frame for more than `readFrameTimeOut` = **3000 ms** → notifyReconnectVideo (lines 348-351).
  The reconnect closes the socket and runs the full connect again, including a new start command.
- Quality switch: `switchVideoQuality(q)` = setVideoDefaultQuality(q) + notifyReconnectVideo (lines 398-402).
  **No in-band resolution change exists. You reconnect the video socket and send the other start command.**

### 1.3 Video stream parsing (`AnykaVideoFrameDataExtractor.java`)
Stream = back-to-back lewei_cmd packets on TCP 7060.
- Resync by scanning for the 10-byte magic (`isFrameStart`, lines 130-160). Buffer `t[]` starts at **packet offset 10**,
  so `t[k] = packet[k+10]`.
- When packet byte 45 arrives (t[35]), read L = u32 LE @ packet[22] (lines 42-51).
- Payload = packet[46 .. 46+L). Video-frame payload layout:

| Payload offset | Meaning |
|---|---|
| 0..3 | Codec: u32 LE == 2 → **MJPEG**, anything else → **H.264** (lines 54-59) |
| 8..11 | s32 LE "key" used by the de-scramble step |
| 17 | Remote-button type (1 = photo, 2/3/4 = record toggle) |
| 18 | Remote-button counter (an event fires when it changes) |
| 0..31 | 32-byte sub-header overall |
| 32..L-1 | **Frame data**: one complete H.264 access unit (Annex-B) or one JPEG |

- A packet is a video frame when **packet[10] ∈ {1,3} and packet[11] == 1** and L > 32 (lines 69-101). Frame length = L − 32.
- packet[10]==1 && packet[11]==0 with L>0 is a **ping/SD-status reply**: payload[0]==1 means SD card present (lines 64-67).
- **De-scramble** (when device type u32 @ packet[26] == 1), lines 89-91 and 109-128. Use Java signed 32-bit int arithmetic:
  ```
  n = L - 32                  // frame length
  k = s32le(payload, 8)
  idx = (n odd) ? (((k ^ n) + n) ^ n) % n
                : ((((k ^ n) + n) + 1) ^ n) % n      // Java '%' (sign follows dividend)
  if (32 + idx < L) payload[32 + idx] = ~payload[32 + idx]   // invert ONE byte
  ```
  (idx can be negative. Java then flips a byte in the sub-header, which is harmless. Reproduce it exactly with Kotlin `Int`.)
- Max frame buffer: 900000 bytes (line 16). The app starts in H.264 mode and switches format when the first payload reports codec 2.

### 1.4 RxTx / control (`AnykaRxTxCommunicator.java`)
- Plain TCP to IP:**50000**, default (blocking) connect timeout (lines 48-102).
- **The 8-byte WLCar frame is written raw, with no header, encryption or extra checksum** (`send`, lines 160-190).
- **Heartbeat: one byte `0x00` every 1000 ms** on the same socket, from ControlActivity line 553 (`startSendHeartBeatPackage`, lines 137-149).
  The first heartbeat goes out after 1 s.
- Receive: 1024-byte reads, passed raw to the callback. The standard variant does not parse them.
- Reconnect: an exception in the read loop more than 2000 ms after connect → notifyReconnectRxTx (lines 87-92).
  A send IOException closes the socket and, if autoReconnect and more than 3 s since the last successful send, calls notifyReconnectRxTx (lines 170-189).
  Retries are unlimited (ControlActivity sets -1).
- (UDP alternative `AnykaRxTxCommunicatorByUDP`, same port 50000: it sends one `0x00` datagram on "connect" and has no heartbeat.
  This app never uses it.)

### 1.5 Is CMD required?
In the app's logic, **yes** for this variant: video will not start until TCP 8060 connects (connectCMDFirst=true).
Whether the firmware itself needs it is unknown. To be safe, open 8060, send SET_TIME, send PING every 1 s, and drain what it sends back.
RxTx (50000) does not depend on CMD.

---

## 2. Anyka IP213 variant (phone on 192.168.10.x, the "voice board")

URL `anyka://ip=192.168.10.1&rxtxmode=tcp&connectcmdfirst=false`, with `setUse720pCmdIp213(true)` (`car/DevicesUtil.java:109-120`).
The ports are the same: video TCP 192.168.10.1:**7060**, RxTx TCP 192.168.10.1:**50000**. **No TCP 8060 socket is ever opened.**
The CMD class is `IP213CMDCommunicator` (`AnykaDevices.java:71-72`), and its "connection" is just the RxTx socket.

### 2.1 Connection sequence
- ControlActivity does **not** call CMD.connect() for this board, and sets CMD retries to 0 (lines 529-533).
- Video connectInternal still calls notifyConnectCMD when CMD is not connected. Because connectCMDFirst=false, it **carries on immediately**
  (`AnykaVideoCommunicator.java:218-223`).
- `IP213CMDCommunicator.connectInternal` (lines 85-137): `rxTx.connectInternal()` (TCP 50000), then
  `rxTx.startSendHeartBeatPackage(1000, {0x00})`, the same heartbeat ControlActivity starts, and installs a byte filter on received RxTx data.
  `isConnected()` = rxtx connected (lines 290-293).
- Video: TCP 7060, then send the start command for the quality: quality 1 (default) → **START_VIDEO_720P_IP213 = cmd 0x33, param 0**;
  quality 2 → START_VIDEO_VGA (cmd 2, param 0). Then send PING every 1 s on the video socket. The extractor and de-scramble are the same as in 1.3.
- RxTx: the same as 1.4 (raw 8-byte WLCar frames, 0x00 heartbeat every 1 s).

### 2.2 In-band commands on RxTx (IP213)
Frame: `CC 5A seq cmd len data… cs`, where `len` = (number of data bytes + 1) and `cs` = XOR of bytes[2 .. n-2].
Total length = len + 5.
- Rotate 180: `CC 5A 01 01 02 00 02`; rotate 0: `CC 5A 01 01 02 03 01` (`IP213CMDCommunicator.java:43-45`). These are sent raw on TCP 50000.
- Received: `CC 5A ?? 33 03 lo hi cs` = battery (u16 LE) (`ControlActivity.java:343-345`). `cmd 0x17` = remote record, `0x18` = remote photo,
  `0xA2` = SSID reply (lines 97-132).
- None of these are needed for driving or video.

---

## 3. BK (phone on 192.168.18.x)

URL `bk://`. DevicesUtil (`car/DevicesUtil.java:121-134`) sets `waitDisconnectMillis = 1200` and `setGetMacStringUtilReceived(true,true,true)`,
which means:
- getMacStringUtilReceived = true: poll for the MAC every 500 ms until it arrives.
- displayAfterReceivedMac = true: drop video frames until the MAC is known, and also drop the first frame after it.
- startVideoAfterReceivedMac = true: video connect fails (returns -1) until the MAC is known.

| Item | Value | Source |
|---|---|---|
| Device IP | 192.168.18.1 | `bkdevices/BKDevices.java:24` |
| Video | **UDP 7070** (`jrdevices/ftp/Config.SERVER_PORT = 7070`) | :25 |
| RxTx + CMD | **UDP 7080** (shared) | :29, :31-33 |
| cmdPort 7777 | declared, never used | :28 |
| Voice (skip) | 7060 | :26 |
| sendVideoHeatBeat | false (not in URL) | :27 |

### 3.1 RxTx / CMD packet format (UDP 7080)
`CC 5A seq cmd len data… cs`. `len` = data bytes + 1, total = len + 5, and `cs` = XOR of bytes[2 .. n-2], i.e. seq..last data byte
(`BKCMDCommunicator.java:204-214`).
Requests are usually sent three times, with seq = 1, 2, 3.
- **GET_MAC** (`sendGetMacCMD`, lines 141-155): `CC 5A 01 05 02 01 07`, `CC 5A 02 05 02 01 04`, `CC 5A 03 05 02 01 05`. Sent **unencrypted**.
- **MAC reply**: 12 bytes `CC 5A ss 05 07 m0 m1 m2 m3 m4 m5 cs` (`phaseReceiveData`, lines 50-61). The MAC string is `m0:m1:…:m5` (lowercase hex).
- Rotate: on = `CC5A 01 01 02 01 03 / 02…00 / 03…01`; off = `CC5A 01 01 02 00 02 / 02…01 / 03…00`, unencrypted (lines 94-100).
- Others: devices-flag 0x32, firmware date 0x30, remote record 0x17, remote photo 0x18 (not needed).
- Receive parser `CMDPacketSplitter` (lines 86-103): sync on `CC 5A`, skip seq, require **cmd != 0x40**, read len, collect len+5 bytes,
  then verify the XOR checksum.

### 3.2 Key derivation and control encryption (`TxEncryptionUtil.java`, `BKRxTxCommunicator.java`)
- `K = (sum of the 6 MAC bytes) & 0xFF` (`TxEncryptionUtil.updateKey`, lines 7-19). The special MAC `02:00:00:00:00:00` gives K = 0xFF (-1).
- Before the MAC is known, K = 0, so nothing changes.
- `send(bytes)` (the control path) **XORs every byte with K** (`isEncryptData` defaults to true, lines 41, 137-164, 21-26).
  So the WLCar frame on the wire is `[0x66^K, dir^K, thr^K, cam^K, spd^K, flags^K, xor^K, 0x99^K]`.
- CMD frames and the GET_MAC poll use `send(bytes, false)`, which is **not** encrypted.
- Transport: one `DatagramSocket`, used for both sending and receiving, to 192.168.18.1:7080.
  On connect it **sends one 1-byte datagram `00`** (line 59). Received datagrams go through the splitter for CMD parsing.
- **There is no periodic heartbeat on BK RxTx**: ControlActivity's `startSendHeartBeatPackage(1000,{0})` hits the base-class no-op
  (`RxTxCommunicator.java:28-30`, which BK does not override). When idle, the only traffic is the GET_MAC poll (until the MAC arrives) and the video.
  Optional: `sendvideoheartbeat=true` would send an unencrypted `00` every 1 s to 7080 (`BKVideoCommunicator.java:176-178, 431-443`). It is off here.
- Reconnect: a receive exception, if autoReconnect is set, triggers notifyReconnectRxTx (lines 82-92).

### 3.3 Connection sequence
Video connect drives everything (`BKVideoCommunicator.connectInternal`, lines 228-325):
1. Call `CMD.connectInternal()` (`BKCMDCommunicator.java:118-139`):
   - First time: open the RxTx UDP socket (sends `00`), send GET_MAC ×3, and start the 500 ms GET_MAC poll
     (`BKVideoCommunicator.getMacString`, lines 327-354), which stops once the MAC is received.
   - Later calls when the MAC is still unknown: send GET_MAC ×3, then sleep 200 ms.
2. If the MAC is still null, return -1 → retry after 50 ms (unlimited). In effect video waits for the MAC reply.
3. Open a new UDP socket, start the receive thread (14720-byte buffer), sleep 10 ms, then send **START_VIDEO = `20 36 01`** (camera 1)
   to 192.168.18.1:**7070** **from that same socket**. The camera streams back to the sending port.
   It is sent once, with no retransmit and no handshake reply.
4. On stop (dispose): send **STOP_VIDEO = `20 37`** to :7070 and close the socket (lines 289-305).
   Camera switch = STOP, wait 50 ms, then `20 36 02` (camera 2) or `20 36 01` (lines 445-474).

RxTx is also connected separately by ControlActivity. `connectInternal` returns 0 at once if it is already connected
(the same socket that CMD opened).

Reconnect: `read()` sees no frame for more than **3000 ms** → notifyReconnectVideo (lines 201-204). disconnectInternal (lines 396-418)
clears the MAC, sleeps 1000 ms, disposes the receiver (which sends `20 37` and closes), and sleeps waitDisconnectMillis (**1200 ms**).
Then connect runs again (GET_MAC again → START_VIDEO).

### 3.4 Video framing (`BKVideoFrameDataExtractor.java`), MJPEG over UDP
Each datagram is a 4-byte header plus a payload:

| Byte | Meaning |
|---|---|
| 0 | Frame ID (u8) |
| 1 | Last-packet flag (1 = final packet of the frame) |
| 2 | Packet number, 1-based, increments mod 256 |
| 3 | unused / unknown |
| 4.. | JPEG fragment |

Rules (lines 24-72):
- Non-final datagrams must be **exactly 1472 bytes**. Otherwise the datagram is dropped.
- pkt==1 starts a new frame (reset the buffer, remember the frame ID). Any other pkt must equal (last+1)%256. If it does not, the frame is
  abandoned until the next pkt==1. A frame-ID mismatch drops the datagram.
- **De-scramble each datagram before appending it** (lines 74-84), using K from 3.2 (the video key is the same byte sum,
  `setDecryptKey`, lines 86-96):
  ```
  if (len != 4) { off = ((3 << (pkt % 16)) + K) % (len - 4) + 4;  if (0 <= off < len) d[off] ^= K }
  ```
  `len` = datagram length, `pkt` = byte 2. With K=0 this does nothing.
- Append d[4..len) to the frame. On the final packet, with total T >= 7: if buf[0..1] == `FF D8` and buf[T-7..T-6] == `FF D9`,
  emit **buf[0 .. T-5)**, which drops a 5-byte trailer after EOI. Max frame size is 300000.
- Codec is always **MJPEG** (`videoStreamFormat()` returns "mjpeg", line 209). There is no resolution or quality command.
- App behaviour: frames are not shown until the MAC is known, and the first frame after that is also dropped (lines 127-137).

### 3.5 Is CMD required?
CMD and RxTx share the same UDP 7080 socket. The **GET_MAC exchange is effectively required**: it gives you K, which you need to
encrypt control frames and de-scramble one byte per video datagram. The app also refuses to start video without it.
If K were unknown you would send plaintext (as if K=0), and the JPEGs would carry one corrupted byte per datagram.

---

## 4. Minimal implementation recipes

**Anyka standard (192.168.0.1):**
1. TCP 8060: send SET_TIME, then PING every 1 s; drain reads.
2. TCP 7060: send START_VIDEO_720P (or VGA); PING every 1 s; parse lewei_cmd packets → H.264/MJPEG frames (de-scramble if devType==1).
   Reconnect if no frame arrives for 3 s.
3. TCP 50000: write the raw 8-byte WLCar frame every 70 ms while driving, and `00` every 1 s always.

**Anyka IP213 (192.168.10.1):** the same, minus TCP 8060. Use START cmd **0x33** for 720p (or cmd 2 param 0 for VGA).

**BK (192.168.18.1):**
1. UDP socket A → :7080: send `00`; send GET_MAC (×3, seq 1..3) every 500 ms until the 12-byte reply arrives; K = sum(MAC) & 0xFF.
2. UDP socket B → :7070: send `20 36 01`; reassemble datagrams → JPEG (de-scramble with K). If nothing arrives for 3 s:
   send `20 37`, wait about 1-2 s, then start again.
3. Control: send the 8-byte WLCar frame, each byte XOR K, on socket A every 70 ms while driving. There is no idle heartbeat
   (an optional `00` is harmless).
