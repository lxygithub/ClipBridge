package top.ieop.clipbridge

/**
 * JNI 桥：对应 `android/jni/src/lib.rs` 里的导出函数。
 *
 * 所有 native 调用都可能阻塞（建连、等 ACK），**不要在主线程调用**。
 */
object Native {
    init {
        System.loadLibrary("clipbridge_android")
    }

    /** 启动长连接会话；deviceName 会随 HELLO 发给电脑，电脑端显示「已连接 <名字>」。 */
    external fun nativeStart(dir: String, peer: String, relay: String, deviceName: String, listener: Any): Boolean

    external fun nativeStop()

    /**
     * 前台/后台切换：前台心跳 8s、两次失败就断；后台 20s、三次失败才断。
     * 切到前台时顺便踢一次探活，用户一打开 app 就知道链路到底死没死。
     */
    external fun nativeSetForeground(fg: Boolean)

    /** 距离上次确认链路活着过了多少毫秒；-1 表示这次会话还没连过。 */
    external fun nativeIdleMs(): Long

    /** 发一条文本到 PC，返回是否收到 ACK。 */
    external fun nativeSendText(text: String): Boolean

    /** 发一个文件到 PC；返回是否把数据写完了（校验结果走 onFileSent）。 */
    external fun nativeSendFile(path: String): Boolean

    /** 发一张图（PNG 字节，Kotlin 侧已编码）；返回是否收到 ACK。 */
    external fun nativeSendImage(png: ByteArray): Boolean

    /** 取消当前正在接收的传输；返回是否真的有一笔在跑。 */
    external fun nativeCancelTransfer(): Boolean

    /** `"<id>|<relay>|<state>"` */
    external fun nativeSelfInfo(): String

    external fun nativeAckedSeq(): Long

    /** 当前链路：`direct|12`（直连 12ms）/ `relay|312` / 空串（没连上） */
    external fun nativePathStatus(): String

    /** 手机收到的文件 + 手机发出去的文件，JSON 数组：[{name,size,mtime,path,outgoing}] */
    external fun nativeListFiles(): String

    /** 电脑的显示名（来自电脑发的 HELLO），没连过就是空串 */
    external fun nativePeerName(): String

    /** 当前目标电脑的 EndpointId（多台电脑时给历史打命名空间，避免两台的 seq 撞在一起） */
    external fun nativePeerId(): String

    /**
     * 把连接目标钉死在这一台（用户在电脑列表里手点的）。
     * 会话在跑的时候会立刻掐掉旧连接、改用这一台重连；返回 false = id 不是合法的 EndpointId。
     */
    external fun nativeSelectPeer(id: String): Boolean

    /** 这台电脑现在是否可达。会阻塞（最多 3 秒），只在 Dispatchers.IO 里调。 */
    external fun nativePeerOnline(id: String): Boolean

    /** 开启投屏发送流（先写 MSG_MIRROR_START，记下画面尺寸）。 */
    external fun nativeSendMirrorStart(w: Int, h: Int, h264: Boolean): Boolean

    /** 写一帧投屏数据（H.264 码流 / 兼容旧 JPEG）；返回 false 表示流断了，采集应立刻停。 */
    external fun nativeSendMirrorFrame(jpeg: ByteArray): Boolean

    /** 手机端点黑幕/点亮屏幕后，把状态回传给电脑。 */
    external fun nativeSendMirrorBlackoutState(on: Boolean): Boolean

    /** 结束投屏流。 */
    external fun nativeSendMirrorEnd()

    /** 投屏诊断统计（JSON）：开一条临时控制流发给电脑，电脑端写进日志。 */
    external fun nativeSendStats(json: String): Boolean
}

/** Rust 侧通过 JNI 回调这些方法，方法名与签名必须保持一致。 */
interface BridgeListener {
    fun onClipText(seq: Long, text: String)
    fun onState(state: String)

    /** 文件落地完成（当前落在 app 私有目录 inbox/ 下）。 */
    fun onFile(name: String, path: String, size: Long) {}

    /** 电脑发来一张图：PNG 已落在 inbox/，UI 用来显示缩略图。 */
    fun onImage(seq: Long, path: String, w: Long, h: Long) {}

    /** 握手后电脑甩来的历史快照（JSON），静默合并进时间线，不弹通知。 */
    fun onHistory(json: String) {}

    /** 文件接收进度，用于进度通知。 */
    fun onFileProgress(name: String, done: Long, total: Long) {}

    /** 文件发送进度（手机 → 电脑）。和接收分开，界面才能写清方向。 */
    fun onFileSendProgress(name: String, done: Long, total: Long) {}

    /** 手机发出去的文件，电脑回报校验结果。 */
    fun onFileSent(name: String, ok: Boolean) {}

    /**
     * 电脑自报名字（HELLO）。id 和名字来自同一条 HELLO，配对表按它落库，
     * 不会出现「甲的名字记到乙头上」。
     */
    fun onPeerName(id: String, name: String) {}

    /** 电脑请求投屏（通知栏/前台提示用户点开授权录屏）。 */
    fun onMirrorRequest() {}

    /** 电脑要求停止投屏。 */
    fun onMirrorStop() {}

    /** 电脑键鼠事件（JSON）：left/tap/drag 归一化坐标、scroll、key、text。 */
    fun onMirrorInput(json: String) {}

    /** 电脑端需要重新对齐画面（解码积压/丢帧后）：让编码器立刻出一个关键帧。 */
    fun onMirrorKeyframe() {}

    /** 电脑投屏页切换「手机黑屏 / 点亮屏幕」。 */
    fun onMirrorBlackout(on: Boolean) {}
}
