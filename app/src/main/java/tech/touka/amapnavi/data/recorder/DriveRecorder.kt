package tech.touka.amapnavi.data.recorder

import tech.touka.amapnavi.core.model.CarState
import tech.touka.amapnavi.core.model.NaviState

/**
 * 行车数据记录器（CSV 格式化，纯 Kotlin 可测试）。
 *
 * 记录驾驶分析关键数据，供事后回放/调优。文件落盘由宿主（RelayEngine/MainActivity）负责，
 * 本对象只负责纯函数格式化，便于 JVM 单测覆盖。
 */
object DriveRecorder {

    fun header(): String =
        "timestamp,vEgo,vCruise,engaged,steerAngle,tbtTurnType,tbtDistance," +
            "trafficLightSeconds,trafficLightStatus,leadAccel,leftLeadVlead,rightLeadVlead"

    fun formatCsvLine(timestamp: Long, car: CarState, navi: NaviState): String =
        listOf(
            timestamp.toString(),
            car.vEgo.toString(),
            car.vCruise.toString(),
            car.engaged.toString(),
            car.steerAngle.toString(),
            navi.tbtTurnType.toString(),
            navi.tbtDistance.toString(),
            navi.trafficLightSeconds.toString(),
            navi.trafficLightStatus.toString(),
            car.leadAccel.toString(),
            car.leftLeadVlead.toString(),
            car.rightLeadVlead.toString()
        ).joinToString(",")
}
