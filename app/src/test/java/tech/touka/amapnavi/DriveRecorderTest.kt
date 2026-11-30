package tech.touka.amapnavi

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.touka.amapnavi.core.model.CarState
import tech.touka.amapnavi.core.model.NaviState
import tech.touka.amapnavi.data.recorder.DriveRecorder

/**
 * 行车数据记录 CSV 格式化测试。
 */
class DriveRecorderTest {

    @Test
    fun `CSV表头字段齐全`() {
        val header = DriveRecorder.header()
        assertEquals(
            "timestamp,vEgo,vCruise,engaged,steerAngle,tbtTurnType,tbtDistance," +
                "trafficLightSeconds,trafficLightStatus,leadAccel,leftLeadVlead,rightLeadVlead",
            header
        )
    }

    @Test
    fun `CSV行格式正确`() {
        val car = CarState(vEgo = 60, vCruise = 80, engaged = true, steerAngle = 3.5f, leadAccel = 1.2f, leftLeadVlead = 75, rightLeadVlead = 0)
        val navi = NaviState(tbtTurnType = 65, tbtDistance = 500, trafficLightSeconds = 18, trafficLightStatus = 1)
        assertEquals(
            "1700000000000,60,80,true,3.5,65,500,18,1,1.2,75,0",
            DriveRecorder.formatCsvLine(1700000000000L, car, navi)
        )
    }

    @Test
    fun `默认值输出零和空`() {
        val line = DriveRecorder.formatCsvLine(0L, CarState(), NaviState())
        assertEquals("0,0,0,false,0.0,0,0,-1,0,0.0,0,0", line)
    }
}
