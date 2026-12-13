package io.github.gcbond.openhc.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VehicleReadOnlyProbeTest {
    private class FakeBackend(
        private val speed: VehicleReadOnlyProbe.ReadResult<Int> = VehicleReadOnlyProbe.ReadResult.success(42),
        private val reverse: VehicleReadOnlyProbe.ReadResult<Boolean> = VehicleReadOnlyProbe.ReadResult.success(false),
        private val frame: VehicleReadOnlyProbe.ReadResult<Int> = VehicleReadOnlyProbe.ReadResult.success(7),
        private val quickReverse: VehicleReadOnlyProbe.ReadResult<Boolean> = VehicleReadOnlyProbe.ReadResult.success(true),
        private val cameraType: VehicleReadOnlyProbe.ReadResult<Int> = VehicleReadOnlyProbe.ReadResult.success(2),
        private val turnLight: VehicleReadOnlyProbe.ReadResult<Int> = VehicleReadOnlyProbe.ReadResult.success(0),
    ) : VehicleReadOnlyProbe.Backend {
        val calls = mutableListOf<String>()

        override fun getSpeed() = speed.also { calls += "speed" }
        override fun getReverseState() = reverse.also { calls += "reverse" }
        override fun getFrameType() = frame.also { calls += "frame" }
        override fun getQuickReverseState() = quickReverse.also { calls += "quick_reverse" }
        override fun getCameraType() = cameraType.also { calls += "camera_type" }
        override fun getTurnLight() = turnLight.also { calls += "turn_light" }
    }

    @Test
    fun sampleUsesOnlyMinimalReadWhitelistAndKeepsRawValues() {
        val backend = FakeBackend(
            speed = VehicleReadOnlyProbe.ReadResult.success(-12),
            reverse = VehicleReadOnlyProbe.ReadResult.success(false),
            frame = VehicleReadOnlyProbe.ReadResult.success(-1),
        )

        val result = VehicleReadOnlyProbe(backend).sample()

        assertEquals(listOf("speed", "reverse", "frame", "turn_light"), backend.calls)
        assertEquals("-12", result["speed_raw"])
        assertEquals("ok", result["speed_status"])
        assertEquals("false", result["reverse_active"])
        assertEquals("ok", result["reverse_status"])
        assertEquals("-1", result["avm_frame"])
        assertEquals("ok", result["avm_frame_status"])
        assertEquals("unknown", result["speed_unit"])
        assertEquals("unknown", result["mcu_sample_age_ms"])
        assertEquals("not_exposed_by_oem_binder", result["gear_status"])
        assertEquals("0", result["turn_light_raw"])
        assertEquals("unknown", result["physical_reverse"])
        assertEquals("unknown", result["trigger_source"])
        assertEquals("true", result["probe_read_only"])
        assertEquals("ok", result["probe_status"])
    }

    @Test fun unavailableTurnSignalNeverBecomesZeroOrAnInferredReverse() {
        val result = VehicleReadOnlyProbe(FakeBackend(
            reverse = VehicleReadOnlyProbe.ReadResult.success(true),
            turnLight = VehicleReadOnlyProbe.ReadResult.failure(VehicleReadOnlyProbe.Status.PERMISSION_DENIED),
        )).sample()
        assertEquals("unknown", result["turn_light_raw"])
        assertEquals("permission_denied", result["turn_light_status"])
        assertEquals("unknown", result["physical_reverse"])
        assertEquals("unknown", result["trigger_source"])
        assertEquals("partial", result["probe_status"])
    }

    @Test
    fun snapshotAddsOnlyExplicitReadCapabilities() {
        val backend = FakeBackend()

        val result = VehicleReadOnlyProbe(backend).snapshot()

        assertEquals(
            listOf("speed", "reverse", "frame", "turn_light", "quick_reverse", "camera_type"),
            backend.calls,
        )
        assertEquals("true", result["quick_reverse_active"])
        assertEquals("ok", result["quick_reverse_status"])
        assertEquals("2", result["camera_type"])
        assertEquals("ok", result["camera_type_status"])
        assertEquals("0", result["turn_light_raw"])
        assertEquals("ok", result["turn_light_status"])
        assertTrue(result.getValue("java.vm.name").length <= 64)
        assertTrue(result.getValue("java.vm.version").length <= 64)
        assertTrue(result.getValue("xposed_bridge_present") == "true" || result.getValue("xposed_bridge_present") == "false")
        assertTrue(result.getValue("sdk_path_present") == "true" || result.getValue("sdk_path_present") == "false")
        assertEquals("ok", result["probe_status"])
    }

    @Test
    fun missingDeniedDeadAndGenericErrorsRemainPerFieldAndNeverBecomeFalseOrZero() {
        val backend = FakeBackend(
            speed = VehicleReadOnlyProbe.ReadResult.failure(VehicleReadOnlyProbe.Status.MISSING_SERVICE),
            reverse = VehicleReadOnlyProbe.ReadResult.failure(VehicleReadOnlyProbe.Status.PERMISSION_DENIED),
            frame = VehicleReadOnlyProbe.ReadResult.failure(VehicleReadOnlyProbe.Status.DEAD_BINDER),
            quickReverse = VehicleReadOnlyProbe.ReadResult.failure(VehicleReadOnlyProbe.Status.SDK_UNAVAILABLE),
            cameraType = VehicleReadOnlyProbe.ReadResult.failure(VehicleReadOnlyProbe.Status.ERROR),
            turnLight = VehicleReadOnlyProbe.ReadResult.success(0),
        )

        val result = VehicleReadOnlyProbe(backend).snapshot()

        assertEquals("unknown", result["speed_raw"])
        assertEquals("missing_service", result["speed_status"])
        assertEquals("unknown", result["reverse_active"])
        assertEquals("permission_denied", result["reverse_status"])
        assertEquals("unknown", result["avm_frame"])
        assertEquals("dead_binder", result["avm_frame_status"])
        assertEquals("unknown", result["quick_reverse_active"])
        assertEquals("sdk_unavailable", result["quick_reverse_status"])
        assertEquals("unknown", result["camera_type"])
        assertEquals("error", result["camera_type_status"])
        assertEquals("0", result["turn_light_raw"])
        assertEquals("ok", result["turn_light_status"])
        assertEquals("partial", result["probe_status"])
        assertEquals(6, backend.calls.size)
    }

    @Test
    fun successfulWrongRuntimeTypesAreRejectedAsErrors() {
        @Suppress("UNCHECKED_CAST")
        fun wrongInteger(): VehicleReadOnlyProbe.ReadResult<Int> =
            VehicleReadOnlyProbe.ReadResult.success("not-an-int") as VehicleReadOnlyProbe.ReadResult<Int>

        @Suppress("UNCHECKED_CAST")
        fun wrongBoolean(): VehicleReadOnlyProbe.ReadResult<Boolean> =
            VehicleReadOnlyProbe.ReadResult.success("not-a-bool") as VehicleReadOnlyProbe.ReadResult<Boolean>

        val result = VehicleReadOnlyProbe(
            FakeBackend(speed = wrongInteger(), reverse = wrongBoolean()),
        ).sample()

        assertEquals("unknown", result["speed_raw"])
        assertEquals("error", result["speed_status"])
        assertEquals("unknown", result["reverse_active"])
        assertEquals("error", result["reverse_status"])
        assertEquals("partial", result["probe_status"])
    }

    @Test
    fun snapshotIsImmutableAndBackendHasNoWriteOrCallbackSurface() {
        val result = VehicleReadOnlyProbe(FakeBackend()).snapshot()

        @Suppress("UNCHECKED_CAST")
        val mutable = result as MutableMap<String, String>
        assertFailsWith<UnsupportedOperationException> { mutable["speed_raw"] = "999" }

        val methods = VehicleReadOnlyProbe.Backend::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(
            setOf(
                "getSpeed",
                "getReverseState",
                "getFrameType",
                "getQuickReverseState",
                "getCameraType",
                "getTurnLight",
            ),
            methods,
        )
        assertTrue(methods.none { it.startsWith("set") || it.startsWith("register") || it.startsWith("req") || it.startsWith("notify") })
    }
}
