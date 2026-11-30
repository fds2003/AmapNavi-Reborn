package tech.touka.amapnavi.data.relay

import android.content.Context
import android.content.IntentFilter
import android.os.Environment
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import tech.touka.amapnavi.core.event.LaneAction
import tech.touka.amapnavi.core.event.OvertakeStatus
import tech.touka.amapnavi.core.event.SoundEvent
import tech.touka.amapnavi.core.model.CarState
import tech.touka.amapnavi.core.model.NaviState
import tech.touka.amapnavi.core.model.OvertakeSettings
import tech.touka.amapnavi.data.gps.withFallbackHeading
import tech.touka.amapnavi.cluster.ClusterRuntime
import tech.touka.amapnavi.cluster.ClusterStatus
import tech.touka.amapnavi.cluster.HsaeClusterTransport
import tech.touka.amapnavi.cluster.RepoClusterSettings
import tech.touka.amapnavi.data.amap.AmapBroadcastDecoder
import tech.touka.amapnavi.data.amap.AmapContract
import tech.touka.amapnavi.data.prefs.UserSettingsRepository
import tech.touka.amapnavi.data.recorder.DriveRecorder
import tech.touka.amapnavi.data.udp.C3Device
import tech.touka.amapnavi.data.udp.CarrotTelemetryParser
import tech.touka.amapnavi.data.udp.CarrotUdpClient
import tech.touka.amapnavi.data.udp.UdpDeviceDiscovery
import tech.touka.amapnavi.domain.decision.LeadVehicleEvaluator
import tech.touka.amapnavi.domain.decision.OvertakeStateMachine
import tech.touka.amapnavi.domain.decision.RampSpeedPlanner
import tech.touka.amapnavi.domain.decision.RouteLaneMarkingOracle
import tech.touka.amapnavi.domain.safety.LateralSafetyEvaluator
import tech.touka.amapnavi.ui.sound.SoundFeedbackEngine

/**
 * 车机端协同中继引擎（单进程单实例）。
 *
 * 负责把高德广播、C3 遥测、超车状态机、UDP 控制与音效编排成一条单向数据流：
 * AmapBroadcastDecoder / CarrotUdpClient -> StateFlow -> OvertakeStateMachine -> UI + C3。
 */
class RelayEngine private constructor(context: Context) {

    companion object {
        private const val SPEED_LIMIT_COMMAND = "SPEED_LIMIT"
        private const val LANE_CHANGE_COMMAND = "LANECHANGE"
        private const val CANCEL_COMMAND = "CANCEL_LANE_CHANGE"
        private const val TURN_TYPE_RIGHT = 3
        private const val RAMP_PLAN_START_DISTANCE_M = 500
        private const val TELEMETRY_TIMEOUT_MS = 1500L

        /**
         * 绿灯末段上升沿：绿灯剩余秒数从 >5 降到 1..5（进入最后 5 秒）时返回 true。
         * 用于「绿灯即将结束」声音提醒，让驾驶员提前准备起步。
         */
        fun isGreenEndEdge(prevStatus: Int, prevSeconds: Int, curStatus: Int, curSeconds: Int): Boolean =
            prevStatus in listOf(2, 4) && curStatus in listOf(2, 4) &&
                prevSeconds > 5 && curSeconds in 1..5

        @Volatile
        private var instance: RelayEngine? = null

        fun get(context: Context): RelayEngine {
            return instance ?: synchronized(this) {
                instance ?: RelayEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private val appContext: Context = context

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val settingsRepository = UserSettingsRepository.getInstance(appContext)
    private val soundEngine = SoundFeedbackEngine(appContext) {
        settingsRepository.getBoolean(UserSettingsRepository.KEY_APP_SPEAK, true)
    }
    private val decoder = AmapBroadcastDecoder()
    /** R-9：匝道参数接入设置页——目标速度与起始距离随设置页保存值生效。 */
    private val rampSpeedPlanner = RampSpeedPlanner(
        rampTargetSpeedKmh = settingsRepository.getInt(UserSettingsRepository.KEY_RAMP_SLOWDOWN_SPEED_H, 60),
        decelStartDistanceM = settingsRepository.getInt(UserSettingsRepository.KEY_RAMP_SLOWDOWN_DIST_H, 500)
        // 减速度 decelAcceleration 保持默认 1.0f
    )

    private val clusterRuntime = ClusterRuntime(
        transport = HsaeClusterTransport(),
        settings = RepoClusterSettings(settingsRepository)
    )

    /**
     * 仪表发帧诊断：默认不输出（Log.isLoggable 默认 INFO，DEBUG 被过滤）。
     * 现场定位闪动/重绘时执行 `setprop log.tag.ClusterDbg DEBUG` 即可打开，零常态开销。
     */
    private val clusterDebugSink: ((String) -> Unit)? =
        if (android.util.Log.isLoggable("ClusterDbg", android.util.Log.DEBUG)) {
            { msg -> android.util.Log.d("ClusterDbg", msg) }
        } else {
            null
        }

    init {
        clusterRuntime.setDebugSink(clusterDebugSink)
        decoder.debugSink = clusterDebugSink
    }

    val clusterStatusFlow: StateFlow<ClusterStatus> = clusterRuntime.status()

    private val _carStateFlow = MutableStateFlow(CarState())
    val carStateFlow: StateFlow<CarState> = _carStateFlow

    val naviStateFlow: StateFlow<NaviState> = decoder.naviStateFlow

    /** 车机 GPS 航向：高德未导航时的罗盘兜底数据源（不依赖 C3）。 */
    private val gpsHeadingProvider = tech.touka.amapnavi.data.gps.GpsHeadingProvider(appContext)

    /** 高德状态 + GPS 航向合并后的导航状态，仅用于仪表发布（UI 仍看上方的纯高德状态）。 */
    private val _mergedNaviFlow = MutableStateFlow(NaviState())

    private val _deviceFlow = MutableStateFlow<C3Device?>(null)
    val deviceFlow: StateFlow<C3Device?> = _deviceFlow

    private val _plannedRampSpeedFlow = MutableStateFlow(0)
    val plannedRampSpeedFlow: StateFlow<Int> = _plannedRampSpeedFlow

    /** E4：UDP 链路健康三档（STABLE/WEAK/LOST），由遥测看门狗每 100ms 分类。 */
    private val _linkHealthFlow = MutableStateFlow(LinkHealthLevel.STABLE)
    val linkHealthFlow: StateFlow<LinkHealthLevel> = _linkHealthFlow

    private val linkClassifier = LinkHealthClassifier()
    private var linkLastLevel = LinkHealthLevel.STABLE
    private var linkLastLostAt = 0L

    private val udpClient = CarrotUdpClient(
        scope = scope,
        onTelemetryPayload = { payload -> onTelemetry(payload) }
    )

    private val deviceDiscovery = UdpDeviceDiscovery(
        scope = scope,
        onDeviceFound = { device ->
            _deviceFlow.value = device
            udpClient.updateTarget(device.ip)
        }
    )

    private val stateMachine = OvertakeStateMachine(
        safetyEvaluator = LateralSafetyEvaluator(),
        laneOracle = RouteLaneMarkingOracle(),
        leadEvaluator = LeadVehicleEvaluator(),
        onControlCommand = { action, vCruise ->
            udpClient.sendControlCommand(
                LANE_CHANGE_COMMAND, action, vCruise,
                settingsRepository.getInt(UserSettingsRepository.KEY_OVERTAKE_MODE, 1)
            )
        },
        onCancelCommand = { action ->
            udpClient.sendControlCommand(CANCEL_COMMAND, action, 0)
        },
        onSound = { event -> soundEngine.play(event) }
    )

    private val _overtakeStatusFlow = MutableStateFlow(stateMachine.status())
    val overtakeStatusFlow: StateFlow<OvertakeStatus> = _overtakeStatusFlow

    @Volatile
    private var running = false

    private var rampBaseCruise = 0
    private var rampLastSentCruise = 0

    private var trafficLightMonitorJob: Job? = null
    private var lastTrafficLightStatus = 0
    private var lastGreenLightSeconds = 0

    /** 侧后盲区/侧向来车提醒（方案 A）：carStateFlow 上监测，上升沿发声。 */
    private var sideReminderJob: Job? = null
    private var sideReminderActive = false
    private var lastWatchoutAt = 0L

    /** CAR_WATCHOUT 冷却时间：盲区标志抖动时不重复刷音。 */
    private val watchoutCooldownMs = 5_000L

    /** 遥测心跳：tick 只在收包时运行，断流必须由独立线程发现 */
    private val telemetryWatchdog = TelemetryWatchdog(TELEMETRY_TIMEOUT_MS)
    private var telemetryWatchdogJob: Job? = null
    private var driveRecorderJob: Job? = null

    /** 启动中继；重复调用幂等。 */
    fun start() {
        if (running) return
        running = true
        try {
            appContext.registerReceiver(
                decoder,
                IntentFilter(AmapContract.ACTION_AMAP_SEND)
            )
        } catch (e: Exception) {
            // 高德广播注册失败不阻断 UDP 链路
        }
        udpClient.start()
        deviceDiscovery.start()
        startTrafficLightMonitor()
        startSideReminderMonitor()
        startTelemetryWatchdog()
        startDriveRecorder()
        gpsHeadingProvider.start()
        scope.launch {
            decoder.naviStateFlow.collect {
                _mergedNaviFlow.value = it.withFallbackHeading(gpsHeadingProvider.headingFlow.value)
            }
        }
        scope.launch {
            gpsHeadingProvider.headingFlow.collect { heading ->
                _mergedNaviFlow.value = decoder.naviStateFlow.value.withFallbackHeading(heading)
            }
        }
        clusterRuntime.start(scope, _mergedNaviFlow)
        _overtakeStatusFlow.value = stateMachine.status()
    }

    /** 停止中继并清空所有决策状态。 */
    fun stop() {
        if (!running) return
        running = false
        try {
            appContext.unregisterReceiver(decoder)
        } catch (e: Exception) {
            // 未注册时忽略
        }
        decoder.reset()
        clusterRuntime.stop()
        udpClient.stop()
        deviceDiscovery.stop()
        trafficLightMonitorJob?.cancel()
        trafficLightMonitorJob = null
        lastTrafficLightStatus = 0
        sideReminderJob?.cancel()
        sideReminderJob = null
        sideReminderActive = false
        telemetryWatchdogJob?.cancel()
        telemetryWatchdogJob = null
        telemetryWatchdog.reset()
        _linkHealthFlow.value = LinkHealthLevel.STABLE
        linkLastLevel = LinkHealthLevel.STABLE
        linkLastLostAt = 0L
        stateMachine.reset()
        _carStateFlow.value = CarState()
        _overtakeStatusFlow.value = stateMachine.status()
        _plannedRampSpeedFlow.value = 0
        rampBaseCruise = 0
        rampLastSentCruise = 0
    }

    /** 未配置时收到任何遥测包即自动学习 C3 源地址，这里同时接受主动配网。 */
    fun updateDevice(device: C3Device) {
        _deviceFlow.value = device
        udpClient.updateTarget(device.ip)
    }
    fun updateTargetDevice(host: String) {
        udpClient.updateTarget(host)
    }

    /** 重新发起局域网设备发现。 */
    fun rescanDevices() {
        if (!running) return
        deviceDiscovery.stop()
        deviceDiscovery.start()
    }

    fun isOvertakeEnabled(): Boolean = settingsRepository.settings.enabled

    fun setOvertakeEnabled(enabled: Boolean) {
        settingsRepository.setOvertakeEnabled(enabled)
        if (!enabled) {
            stateMachine.abort()
        }
        _overtakeStatusFlow.value = stateMachine.status()
    }

    /** 巡航设定增减，通过 SPEED_LIMIT 指令同步至 C3。 */
    fun nudgeCruise(delta: Int): Int {
        val current = _carStateFlow.value.vCruise
        val next = if (current <= 0) 30 else (current + delta).coerceIn(30, 160)
        udpClient.sendControlCommand(SPEED_LIMIT_COMMAND, LaneAction.KEEP, next)
        return next
    }

    /** 人工复位决策引擎：执行中的变道会先被撤销。 */
    fun resetDecision() {
        stateMachine.abort()
        _overtakeStatusFlow.value = stateMachine.status()
    }

    /** 仪表测试帧：直行 1.5km + 限速 80，用于现场标定。 */
    fun sendClusterTestFrame() {
        clusterRuntime.sendTestFrame()
    }

    /** 回放一帧 ADAS Position（transact 14 / type 458）。 */
    fun sendClusterAdasTestFrame(): Boolean = clusterRuntime.sendAdasTestFrame()

    /** 回放一帧 ADAS Meta（transact 14 / type 459）前导帧。 */
    fun sendClusterAdasMetaTestFrame(): Boolean = clusterRuntime.sendAdasMetaTestFrame()

    /** 标定用：直接发送指定 displayType 的 TBT 帧。 */
    fun sendClusterCalibrationFrame(displayType: Int): Boolean =
        clusterRuntime.sendCalibrationFrame(displayType)

    /** 检测 HSAE 仪表服务可达性与读权限。 */
    fun probeCluster(): tech.touka.amapnavi.cluster.ProbeResult = clusterRuntime.probe()

    private fun startTrafficLightMonitor() {
        if (trafficLightMonitorJob?.isActive == true) return
        trafficLightMonitorJob = scope.launch {
            decoder.naviStateFlow.collect { navi ->
                val previous = lastTrafficLightStatus
                if (previous == 1 && navi.trafficLightStatus == 2) {
                    soundEngine.play(SoundEvent.TRAFFIC_SIGN_GREEN)
                }
                // 绿灯末段提醒：剩余从 >5s 降到 1..5s 时提醒一次
                if (isGreenEndEdge(previous, lastGreenLightSeconds, navi.trafficLightStatus, navi.greenLightSeconds)) {
                    soundEngine.play(SoundEvent.TRAFFIC_SIGN_GREEN)
                }
                lastTrafficLightStatus = navi.trafficLightStatus
                lastGreenLightSeconds = navi.greenLightSeconds
            }
        }
    }

    /**
     * 方案 A：侧后盲区/侧向来车提醒。监测 carStateFlow，左侧或右侧盲区
     * （毫米波 BSD 或激光侧后）由「无车 → 有车」上升沿时发声（CAR_WATCHOUT），
     * 持续报警不重复刷音。
     */
    private fun startSideReminderMonitor() {
        if (sideReminderJob?.isActive == true) return
        sideReminderJob = scope.launch {
            _carStateFlow.collect { car ->
                val active = car.leftBlindspot || car.rightBlindspot ||
                    car.lidarLeftRearBlind || car.lidarRightRearBlind
                val now = SystemClock.elapsedRealtime()
                if (active && !sideReminderActive && now - lastWatchoutAt >= watchoutCooldownMs) {
                    soundEngine.play(SoundEvent.CAR_WATCHOUT)
                    lastWatchoutAt = now
                }
                sideReminderActive = active
            }
        }
    }

    private fun onTelemetry(payload: String) {
        telemetryWatchdog.onTelemetry(SystemClock.elapsedRealtime())
        val car = CarrotTelemetryParser.parse(payload)
        val navi = decoder.getFreshNaviState(2000L)
        _carStateFlow.value = car

        val settings: OvertakeSettings = settingsRepository.settings
        _overtakeStatusFlow.value = stateMachine.tick(car, navi, settings)

        updateRampSpeed(car, navi)
    }

    /**
     * 行车数据记录：每 1 秒落盘一行 CSV 到 /sdcard/logs/drive/，供事后回放分析。
     */
    private fun startDriveRecorder() {
        if (driveRecorderJob?.isActive == true) return
        driveRecorderJob = scope.launch {
            try {
                val base = File(Environment.getExternalStorageDirectory(), "logs")
                val dir = File(base, "drive")
                if (!dir.exists()) dir.mkdirs()
                val date = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                val file = File(dir, "drive_$date.csv")
                if (!file.exists()) file.appendText(DriveRecorder.header() + "\n")
                while (isActive) {
                    try {
                        file.appendText(
                            DriveRecorder.formatCsvLine(
                                System.currentTimeMillis(), _carStateFlow.value, decoder.naviStateFlow.value
                            ) + "\n"
                        )
                    } catch (_: Exception) {
                        // 写盘失败不阻断
                    }
                    delay(1000L)
                }
            } catch (_: Exception) {
                // 落盘目录创建失败则放弃记录
            }
        }
    }

    /**
     * 独立心跳看门狗：不依赖遥测包到达，每 100ms 检查一次。
     * 断流超过 1.5s 立即撤销执行中的变道并广播 TELEMETRY_LOST，避免状态机冻结在 EXECUTING。
     */
    private fun startTelemetryWatchdog() {
        if (telemetryWatchdogJob?.isActive == true) return
        telemetryWatchdogJob = scope.launch {
            while (isActive) {
                delay(100L)
                if (!running) continue
                val now = SystemClock.elapsedRealtime()
                if (telemetryWatchdog.shouldTrip(now)) {
                    _overtakeStatusFlow.value = stateMachine.onTelemetryLost(TELEMETRY_TIMEOUT_MS)
                }
                updateLinkHealth(now)
            }
        }
    }

    /**
     * E4：按「距上次遥测包」时长把链路分为 STABLE/WEAK/LOST 三档。
     * - WEAK 首次进入：语音「C3 信号弱」（LINK_WEAK）
     * - LOST 首次进入：语音「智驾断联，请接管」（LINK_LOST）+ 自动发 CANCEL 撤销执行中变道
     * - 恢复 STABLE：复位。同档内不重复发声/取消。
     */
    private fun updateLinkHealth(nowMs: Long) {
        // 未建立过连接（无设备/无遥测）保持 STABLE，不误报
        if (telemetryWatchdog.lastTelemetryAtMs() == 0L) {
            _linkHealthFlow.value = LinkHealthLevel.STABLE
            linkLastLevel = LinkHealthLevel.STABLE
            return
        }
        val level = linkClassifier.classify(nowMs - telemetryWatchdog.lastTelemetryAtMs())
        val changed = level != linkLastLevel
        linkLastLevel = level
        _linkHealthFlow.value = level
        if (!changed) return
        when (level) {
            LinkHealthLevel.WEAK -> soundEngine.play(SoundEvent.LINK_WEAK)
            LinkHealthLevel.LOST -> {
                soundEngine.play(SoundEvent.LINK_LOST)
                udpClient.sendControlCommand(CANCEL_COMMAND, LaneAction.KEEP, 0)
                linkLastLostAt = nowMs
            }
            LinkHealthLevel.STABLE -> { /* 恢复，无需动作 */ }
        }
    }

    /**
     * 匝道平滑减速：仅在高速右转/出口匝道 500m 内生效，驶离后恢复基线巡航速度。
     */
    private fun updateRampSpeed(car: CarState, navi: NaviState) {
        val inRampZone = navi.navValid &&
            navi.isHighway &&
            navi.tbtTurnType == TURN_TYPE_RIGHT &&
            navi.tbtDistance in 0..RAMP_PLAN_START_DISTANCE_M

        if (!inRampZone) {
            if (rampLastSentCruise > 0 && rampBaseCruise > rampLastSentCruise) {
                udpClient.sendControlCommand(SPEED_LIMIT_COMMAND, LaneAction.KEEP, rampBaseCruise)
            }
            rampBaseCruise = 0
            rampLastSentCruise = 0
            _plannedRampSpeedFlow.value = 0
            return
        }

        if (rampBaseCruise <= 0) {
            rampBaseCruise = car.vCruise
        }
        if (rampBaseCruise <= 0) return

        val planned = rampSpeedPlanner.calculateCruiseSpeed(navi.tbtDistance, rampBaseCruise)
        if (planned < rampBaseCruise && planned != rampLastSentCruise) {
            rampLastSentCruise = planned
            udpClient.sendControlCommand(SPEED_LIMIT_COMMAND, LaneAction.KEEP, planned)
        }
        _plannedRampSpeedFlow.value = planned
    }
}
