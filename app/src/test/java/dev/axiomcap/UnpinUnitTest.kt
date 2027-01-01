package dev.axiomcap

import org.junit.Assert.*
import org.junit.Test

class UnpinUnitTest : LocalizedTest() {
    private val sampleSha = "a".repeat(64)
    private val sampleSubHash = "1821605e"
    private val sampleMacKey = "b".repeat(64)

    @Test
    fun serializeProducesStrictConfigAndStripsBlocklist() {
        val cfg = UnpinConfig(
            enabled = true,
            followCaptureApps = false,
            customApps = CaptureApps(AppMode.INCLUDE, setOf("dev.netlab", "com.example.demo")),
            mode = UnpinPolicyMode.CA_BOUND,
            enableNative = true,
            enableJava = true,
            enableFlutter = true,
            generation = 42,
        )
        val raw = cfg.serialize(
            effectiveApps = cfg.customApps,
            caSha256 = sampleSha,
            caSubjectHash = sampleSubHash,
            captureActive = true,
            captureExpiresAtSec = 1797676920L,
            sessionId = "550e8400-e29b-41d4-a716-446655440000",
            sessionMacGen = 12L,
            sessionMacKeyHex = sampleMacKey,
        )
        val lines = raw.lines().filter { it.isNotEmpty() }
        assertTrue("version=1" in lines)
        assertTrue("generation=42" in lines)
        assertTrue("enabled=1" in lines)
        assertTrue("capture_active=1" in lines)
        assertTrue("capture_expires_at=1797676920" in lines)
        assertTrue("session_mac_gen=12" in lines)
        assertTrue("session_mac_key=$sampleMacKey" in lines)
        assertTrue("mode=ca_bound" in lines)
        assertTrue("enable_native=1" in lines)
        assertTrue("enable_java=1" in lines)
        assertTrue("enable_static_tls=1" in lines)
        assertTrue("replay_delegate_fallback=0" in lines)
        assertTrue("java_provider_mode=auto" in lines)
        assertTrue("bundle_transport=ext" in lines)
        assertTrue("ca_sha256=$sampleSha" in lines)

        // Version gating: old 303 module must NOT receive v304 keys (fail-closed unknown key).
        val legacy303 = cfg.serialize(
            effectiveApps = cfg.customApps,
            caSha256 = sampleSha,
            caSubjectHash = sampleSubHash,
            captureActive = true,
            captureExpiresAtSec = 1797676920L,
            sessionId = "legacy303",
            sessionMacGen = 12L,
            sessionMacKeyHex = sampleMacKey,
            targetModuleVersionCode = 303,
            bundleDir = "/data/user/0/dev.axiomcap/no_backup/unpin/bundles",
        )
        assertFalse(legacy303.contains("replay_delegate_fallback="))
        assertFalse(legacy303.contains("java_provider_mode="))
        assertFalse(legacy303.contains("bundle_transport="))
        assertFalse(legacy303.contains("bundle_dir="))

        // bundle_transport=shm with valid bundle_dir.
        val shmCfg = cfg.copy(
            replayDelegateFallback = true,
            javaProviderMode = UnpinJavaProviderMode.MINIMAL,
            bundleTransport = UnpinBundleTransport.SHM,
        ).serialize(
            effectiveApps = cfg.customApps,
            caSha256 = sampleSha,
            caSubjectHash = sampleSubHash,
            captureActive = true,
            captureExpiresAtSec = 1797676920L,
            sessionId = "shm1",
            sessionMacGen = 12L,
            sessionMacKeyHex = sampleMacKey,
            targetModuleVersionCode = 304,
            bundleDir = "/data/user/0/dev.axiomcap/no_backup/unpin/bundles",
        )
        assertTrue("replay_delegate_fallback=1" in shmCfg.lines())
        assertTrue("java_provider_mode=minimal" in shmCfg.lines())
        assertTrue("bundle_transport=shm" in shmCfg.lines())
        assertTrue("bundle_dir=/data/user/0/dev.axiomcap/no_backup/unpin/bundles" in shmCfg.lines())

        // Invalid bundle_dir outside dev.axiomcap private dir must be rejected.
        assertThrows(IllegalArgumentException::class.java) {
            cfg.copy(bundleTransport = UnpinBundleTransport.SHM).serialize(
                effectiveApps = cfg.customApps,
                caSha256 = sampleSha,
                caSubjectHash = sampleSubHash,
                captureActive = true,
                captureExpiresAtSec = 1797676920L,
                sessionId = "shm2",
                sessionMacGen = 12L,
                sessionMacKeyHex = sampleMacKey,
                targetModuleVersionCode = 304,
                bundleDir = "/data/local/tmp/evil",
            )
        }
        assertTrue("ca_subject_hash=$sampleSubHash" in lines)
        assertTrue("scope=include" in lines)
        assertTrue("package=com.example.demo" in lines)
        assertTrue("package=dev.netlab" in lines)

        val javaOff = cfg.copy(enableJava = false).serialize(
            effectiveApps = cfg.customApps,
            caSha256 = sampleSha,
            caSubjectHash = sampleSubHash,
            captureActive = false,
            captureExpiresAtSec = 0L,
            sessionId = "s2",
            sessionMacGen = 12L,
            sessionMacKeyHex = sampleMacKey,
        )
        assertTrue("enable_java=0" in javaOff.lines())
        // Capture inactive must blank out session_mac_key.
        assertTrue("session_mac_key=" in javaOff.lines())

        // Disabled config must also blank out session_mac_key even while capture is active.
        val disabledActive = cfg.copy(enabled = false).serialize(
            effectiveApps = cfg.customApps,
            caSha256 = sampleSha,
            caSubjectHash = sampleSubHash,
            captureActive = true,
            captureExpiresAtSec = 1797676920L,
            sessionId = "s3",
            sessionMacGen = 12L,
            sessionMacKeyHex = sampleMacKey,
        )
        assertTrue("enabled=0" in disabledActive.lines())
        assertTrue("session_mac_key=" in disabledActive.lines())
        assertFalse(disabledActive.contains(sampleMacKey))
    }

    @Test
    fun serializeRejectsMissingCaForCaBoundAndSanitizesSessionId() {
        val cfg = UnpinConfig(enabled = true, mode = UnpinPolicyMode.CA_BOUND, generation = 1)
        assertThrows(IllegalArgumentException::class.java) {
            cfg.serialize(CaptureApps.All, null, null, false, 0, "abc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            cfg.serialize(CaptureApps.All, "bad-sha", sampleSubHash, false, 0, "abc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            cfg.serialize(CaptureApps.All, sampleSha, "not-hash", false, 0, "abc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            cfg.serialize(CaptureApps.All, sampleSha, sampleSubHash, true, 100, "abc", 1L, "bad-mac")
        }
        // Session ID injection characters must be stripped; ALL scope exceeds the 3-app limit
        // so serialized config disables hooking and strips session_mac_key.
        val out = cfg.serialize(CaptureApps.All, sampleSha, sampleSubHash, true, 100, "abc;rm -rf /\n", 1L, sampleMacKey)
        assertTrue(out.contains("session_id=abcrm-rf\n"))
        assertFalse(out.contains(";"))
        assertTrue("enabled=0" in out.lines())
        assertTrue("capture_active=0" in out.lines())
        assertTrue("session_mac_key=" in out.lines())
        assertFalse(out.contains(sampleMacKey))
    }

    @Test
    fun enforcesThreeAppUnpinLimitAcrossIncludeExcludeAndAllScopes() {
        val base = UnpinConfig(
            enabled = true,
            followCaptureApps = false,
            mode = UnpinPolicyMode.CA_BOUND,
            generation = 9,
        )

        // 1..3 apps in INCLUDE mode are allowed and serialized as enabled=1.
        val threeApps = CaptureApps(AppMode.INCLUDE, setOf("com.app.one", "com.app.two", "com.app.three"))
        assertEquals(UnpinScopeState.ACTIVE, base.scopeState(threeApps))
        assertTrue(base.isScopeAllowed(threeApps))
        assertTrue(base.isEffectivelyEnabled(threeApps))
        val threeRaw = base.serialize(threeApps, sampleSha, sampleSubHash, true, 1797676920L, "s3", 5L, sampleMacKey)
        assertTrue("enabled=1" in threeRaw.lines())
        assertTrue("capture_active=1" in threeRaw.lines())
        assertTrue("session_mac_key=$sampleMacKey" in threeRaw.lines())

        // 4 apps in INCLUDE mode exceed the limit and must NOT take effect.
        val fourApps = CaptureApps(AppMode.INCLUDE, setOf("com.app.one", "com.app.two", "com.app.three", "com.app.four"))
        assertEquals(UnpinScopeState.TOO_MANY, base.scopeState(fourApps))
        assertFalse(base.isScopeAllowed(fourApps))
        assertFalse(base.isEffectivelyEnabled(fourApps))
        val fourRaw = base.serialize(fourApps, sampleSha, sampleSubHash, true, 1797676920L, "s4", 5L, sampleMacKey)
        assertTrue("enabled=0" in fourRaw.lines())
        assertTrue("capture_active=0" in fourRaw.lines())
        assertTrue("session_mac_key=" in fourRaw.lines())
        assertFalse(fourRaw.contains(sampleMacKey))

        // ALL apps and EXCLUDE mode are likewise subject to the 3-app limit and must NOT take effect.
        assertEquals(UnpinScopeState.ALL_BLOCKED, base.scopeState(CaptureApps.All))
        assertFalse(base.isScopeAllowed(CaptureApps.All))
        assertFalse(base.isEffectivelyEnabled(CaptureApps.All))
        val allRaw = base.serialize(CaptureApps.All, sampleSha, sampleSubHash, true, 1797676920L, "sall", 5L, sampleMacKey)
        assertTrue("enabled=0" in allRaw.lines())
        assertFalse(allRaw.contains(sampleMacKey))

        val excludeApps = CaptureApps(AppMode.EXCLUDE, setOf("com.skip.app"))
        assertEquals(UnpinScopeState.EXCLUDE_BLOCKED, base.scopeState(excludeApps))
        assertFalse(base.isScopeAllowed(excludeApps))
        assertFalse(base.isEffectivelyEnabled(excludeApps))
        val excludeRaw = base.serialize(excludeApps, sampleSha, sampleSubHash, true, 1797676920L, "sexcl", 5L, sampleMacKey)
        assertTrue("enabled=0" in excludeRaw.lines())
        assertFalse(excludeRaw.contains(sampleMacKey))

        // Blocklisted packages are ignored when counting valid INCLUDE targets.
        val threePlusBlocked = CaptureApps(AppMode.INCLUDE, setOf("com.app.one", "com.app.two", "com.app.three", "com.miui.home"))
        assertEquals(UnpinScopeState.ACTIVE, base.scopeState(threePlusBlocked))
        assertEquals(listOf("com.app.one", "com.app.three", "com.app.two"), base.validTargetPackages(threePlusBlocked))

        // configMatchesDesired expects enabled=0 on disk when scope exceeds limit.
        val diskAllDisabled = UnpinStatus(
            configGeneration = 9L,
            configEnabled = false,
            configScope = AppMode.ALL,
            configPackages = emptySet(),
        )
        assertTrue(diskAllDisabled.configMatchesDesired(base, CaptureApps.All))
        assertFalse(diskAllDisabled.copy(configEnabled = true).configMatchesDesired(base, CaptureApps.All))
    }

    @Test
    fun packageAndRestartValidationBlocksInjectionAndProtectedPackages() {
        assertTrue(UnpinConfig.isValidPackage("dev.netlab"))
        assertTrue(UnpinConfig.isValidPackage("com.example_1.app_2"))
        assertFalse(UnpinConfig.isValidPackage("single"))
        assertFalse(UnpinConfig.isValidPackage("dev.netlab;id"))
        assertFalse(UnpinConfig.isValidPackage("dev.netlab\npackage=evil.app"))
        assertFalse(UnpinConfig.isValidPackage("1bad.pkg"))
        assertFalse(UnpinConfig.isValidPackage("a." + "b".repeat(130)))

        assertTrue(UnpinConfig.isAllowedRestartTarget("dev.netlab"))
        for (blocked in UnpinConfig.BLOCKLIST) {
            assertFalse("Blocklisted $blocked must not be restartable", UnpinConfig.isAllowedRestartTarget(blocked))
        }
    }

    @Test
    fun statusParserDetectsAllStatesBreakersAndStalePids() {
        val notInstalled = UnpinStatus.parse("BEGIN_META\nmodule_installed=0\nEND_META\nOK\n")
        assertEquals(UnpinModuleState.NOT_INSTALLED, notInstalled.state)
        assertFalse(notInstalled.unpinInstalled)

        val outdated = UnpinStatus.parse(
            """
            BEGIN_META
            module_installed=1
            module_disabled=0
            prop_version=1.0
            prop_versionCode=1
            has_zygisk_dir=0
            END_META
            OK
            """.trimIndent()
        )
        assertEquals(UnpinModuleState.OUTDATED, outdated.state)

        val zygiskMissing = UnpinStatus.parse(
            """
            BEGIN_META
            module_installed=1
            module_disabled=0
            prop_version=3.0.5
            prop_versionCode=305
            has_zygisk_dir=1
            zygisk_hint=0
            current_boot_id=boot-1
            END_META
            BEGIN_MODULE_STATE
            module_version_code=305
            boot_id=boot-1
            END_MODULE_STATE
            OK
            """.trimIndent()
        )
        assertEquals(UnpinModuleState.ZYGISK_MISSING, zygiskMissing.state)
        assertTrue(zygiskMissing.unpinInstalled)

        // V3 v3.0.4 (304) must be flagged as OUTDATED when expecting V3 v3.0.5 (305)
        val v304Outdated = UnpinStatus.parse(
            """
            BEGIN_META
            module_installed=1
            module_disabled=0
            prop_version=3.0.4
            prop_versionCode=304
            has_zygisk_dir=1
            zygisk_hint=1
            END_META
            OK
            """.trimIndent()
        )
        assertEquals(UnpinModuleState.OUTDATED, v304Outdated.state)

        val ready = UnpinStatus.parse(
            """
            BEGIN_META
            module_installed=1
            module_disabled=0
            prop_version=3.0.5
            prop_versionCode=305
            has_zygisk_dir=1
            zygisk_hint=1
            current_boot_id=boot-1
            END_META
            BEGIN_STATUS
            version=1
            module_version_code=305
            zygisk_alive=1
            boot_id=boot-1
            config_generation=7
            total_native_bypass=5
            total_flutter_bypass=2
            total_java_bypass=3
            total_ca_mismatch=1
            total_flutter_miss=0
            total_replay_delegate_ok=4
            total_replay_delegate_rejected=1
            total_bundle_lookup_miss=0
            total_java_provider_fallback=0
            proc=dev.netlab|1234|7|1|1|1|0|5|2|3|1|0|1797676800
            proc=com.old.app|4321|4|1|3|0|2005|0|0|0|0|0|1797676700
            proc=com.ipc.lost|5555|7|1|1|3|1001|0|0|0|0|0|1797676810
            proc=com.ipc.dead|6666|7|1|1|3|1001|0|0|0|0|0|1797676700
            END_STATUS
            BEGIN_BREAKER
            com.crash.app|2|1797676790|1|init_crash
            com.multi.app|0|1797676800|0|init_crash|7001:1797676800:init_crash,7002:1797676800:init_crash
            END_BREAKER
            BEGIN_CONFIG_META
            generation=7
            enabled=1
            scope=include
            package=dev.netlab
            package=com.old.app
            ca_sha256=$sampleSha
            END_CONFIG_META
            BEGIN_PIDS
            dev.netlab=1234
            com.old.app=4321
            com.ipc.lost=5555
            com.fresh.unhooked=9999
            END_PIDS
            OK
            """.trimIndent()
        )
        assertEquals(UnpinModuleState.READY, ready.state)
        assertTrue(ready.zygiskAlive)
        assertEquals(5L, ready.totalNativeBypass)
        assertEquals(2L, ready.totalFlutterBypass)
        assertEquals(3L, ready.totalJavaBypass)
        assertEquals(10L, ready.totalBypassHits)
        assertTrue(ready.javaDegraded)
        assertEquals(listOf("com.old.app"), ready.degradedJavaPackages)
        assertTrue(ready.ipcDegraded)
        assertEquals(listOf("com.ipc.lost"), ready.ipcDegradedPackages)
        assertEquals(
            emptyList<String>(),
            ready.ipcDegradedPackages(CaptureApps(AppMode.INCLUDE, setOf("dev.netlab")), enabled = true),
        )
        assertEquals(
            listOf("com.ipc.lost"),
            ready.ipcDegradedPackages(CaptureApps(AppMode.INCLUDE, setOf("com.ipc.lost")), enabled = true),
        )
        assertEquals(
            listOf("com.ipc.lost"),
            ready.ipcDegradedPackages(CaptureApps.All, enabled = true),
        )
        assertEquals(1, ready.trippedBreakers.size)
        assertEquals("com.crash.app", ready.trippedBreakers.single().pkg)
        assertEquals(
            listOf("com.fresh.unhooked", "com.old.app"),
            ready.staleRunningPackages(setOf("dev.netlab", "com.old.app", "com.fresh.unhooked"), 7L, true),
        )
        val classified = ready.classifyStalePackages(setOf("dev.netlab", "com.old.app", "com.fresh.unhooked"), 7L, true)
        assertEquals(listOf("com.fresh.unhooked"), classified[StaleReason.UNHOOKED])
        assertEquals(listOf("com.old.app"), classified[StaleReason.CONFIG_CHANGED])

        // On-disk config scope/package matching
        val matchingCfg = UnpinConfig(enabled = true, generation = 7)
        assertTrue(ready.configMatchesDesired(matchingCfg, CaptureApps(AppMode.INCLUDE, setOf("dev.netlab", "com.old.app"))))
        assertFalse(ready.configMatchesDesired(matchingCfg, CaptureApps(AppMode.INCLUDE, setOf("dev.netlab"))))
        assertFalse(ready.configMatchesDesired(matchingCfg.copy(enabled = false), CaptureApps(AppMode.INCLUDE, setOf("dev.netlab", "com.old.app"))))

        // Once all target apps are stopped (empty runningPids), dead IPC-disconnected procs must NOT linger.
        val afterForceStop = ready.copy(runningPids = emptyMap())
        assertEquals(emptyList<String>(), afterForceStop.ipcDegradedPackages)
        assertFalse(afterForceStop.ipcDegraded)
    }

    @Test
    fun pinningSearchTermsOpenTheDedicatedSettings() {
        for (q in listOf("ssl pinning", "证书固定", "绕过", "unpin", "zygisk", "magisk", "kernelsu")) {
            assertEquals(q, Feature.UNPIN, findFeatures(q).first())
            assertFalse(q, Feature.HTTPS in findFeatures(q))
        }
    }
}
