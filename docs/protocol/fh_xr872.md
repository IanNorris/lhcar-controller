# FH (Fullhan, `fh://`) and XR872 (`xr872://`) device families: protocol spec

Sources:
- Java: `apk/src/sources/com/netopsun/{fhdevices,fhapi,xr872devices,deviceshub/base}`. Paths below are relative to `com/netopsun/`.
- Native: `apk/raw/lib/arm64-v8a/libFHDEV_Net.so` (790 KB, Fullhan "FHDEV_NET" SDK, unstripped dynamic symbols) and `libFHExtraJni.so` (a small JNI shim).
- Native addresses are arm64 virtual addresses in libFHDEV_Net.so (disassembled with aarch64 objdump). All multi-byte integers on the FH wire are **little-endian**: `ConvertByteOrder` @0x1267c is just `ret`.

The control payload for both families is the 8-byte WLCarProtocol frame `[0x66, dir, thr, cam, speed, flags, xor(b1..b5), 0x99]`. The app re-sends it every **70 ms** (`car/activitys/ControlActivity.java:559`) through `devices.getRxTxCommunicator().send()`. Neither family wraps it in anything at the application layer.

---------------------------------------------------------------------------------------------------

## 1. FH family

### 1.1 Parameters used by the app

| Phone IP | Device IP | TCP port | baud | AES key (16 ASCII bytes) |
|---|---|---|---|---|
| 172.19.x | 172.19.10.1 | **8866** | 4800 | `guanxukj@fh8620.` |
| 172.17.x | 172.17.10.1 | **8888** | 4800 | `guanxukj@fh8620.` |
| 172.16.x | 172.16.10.1 | **8888** | 4800 | URL says `aesKey=null`, so `SetCryptKey` is never called and the SDK default key `1234567890123456` stays in effect (see 1.3) |

Credentials (Base64 in `fhdevices/FHDevices.java:36-40`):
- user `guanxukeji`, password `gxrdw60`.
- Fallback pair `guanxukeji2` / `gxrdw602`. It is only tried when `canLogWithUser2` is set (`FHDevices.java:193`), and this app never sets it.
- Default key literal `Z3Vhbnh1a2pAZmg4NjIwLg==` = `guanxukj@fh8620.` (`:38`).
- `FHDevices.deviceFlag` = "w90".

### 1.2 What the Java code calls (the native-library path)

All of these calls run on the ConnectHandler looper thread. `IFNeedInitDevices` is called before every Video, CMD or RxTx connect attempt.

**Login** (`FHDevices.IFNeedInitDevices`, `FHDevices.java:121-231`), called once, until `setNoInitDevices()` clears it:
1. `FHDEV_NET_Cleanup()`
2. `FHDEV_NET_Init()` (0 = failure; the app then sleeps 300 ms and retries)
3. `FHDEV_NET_SetHeartbeatTime(5000)`
4. `FHDEV_NET_SetReconnect(5000, 0)`. Arg 2 = 0 turns the SDK's own auto-reconnect off (`g_bEnableReconn = 0`).
5. Only if aesKey != null: `FHDEV_NET_SetCryptKey(<NUL-terminated ASCII key>)`. The SDK copies exactly 16 bytes.
6. `userID = FHDEV_NET_Login(ip "172.19.10.1\0", (short)port, "guanxukeji\0", "gxrdw60\0", LPFHNP_Capacity_t*)`. NULL = failure (`FHDEV_NET_GetLastError()`).

**Video** (`fhdevices/FHVideoCommunicator.java:195-323`):
1. `FHDEV_NET_DevMakeKeyFrame(userID, (byte)0, (byte)0)`
2. Fill `FHNP_Preview_t {btChannel=0, btEncID = quality==1 ? 1 : 2, btTransMode=0 (TCP), btBlocked=1, chMultiCastIP[32]=0}` (lines 241-249).
3. `handle = FHDEV_NET_StartRealPlay(userID, &preview, 0, fDataCallBack, userData)`. This goes through the JNI shim `FHDevices.startRealPlay`. libFHExtraJni @0xe48 calls `FHDEV_NET_StartRealPlay(userID, preview, 0, cb@0xb2c, userID)`.
4. `FHDEV_NET_CloseRealAudio(handle)`
5. Frames arrive in the callback. The JNI shim forwards `(len, *(u8*)frameHead)`. Java drops frames until `frameHead[0]==0` (I-frame, line 72-78).
6. Watchdog: if no frame arrives within `readFrameTimeOut` (set to 3000 ms by ControlActivity:536), reconnect video (lines 139-142).
7. Stop: `FHDEV_NET_StopRealPlay(handle)`.

Quality:
- `ControlActivity.java:302-309` sets 1 (main/HD stream, btEncID=1) or 2 (sub stream, btEncID=2) from the user's 720P/1080P preference.
- On 172.19 the 1080P preference decides.

**RxTx / serial** (`fhdevices/FHRxTxCommunicator.java:63-170`):
1. `FHDEV_NET_GetDevConfig(userID, 12 /*SerialPortConfig*/, 0, &FHNP_SerialPort_t, 16, &retLen)`
2. On first connect, or if the baud differs: set `{iBaudRate=4800, iDataBit=8, iStopBit=1, btParity=0, btFlowCtrl=0}` and call `FHDEV_NET_SetDevConfig(userID, 12, 1, &cfg, 16)`.
3. `serial = FHDEV_NET_StartSerialEx(userID, 1, 1, (byte)1 /*UDP*/, 1, fSerialDataCallBack, NULL)` (via JNI `startSerialEx`; libFHExtraJni @0x1218 passes the args straight through and uses cb@0xc98).
4. `send(bytes)` → `FHDEV_NET_SendSerial(serial, bytes, len)` (non-zero = OK, line 208).
5. Watchdog: if no successful send for 3000 ms → reconnect RxTx (line 214).
6. Stop: `FHDEV_NET_StopSerial(serial)`.
7. `startSendHeartBeatPackage(1000,{0})` from ControlActivity:553 is the base-class no-op for FH. There is **no serial heartbeat**.

**Error handling:**
- Any failure with lastError ∈ {0, 2002, 2003} (and in practice any failure) calls `setNoInitDevices()`. That forces Cleanup, Init and Login again on the next attempt.
- Retry delay is 50 ms (ConnectHandler) plus the 300/500 ms sleeps inside connectInternal.
- `shouldReconnectTimes = -1` means retry forever.

**CMD init** (`FHCMDCommunicator.connectInternal`, `FHCMDCommunicator.java:110-123`):
- Calls getDeviceParam, syncDevicesTime, getRemoteSDCardStatus and `FHDEV_NET_RegisterDevNotifyFun`.
- **None of these are needed** for video or control. Notify only carries remote photo/record button events (btNotify 83).

### 1.3 Wire protocol (reverse-engineered from libFHDEV_Net.so). It can be reimplemented in pure Kotlin.

Everything below was decoded for the device classes "62/63/81/83/GENL". Their code is byte-for-byte cloned and differs only in the protocol byte P[0]. Class "61" (an older generation) uses different command numbers. If the login probe reports type 1, use the native-library fallback.

#### 1.3.1 Sockets

All sockets go to the same `deviceIP:port` (8866 or 8888).
- `TCPSocketCreate` @0x84d0c uses non-blocking connect with a 1000 ms timeout (`g_dwConnWaitTime`).
- Receive timeout is 2000 ms (`g_dwRecvTimeOut`).

| Socket | Created in | Purpose |
|---|---|---|
| **A (cmd)** | DM_Login @0x18b24 | login probe, config, keyframe, start/stop serial, logout |
| **B (notify)** | Dev62 login @0x2fac0 | sends cmd 7/1 once; device pushes notifications here |
| **C (heartbeat)** | Dev62 login @0x2fb30 | cmd 7/3 every 5 s |
| **S (stream)** | StartRealPlay @0x304dc, one per preview | cmd 4/1, then raw A/V frames |
| UDP serial | StartSerialEx @0x369ac | raw serial bytes in both directions |

There is no session token. **Every command carries the username and password in its header** (see 1.3.3), so the extra sockets need no handshake of their own.

#### 1.3.2 AES transport envelope (every command and every ack on TCP)

Sources: `AESSocketSend` @0x89388, `AESSocketRecv` @0x894d4, `TCPSocketSend` @0x853bc (4th arg = AES flag, always 1 here).

```
off size
0   2    'I','T'  (0x49 0x54)
2   4    u32 LE  L = paddedLen + 4
6   4    u32 LE  plainLen
10  ..   AES-128-ECB(key, plaintext zero-padded to a multiple of 16)   (paddedLen bytes)
total on wire = 10 + paddedLen
```

- AES is standard AES-128 (Gladman implementation; tables `ft_tab`/`fl_tab` match the standard S-box and T-tables). It runs in ECB mode with no IV.
- Padding bytes are 0x00, because the send buffer was memset to 0.
- **Key:**
  - `FHDEV_NET_SetCryptKey` @0x17df4 copies 16 bytes into `g_aes_key`.
  - `FHDEV_NET_Init` @0x148dc sets `g_aes_key = "1234567890123456"` (rodata @0xa06a0), but only on the first Init in the process (guarded by `g_aes_key_memcpy_flag`).
  - So: 172.19 and 172.17 use `guanxukj@fh8620.`, and 172.16 uses `1234567890123456`.
- Receive:
  1. Read 6 bytes and check `'IT'`. L must satisfy `1 <= L <= bufLen+20`.
  2. Read L more bytes (select timeout 5 s per chunk).
  3. Decrypt bytes `[4..L)` and use the first `plainLen` bytes.
  4. One envelope = one command message.

#### 1.3.3 Command message ("NC", @0x83c40). Plaintext inside the envelope

Header length is `g_ucHeadLen` = 0x51 (81). The total plaintext length is **82 + n**.

```
off  size  field
0    1     proto: 0x00 for the login probe and for GENL; 0x62 / 0x63 / 0x81 / 0x83 per device class (see 1.3.4)
1    1     0x51 (header length 81)
2    1     0x00 (channel/reserved)
3    1     cmd
4    1     sub          (request; the ack carries sub+1)
5    4     i32 status   (0 in requests; non-zero in an ack = error code)
9    1     0
10   32    username, ASCII, NUL-padded
42   32    password, ASCII, NUL-padded
74   4     0
78   1     0 (aux byte, echoed)
79   2     u16 LE = n + 1
81   1     0 (aux byte)
82   n     payload
```

Ack matching:
- A reply is accepted when `P[3]==cmd && P[4]==sub+1`. Otherwise the next message is read, up to 10 times.
- Reply payload = `P[82 .. 82 + u16(P[79]) - 1)`.
- If `i32 P[5]` != 0 it is an error (codes 20/21 map to "no permission"/"wrong password" style errors).
- The receive buffer is 4178 bytes (`g_iNetMsgLen` = 0x1052).

#### 1.3.4 Command catalogue (Dev62 addresses; Dev63/81/83/GENL use identical cmd/sub values)

| Purpose | Socket | cmd/sub | Request payload | Ack payload | Ref |
|---|---|---|---|---|---|
| Login probe / device-type query | A | 1/1, proto 0x00 | none | 0 or 1 byte = devType | DM_Login @0x18b7c |
| Open notify channel | B | 7/1 | none | none (ignored) | @0x2fb18 |
| Get time zone | A | 3/23 | none | 4 bytes | @0x2fb84 |
| Get capacity | A | 3/11 | none | 74 bytes (`FHNP_Capacity_t`); byte[61]=0x9C/0x9D enables the stream checksum (mode 1/2), byte[62]=step | @0x2fc88 |
| **Heartbeat** | C | 7/3 | none | none | vtbl+560 @0x2e898 |
| Make key frame | A | 2/47 | `[channel=0, encId (0→1)]` (2 bytes) | — | @0x318d0 |
| **Start preview** | S (new TCP) | 4/1 | 11 bytes, see 1.3.6 | — | @0x308f4 |
| Stop preview | S | 4/3 | same 11 bytes | — | @0x30b68 |
| **Set serial config** | A | 3/37 | 20 bytes, see 1.3.7 | — | SetDevConfig case 12 @0x380fc → @0x38dc4 |
| **Start serial (UDP)** | A | 14/15 | 8 bytes, see 1.3.7 | 2 bytes: u16 LE device UDP port | @0x36a48 |
| Stop serial (UDP) | A | 14/17 | same 8 bytes | — | @0x37014 |
| Serial over TCP (unused) | — | 14/5 start, 14/7 send, 14/9 receive | — | — | @0x36c9c, @0x36e3c, @0x3c9bc |
| Logout | A | 1/3 | none | — | @0x303e8 |

devType returned by the probe determines the class and the proto byte for all later messages:

| devType | Class | proto byte | Notes |
|---|---|---|---|
| 0 bytes returned, or 8 | 62 | 0x62 | |
| 1 | 61 | 0x61 | Different command set (login 17/1, serial 15/15, preview 6/x). Not covered here; use the native fallback. |
| 7 | 81 | 0x81 | |
| 9 | 83 | 0x83 | |
| 10 | 63 | 0x63 | |
| 11 | GENL | 0x00 | |
| anything else | — | — | invalid (error 2005) |

(DM_Login @0x18b84-0x18cc4; proto mapping from the NC jump table @0x83cd0.)

#### 1.3.5 Login sequence (pure-Kotlin equivalent of `FHDEV_NET_Login`)

1. TCP connect A. Send 1/1 with proto 0x00 and user/password. Read the ack and take devType from it.
2. TCP connect B. Send 7/1 (proto = class byte). Keep B open and drain it; it carries device notifications.
3. TCP connect C, used for heartbeats.
4. On A, send 3/23 and 3/11. Both are optional; they give time zone, capacity and firmware date.
5. Every **5000 ms** (`g_dwHeardTimerOut`, heartbeat thread @0x20818), send 7/3 on C and wait for the 7/4 ack (2 s timeout).
   - **4 consecutive failures** mean the device is dead. Because SetReconnect(…,0) disabled SDK reconnect, the SDK logs out and the app then re-runs the whole login.
   - The app-level watchdogs (3 s with no video frame, 3 s with no successful serial send) usually fire first.
6. Logout: send 1/3 on A, then close A, B and C.

#### 1.3.6 Video stream (TCP, H.264)

Start (`StartRealPlay` Dev62 @0x30460):
1. Open a new TCP socket S to device:port.
2. Send cmd 4/1 on S with this 11-byte payload:
   ```
   [0]  encId   (1 = main/HD, 2 = sub; 0 is replaced by 1)
   [1]  0x01
   [2..5] u32 0          (stream/transport type; 0 = TCP)
   [6..9] u32 sockId     (the SDK puts its own socket fd here; any small positive int should do)
   [10] btBlocked = 1    (1 = wait for the 4/2 ack)
   ```
   Wait for the ack (AES envelope, cmd 4 sub 2).
3. After that, S carries **raw, unencrypted** frames. StreamRecvThread @0x86608 calls plain `recv()` into a ring buffer. `AESCryptTS` exists but nothing calls it.

Frame format (parser `_BLBDATA_62_GetOneFrame` @0x10e30; the same code exists for 63/81/83):

```
off size
0   3    00 00 01
3   1    flag: 0xA1 = video I-frame, 0xA0 = video P-frame, 0xA2 = other video frame,
               0xA4 = audio (skip), 0xA5 = picture/other (skip); 0xA3 is never valid
9   1    video format/codec byte (copied into the frame head)
10  1    fnum: frame counter, increments by 1 mod 256 (a gap only triggers a log)
11  1    extra flag byte
16  4    u32 LE payloadLen (frame body length; total frame = 44 + payloadLen)
20  4    u32 LE checksum (only checked if capacity enabled it; see below)
24  2    u16 height?   26 2  u16 width?   (SDK maps u16@26 → wWidth, u16@24 → wHeight; unverified)
32  8    u64 LE pts (timestamp, µs)
44  ..   payload (payloadLen bytes)
```

Resync rule: scan for `00 00 01 X` where X ∈ {A0, A1, A2, A4, A5}.

Checksum:
- mode 1 = sum of every step-th payload byte.
- mode 2 = sum of the first `step` bytes plus the last `step` bytes.
- It is safe to ignore.

Payload:
- H.264 elementary stream (Annex-B NAL units with start codes). The app feeds it to MediaCodec/ijkplayer, and the FH record-download path declares `video/avc` (`fhdevices/RemoteRecordFileDownloadCallback.java:59`).
- Get the resolution from the SPS.
- Start decoding at the first 0xA1 frame. If no frame arrives for 3 s, close S and redo 2/47 (key frame) plus 4/1.

Callback frame-head mapping (only relevant on the native path):
- `frameHead[0]` = 0 for A1 (I), 1 for A0 (P), 2 for A2, 3 for audio, 4 for A5 (table @0x85c88).
- `fDataCallBack(handle, 0, frameHead*, data, payloadLen, user)`.

Transport: UDP preview also exists (transMode 1, @0x30528) but the app uses TCP. There is no RTSP, HTTP or any other standard streaming; "rtsp" does not appear in the library's strings.

#### 1.3.7 Serial (control) channel: AES is NOT applied to the serial data

**Set baud** (cmd 3/37 on A). The 20-byte payload expands `FHNP_SerialPort_t` to i32 fields:

```
[0..3]  i32 baud = 4800
[4..7]  i32 dataBits = 8
[8..11] i32 stopBits = 1
[12..15] i32 parity = 0
[16..19] i32 flowCtrl = 0
```

The app sends this on first connect every time, or whenever the stored baud is different. Sending it unconditionally is fine.

**Start serial** in UDP mode (btTransMode=1, Dev62 @0x36950):
1. Bind a local UDP socket on any port. The SDK uses `8620 + (fd % 65535)` via UDPSocketCreateByPortBase @0x84144, bound to INADDR_ANY.
2. Send cmd 14/15 on A with an 8-byte payload:
   ```
   [0..3] u32 LE serialPort = 1
   [4..5] u16 LE localUdpPort
   [6..7] u16 LE wantRx = 1   (1 = a receive callback is registered)
   ```
3. The ack payload must be exactly 2 bytes: `u16 LE devUdpPort`.

**Send** (`SendSerial` @0x36d40): `sendto(udpSock, rawBytes, len, 0, deviceIP:devUdpPort)`.
- The datagram is the **raw** 8-byte WLCarProtocol frame.
- There is no header, no AES and no checksum on top.
- Send from the same socket that was registered.

**Receive** (thread @0x3c8f0): `recvfrom` on the same socket (select timeout 0.5 s). Every datagram is raw serial bytes from the car MCU.

**Stop**: cmd 14/17 with the same 8-byte payload, then close the UDP socket.

"AES key applied to rx/tx" therefore means only the TCP command envelope (1.3.2). `FHRxTxCommunicator` itself never touches the key.

#### 1.3.8 Minimal pure-Kotlin client (summary)

```
key = (net 172.16) ? "1234567890123456" : "guanxukj@fh8620."
A = tcp(ip,port); devType = NC(A, proto=0, 1/1)          // creds in header
proto = map(devType)                                     // must not be 0x61 class
B = tcp(); NC(B, 7/1)   (keep open and drain)
C = tcp(); every 5 s NC(C, 7/3); 4 misses -> full reconnect
NC(A, 3/37, serialCfg(4800,8,1,0,0))
U = udp bind(any); devPort = NC(A, 14/15, [1,0,0,0, lport LE, 1,0])
every 70 ms: U.send(frame8, ip:devPort)
NC(A, 2/47, [0, encId]); S = tcp(); NC(S, 4/1, [encId,1, 0,0,0,0, id(4), 1]); then parse 44-byte-header frames
watchdogs: 3 s no frame -> restart S; send failures for 3 s -> restart serial; on any NC failure -> close all and re-login
```

Risk: decoded statically, not verified on a live device. The two least certain points are the `sockId` field in the 4/1 payload and the exact behaviour if B is not opened. If the device rejects the pure-Kotlin client, the JNA path below is guaranteed to match the original app.

### 1.4 Native-library fallback: bundle libFHDEV_Net.so and use JNA (works with any package name)

- Bundle `libFHDEV_Net.so` (needs `liblog`, `libc`, `libm`, `libstdc++`, `libdl`, which are all present on Android) plus JNA (`net.java.dev.jna:jna:<ver>@aar`).
- **Do not reuse libFHExtraJni.so.** Its JNI exports are bound to `com.netopsun.fhdevices.FHDevices`. Register the callbacks directly with JNA instead.
- Licensing of the proprietary .so is your call.

```kotlin
interface FHNet : com.sun.jna.Library {
    fun FHDEV_NET_Init(): Int                       // 0 = fail
    fun FHDEV_NET_Cleanup(): Int
    fun FHDEV_NET_GetLastError(): Int
    fun FHDEV_NET_SetHeartbeatTime(ms: Int): Int     // 5000
    fun FHDEV_NET_SetReconnect(ms: Int, enable: Int): Int   // (5000, 0)
    fun FHDEV_NET_SetCryptKey(key: ByteArray): Int   // 16 ASCII bytes + NUL
    fun FHDEV_NET_Login(ip: ByteArray, port: Short, user: ByteArray, pass: ByteArray,
                        capacity: Pointer?): Pointer?   // capacity: 76-byte buffer (FHNP_Capacity_t) or null-safe Memory(76)
    fun FHDEV_NET_Logout(user: Pointer): Int
    fun FHDEV_NET_GetDevConfig(user: Pointer, type: Int, ch: Byte, buf: Pointer, size: Int, retLen: IntArray): Int
    fun FHDEV_NET_SetDevConfig(user: Pointer, type: Int, ch: Byte, buf: Pointer, size: Int): Int
    fun FHDEV_NET_DevMakeKeyFrame(user: Pointer, ch: Byte, encId: Byte): Int
    fun FHDEV_NET_StartRealPlay(user: Pointer, preview: Pointer, i: Int, cb: DataCb, ud: Pointer?): Pointer?
    fun FHDEV_NET_StopRealPlay(h: Pointer): Int
    fun FHDEV_NET_CloseRealAudio(h: Pointer): Int
    fun FHDEV_NET_StartSerialEx(user: Pointer, a: Int, port: Int, transMode: Byte, d: Int,
                                cb: SerialCb?, ud: Pointer?): Pointer?   // (user,1,1,1,1,cb,null)
    fun FHDEV_NET_SendSerial(h: Pointer, data: ByteArray, len: Int): Int   // !=0 ok
    fun FHDEV_NET_StopSerial(h: Pointer): Int
    interface DataCb : com.sun.jna.Callback {        // fDataCallBack
        fun invoke(h: Pointer, type: Int, frameHead: Pointer, data: Pointer, len: Int, ud: Pointer?)
        // frameHead.getByte(0): 0=I, 1=P, 2=other video, 3=audio, 4=pic
    }
    interface SerialCb : com.sun.jna.Callback {      // fSerialDataCallBack
        fun invoke(h: Pointer, data: Pointer, len: Int, ud: Pointer?)
    }
}
val fh = com.sun.jna.Native.load("FHDEV_Net", FHNet::class.java)
```

Struct layouts (natural alignment):
- `FHNP_Preview_t` (36 B): `u8 btChannel, u8 btEncID, u8 btTransMode, u8 btBlocked, char chMultiCastIP[32]`. Use `{0, 1|2, 0, 1, 0…}`.
- `FHNP_SerialPort_t` (16 B): `i32 iBaudRate, i32 iDataBit, i32 iStopBit, u8 btParity, u8 btFlowCtrl, u8 btRes[2]`. Config type `FHNPEN_CFGType_SerialPortConfig = 12` (`fhapi/FHDEV_Net_DefineLibrary.java:62`).
- `FHNP_Capacity_t` (76 B): `char chSerialNum[32]; u8 btDevType; u8 res[3]; u32 dwHWVersion, dwFWVersion, dwFWBuildDate, dwSWVersion, dwSWBuildDate;` then 16 `u8` counts and `u8 res2[4]` (`fhapi/LPFHNP_Capacity_t_struct.java`).
- `FHNP_VFrameHead_t`: `u8 btFrameType, btVideoFormat, btRestartFlag, btRes; u16 wWidth, wHeight; u64 ullTimeStamp; u8 btRes2[]` (`fhapi/FHNP_VFrameHead_t.java`).

Rules:
- Keep strong references to the callback objects so the GC cannot collect them.
- Callbacks run on SDK threads. Copy the data out immediately.
- The same call order as in 1.2 applies.

---------------------------------------------------------------------------------------------------

## 2. XR872 family (`xr872://`, phone on 192.168.28.x). Pure Java, plain UDP, no crypto

Constants (`xr872devices/XR872Devices.java:22-24`):
- Device IP `192.168.28.1`.
- Video port **7070** (`jrdevices/ftp/Config.SERVER_PORT`).
- RxTx port **7080**.
- URL options `ip=`, `videoport=` and `reconnectifnoreceive=` are not used by this app.

### 2.1 Control / RxTx (`XR872RxTxCommunicator.java`)

- `DatagramSocket` with reuseAddress, **bound to local port 7080** (`:58-62`). The receive buffer is 1024 bytes and only datagrams whose source is 192.168.28.1 are accepted.
- `send(bytes)` sends a UDP datagram to `192.168.28.1:7080` with the **raw** 8-byte WLCarProtocol frame. There is no header, encryption or extra checksum (`:175`).
- Heartbeat: none. `startSendHeartBeatPackage` is not overridden, so it is a no-op. The 70 ms control resend effectively serves as the keepalive.
- Reconnect:
  - `reconnectIfNoReceive` defaults to false. If it were enabled, 3 s without any RX would trigger a reconnect (`:177`).
  - If sends fail with IOException for 3 s → reconnect.
  - `revTimeoutSencond` defaults to 0, so the 1 s watchdog in `connect()` (`:146-154`) is inactive.
- CMD channel (`XR872CMDCommunicator.connectInternal`, `:86-131`) reuses the same RxTx socket and only installs an RX filter. **No init is needed.**

Device-side command framing (useful for camera flip and switching):

```
CC 5A seq cmd len data... xor
```

- `xor` = XOR of bytes [2 .. n-2], i.e. from seq through the last data byte (`getCheckSum`, `:322-331`).

Known commands:

| Purpose | Bytes |
|---|---|
| Rotate on | `CC5A 01 01 02 01 03`, plus seq 2 and seq 3 copies |
| Rotate off | `CC5A 01 01 02 00 02` (also sent with seq 2 and 3) |
| Switch camera | `CC5A 01 04 02 00 07` (also seq 2 and 3) |
| Query SSID | `CC5A 01 A2 02 01 A0` |
| Query client flag | `CC5A 01 32 02 01 30` |
| Query firmware | `CC5A 01 30 02 01 32` |

- Replies to the queries have the form `CC 5A ? cmd len string… xor`, with string length `len-1`.
- The device pushes `cmd 0x17` (record start=1 / stop=2) and `cmd 0x18` (photo, data=1).

### 2.2 Video (`XR872VideoCommunicator.java`, `XR872VideoFrameDataExtractor.java`)

Connect:
1. `DatagramSocket` with reuseAddress, **bound to local port 7070** (`:132-135`).
2. From that socket, send the start command **to 192.168.28.1:7080** (the rxtx port):
   `CC 5A 01 82 02 36 B7` (`:137`). The XOR of `01 82 02 36` is `B7`.
3. The device then streams to the sender's port 7070. Accept only datagrams from 192.168.28.1. Receive buffer is 14720 bytes.

Stop / disconnect:
1. Send `CC 5A 01 82 02 37 B6` to device:7080 from the video socket and close it (`:163-165`).
2. Then sleep 1.5 s before any reconnect (`:209`).

Packet format (extractor `:23-61`):

```
[0] frameId (u8)
[1] lastPacket flag (1 = last packet of the frame)
[2] packetNum (u8, starts at 1, increments mod 256)
[3] battery/status byte (ignored for car)
[4..] JPEG fragment (len-4 bytes)
```

Reassembly rules:
- Accept a packet only if `len == 1472` (a full fragment) or `[1]==1`.
- `packetNum == 1` starts a new frame (records frameId, resets the buffer).
- Otherwise it must equal `(last+1)%256` and frameId must match; if not, drop the packet.
- Append the payload to the buffer. When the last flag is set, the frame is complete.
- Emit the frame only if it starts with `FF D8` and ends with `FF D9`. The maximum frame size is 300000 bytes; overflow resets the buffer.

Codec: **MJPEG**. Each frame is a complete baseline JPEG (`videoStreamFormat()="mjpeg"`, `:111`). There is no RTSP or other standard protocol. Expected resolution is about 1280x720 (ControlActivity:1414-1416 uses that for snapshots).

Timeouts and reconnect:
- `readFrameTimeOut` = 3000 ms (ControlActivity:536). If no complete frame arrives in 3 s → reconnect: stop command, close, 1.5 s pause, rebind 7070, start command.
- `shouldReconnectTimes` = -1 (infinite). Retry delay 50 ms plus a 500 ms sleep on bind failure.

### 2.3 XR872 minimal client

```
ctl = udp bind 7080 ; vid = udp bind 7070
vid.send(CC5A01820236B7 -> 192.168.28.1:7080)
every 70 ms: ctl.send(frame8 -> 192.168.28.1:7080)
vid.receive -> reassemble JPEG -> decode/display; 3 s without a frame -> send CC5A01820237B6, wait 1.5 s, resend start
on exit: vid.send(CC5A01820237B6)
```

---------------------------------------------------------------------------------------------------

## 3. Base-class behaviour common to both (deviceshub/base)

- `ConnectHandler` serialises all connect, disconnect and reconnect work for video (msg 101-103), CMD (104-106) and RxTx (107-109) on one looper thread.
  - Before every connect it calls `devices.IFNeedInitDevices()`, which for FH means login.
  - A failed attempt is retried after 50 ms while `shouldRetryConnect()` allows it.
  - A reconnect is: disconnectInternal, then a connect 10 ms later (`ConnectHandler.java`).
- `VideoCommunicator.readFrameTimeOut` defaults to 2e9 ms. ControlActivity sets it to 3000 ms.
- ControlActivity start order (`:524-553`):
  1. CMD connect.
  2. Video connect, via ijkVideoView start 300 ms later.
  3. RxTx connect and `startSendHeartBeatPackage(1000,{0})` (a no-op for FH and XR872).
  4. The 70 ms control timer.
