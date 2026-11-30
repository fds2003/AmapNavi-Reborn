package tech.touka.amapnavi

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.touka.amapnavi.data.relay.RelayEngine

/**
 * 绿灯末段提醒上升沿检测测试。
 */
class RelayEngineTest {

    @Test
    fun `绿灯末段上升沿触发`() {
        // 绿灯剩余从 >5 降到 1..5 时触发
        assertTrue(RelayEngine.isGreenEndEdge(2, 6, 2, 5))
        assertTrue(RelayEngine.isGreenEndEdge(4, 8, 4, 3))
    }

    @Test
    fun `红灯不触发绿灯末段`() {
        assertFalse(RelayEngine.isGreenEndEdge(1, 6, 2, 5))  // 前态红灯
        assertFalse(RelayEngine.isGreenEndEdge(2, 6, 1, 5))  // 当前红灯
        assertFalse(RelayEngine.isGreenEndEdge(3, 6, 3, 5))  // 黄灯
    }

    @Test
    fun `未进入末段不触发`() {
        assertFalse(RelayEngine.isGreenEndEdge(2, 10, 2, 8))  // 还在 8s
        assertFalse(RelayEngine.isGreenEndEdge(2, 4, 2, 3))   // 前态已在末段
        assertFalse(RelayEngine.isGreenEndEdge(2, 6, 2, 6))   // 无变化
    }

    @Test
    fun `绿灯末段边界5秒和1秒`() {
        assertTrue(RelayEngine.isGreenEndEdge(2, 6, 2, 5))    // 刚好 5s
        assertTrue(RelayEngine.isGreenEndEdge(2, 6, 2, 1))    // 刚好 1s
        assertFalse(RelayEngine.isGreenEndEdge(2, 6, 2, 0))   // 0s 越界
    }
}
