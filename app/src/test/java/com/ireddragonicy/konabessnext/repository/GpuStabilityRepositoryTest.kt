package com.ireddragonicy.konabessnext.repository

import com.ireddragonicy.konabessnext.model.gpu.FailureReason
import com.ireddragonicy.konabessnext.model.gpu.GpuStabilityUiState
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuStabilityRepositoryTest {

    private class FakeShellExecutor(
        override val isRootMode: Boolean = true,
        private val onOutput: (Array<out String>) -> List<String> = { emptyList() },
        private val onCheck: (Array<out String>) -> Boolean = { true },
    ) : ShellExecutor {
        val checkedCommands = mutableListOf<List<String>>()

        override suspend fun execForOutput(vararg commands: String): List<String> {
            return onOutput(commands)
        }

        override suspend fun execAndCheck(vararg commands: String): Boolean {
            checkedCommands += commands.toList()
            return onCheck(commands)
        }
    }

    @Test
    fun pinFrequency_writesMaxBeforeMinWhenUpscaling() = runTest {
        val executor = FakeShellExecutor(
            onOutput = { cmds ->
                if (cmds.firstOrNull()?.contains("max_freq") == true) listOf("300000000")
                else emptyList()
            },
        )
        val repo = GpuStabilityRepository(executor)

        val ok = repo.pinFrequency("/sys/class/kgsl/kgsl-3d0/devfreq", 800_000_000L)

        assertTrue(ok)
        val freqWrites = executor.checkedCommands.last()
        assertEquals(
            listOf(
                "echo 800000000 > /sys/class/kgsl/kgsl-3d0/devfreq/max_freq",
                "echo 800000000 > /sys/class/kgsl/kgsl-3d0/devfreq/min_freq",
            ),
            freqWrites,
        )
    }

    @Test
    fun pinFrequency_writesMinBeforeMaxWhenDownscaling() = runTest {
        val executor = FakeShellExecutor(
            onOutput = { cmds ->
                if (cmds.firstOrNull()?.contains("max_freq") == true) listOf("900000000")
                else emptyList()
            },
        )
        val repo = GpuStabilityRepository(executor)

        val ok = repo.pinFrequency("/sys/class/kgsl/kgsl-3d0/devfreq", 300_000_000L)

        assertTrue(ok)
        val freqWrites = executor.checkedCommands.last()
        assertEquals(
            listOf(
                "echo 300000000 > /sys/class/kgsl/kgsl-3d0/devfreq/min_freq",
                "echo 300000000 > /sys/class/kgsl/kgsl-3d0/devfreq/max_freq",
            ),
            freqWrites,
        )
    }

    @Test
    fun runStabilityTest_continuesOnThrottleWhenAbortOnThrottleIsFalse() = runTest {
        val node = "/sys/class/kgsl/kgsl-3d0/devfreq"
        var currentTarget = 0L
        val executor = FakeShellExecutor(
            onOutput = { cmds ->
                val cmd = cmds.firstOrNull().orEmpty()
                when {
                    cmd.contains("thermal_zone*/type") -> listOf("/sys/class/thermal/thermal_zone5|gpuss-0-usr")
                    cmd.contains("thermal_zone5/temp") -> listOf("52000")
                    cmd.contains("cat '$node/governor'") -> listOf("msm-adreno-tz")
                    cmd.contains("cat '$node/min_freq'") -> listOf("200000000")
                    cmd.contains("cat '$node/max_freq'") -> listOf("900000000")
                    cmd.contains("cur_freq") && !cmd.contains("echo \"F:") -> listOf("500000000")
                    cmd.contains("gpu_busy_percentage") && !cmd.contains("echo \"F:") -> listOf("80")
                    cmd.contains("echo \"F:") -> {
                        // First frequency throttles (300M < 70% of 800M), second passes (500M == 500M)
                        val reportedFreq = if (currentTarget == 800_000_000L) 300_000_000L else currentTarget
                        listOf("F:$reportedFreq", "B:90", "T:55000")
                    }
                    else -> emptyList()
                }
            },
            onCheck = { cmds ->
                cmds.forEach { c ->
                    if (c.contains("> $node/max_freq")) {
                        currentTarget = c.substringAfter("echo ").substringBefore(" >").trim().toLongOrNull() ?: currentTarget
                    }
                }
                true
            },
        )
        val repo = GpuStabilityRepository(executor)
        val state = GpuStabilityUiState(
            isRootPinningCapable = true,
            activeFrequenciesHz = listOf(800_000_000L, 500_000_000L),
            durationPerPointSec = 3,
            throttlingRatioPct = 70,
            abortOnThrottle = false,
        )

        val events = repo.runStabilityTest(state).toList()
        val finished = events.filterIsInstance<GpuStabilityRepository.TestEvent.PointFinished>()
        assertEquals(2, finished.size)
        assertFalse(finished[0].result.passed)
        assertTrue(finished[0].result.failureReason is FailureReason.ThrottledBelow)
        assertTrue(finished[1].result.passed)
        assertTrue(events.last() is GpuStabilityRepository.TestEvent.AllCompleted)
    }

    @Test
    fun runStabilityTest_abortsOnThrottleWhenAbortOnThrottleIsTrue() = runTest {
        val node = "/sys/class/kgsl/kgsl-3d0/devfreq"
        val executor = FakeShellExecutor(
            onOutput = { cmds ->
                val cmd = cmds.firstOrNull().orEmpty()
                when {
                    cmd.contains("thermal_zone*/type") -> listOf("/sys/class/thermal/thermal_zone5|gpuss-0-usr")
                    cmd.contains("thermal_zone5/temp") -> listOf("52000")
                    cmd.contains("cat '$node/governor'") -> listOf("msm-adreno-tz")
                    cmd.contains("cat '$node/min_freq'") -> listOf("200000000")
                    cmd.contains("cat '$node/max_freq'") -> listOf("900000000")
                    cmd.contains("cur_freq") && !cmd.contains("echo \"F:") -> listOf("300000000")
                    cmd.contains("gpu_busy_percentage") && !cmd.contains("echo \"F:") -> listOf("80")
                    cmd.contains("echo \"F:") -> listOf("F:300000000", "B:90", "T:55000")
                    else -> emptyList()
                }
            },
        )
        val repo = GpuStabilityRepository(executor)
        val state = GpuStabilityUiState(
            isRootPinningCapable = true,
            activeFrequenciesHz = listOf(800_000_000L, 500_000_000L),
            durationPerPointSec = 3,
            throttlingRatioPct = 70,
            abortOnThrottle = true,
        )

        val events = repo.runStabilityTest(state).toList()
        val finished = events.filterIsInstance<GpuStabilityRepository.TestEvent.PointFinished>()
        assertEquals(1, finished.size)
        val last = events.last()
        assertTrue(last is GpuStabilityRepository.TestEvent.Failed)
        assertTrue((last as GpuStabilityRepository.TestEvent.Failed).reason is FailureReason.ThrottledBelow)
    }

    @Test
    fun parsePercentInt_handlesVendorFormats() {
        assertEquals(99, parsePercentInt("99"))
        assertEquals(99, parsePercentInt(" 99% "))
        assertEquals(99, parsePercentInt("99.5%"))
        assertEquals(0, parsePercentInt("0 %"))
        assertEquals(null, parsePercentInt("105"))
        assertEquals(null, parsePercentInt("N/A"))
    }
}
