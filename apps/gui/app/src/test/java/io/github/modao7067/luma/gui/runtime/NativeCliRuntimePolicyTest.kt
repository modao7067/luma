package io.github.modao7067.luma.gui.runtime

import io.github.modao7067.luma.gui.i18n.LumaI18n
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Locale

class NativeCliRuntimePolicyTest {
    private lateinit var savedLocale: Locale
    private var savedLangProp: String? = null

    @Before fun setUp() {
        savedLocale = Locale.getDefault()
        savedLangProp = System.getProperty("luma.lang")
        System.clearProperty("luma.lang")
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
        LumaI18n.resetForTest()
    }

    @After fun tearDown() {
        Locale.setDefault(savedLocale)
        if (savedLangProp == null) System.clearProperty("luma.lang")
        else System.setProperty("luma.lang", savedLangProp!!)
        LumaI18n.resetForTest()
    }

    @Test fun newAcpPeersHaveAnIndependentStableTaskWithoutMovingExistingCliTasks() {
        assertEquals("cli-bridge-v135", NativeCliRuntimePolicy.revision)
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v38"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v55"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v56"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v57"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v58"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v59"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v60"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v61"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v62"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v63"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v64"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v65"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v66"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v68"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v69"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v70"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v71"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v72"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v73"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v74"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v75"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v76"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v77"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v78"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v79"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v80"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v81"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v82"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v83"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v84"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v85"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v86"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v87"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v88"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v89"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v90"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v91"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v92"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v93"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v94"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v95"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v96"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v97"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v98"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v99"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v100"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v101"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v102"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v103"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v104"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v105"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v106"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v107"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v108"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v109"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v110"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v112"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v113"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v114"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v115"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v116"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v117"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v118"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v120"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v121"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v122"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v123"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v124"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v125"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v126"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v127"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v128"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v129"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v130"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v131"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v132"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v133"}""")))
        assertTrue(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v134"}""")))
        assertFalse(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject("""{"carrierRevision":"cli-bridge-v135"}""")))
        assertFalse(NativeCliRuntimePolicy.hasCarrierUpdate(JSONObject()))
        assertTrue(NativeCliRuntimePolicy.isolatedAcpClis.contains("Grok Build"))
        NativeCliRuntimePolicy.isolatedAcpClis.forEach { assertEquals("luma-acp-cli-gui", NativeCliRuntimePolicy.task(it)) }
        listOf("pi", "DeepSeek Harness").forEach { assertEquals("luma-native-cli-gui", NativeCliRuntimePolicy.task(it)) }
        listOf("Kimi Code", "Claude Code").forEach { assertEquals("luma-native-cli-gui-v3", NativeCliRuntimePolicy.task(it)) }
        assertEquals("luma-antigravity-gui", NativeCliRuntimePolicy.task("Antigravity"))
    }
    @Test fun healthRequiresProtocolAndExactAdvertisedNameBeforeConnect() {
        NativeCliRuntimePolicy.isolatedAcpClis.forEach { cli ->
            NativeCliRuntimePolicy.acceptHealth(cli, JSONObject().put("protocol", 1).put("clis", org.json.JSONArray().put(cli)).put("carrierRevision", NativeCliRuntimePolicy.revision))
            listOf(JSONObject(), JSONObject("""{"protocol":1,"clis":["pi","Copilot","Qwen"]}"""),
                JSONObject().put("protocol", 2).put("clis", org.json.JSONArray().put(cli))).forEach { health ->
                assertThrows(IllegalStateException::class.java) { NativeCliRuntimePolicy.acceptHealth(cli, health) }
            }
        }
    }
    @Test fun onlyGrokRequiresTheUpdatedCarrierAndNeverSilentlyUsesAnOldRunningService() {
        fun health(cli: String) = JSONObject().put("protocol", 1).put("clis", org.json.JSONArray().put(cli))
        NativeCliRuntimePolicy.isolatedAcpClis.filter { it != "Grok Build" }.forEach {
            NativeCliRuntimePolicy.acceptHealth(it, health(it))
        }
        listOf("", "cli-bridge-v17", "cli-bridge-v18-staging", "18", "cli-bridge-v999999999999999999").forEach { old ->
            val failure = assertThrows(NativeCliRuntimePolicy.CarrierUpdateRequired::class.java) {
                NativeCliRuntimePolicy.acceptHealth("Grok Build", health("Grok Build").put("carrierRevision", old))
            }
            assertEquals("需更新CLI服务；当前任务结束后重启", failure.message)
        }
        assertThrows(NativeCliRuntimePolicy.CarrierUpdateRequired::class.java) {
            NativeCliRuntimePolicy.acceptHealth("Grok Build", health("pi"))
        }
        listOf("cli-bridge-v18", NativeCliRuntimePolicy.revision).forEach { compatible ->
            NativeCliRuntimePolicy.acceptHealth("Grok Build", health("Grok Build").put("carrierRevision", compatible))
        }
        assertEquals("luma-acp-cli-gui", NativeCliRuntimePolicy.task("Grok Build"))
    }

    @Test fun codeBuddyIsIndependentAndDoesNotChangeTheSharedGrokMaintenanceScope() {
        assertEquals("luma-codebuddy-gui-v1", NativeCliRuntimePolicy.task("CodeBuddy Code"))
        assertFalse(NativeCliRuntimePolicy.isolatedAcpClis.contains("CodeBuddy Code"))
        assertTrue(NativeCliRuntimePolicy.requiresHealthValidation("CodeBuddy Code"))
        NativeCliRuntimePolicy.acceptHealth("CodeBuddy Code", JSONObject("""{"protocol":1,"clis":["CodeBuddy Code"],"carrierRevision":"cli-bridge-v19"}"""))
        assertThrows(IllegalStateException::class.java) {
            NativeCliRuntimePolicy.acceptHealth("CodeBuddy Code", JSONObject("""{"protocol":1,"clis":["CodeBuddy"]}"""))
        }
        NativeCliRuntimePolicy.requireRestartConsent("CodeBuddy Code", true)
    }

    @Test fun maintenanceRequiresSeparateExplicitConsentAndDoesNotChangeNormalTaskIdentity() {
        assertThrows(IllegalArgumentException::class.java) { NativeCliRuntimePolicy.requireRestartConsent("Grok Build", false) }
        io.github.modao7067.luma.gui.session.CliCatalog.bridged.forEach { cli ->
            NativeCliRuntimePolicy.requireRestartConsent(cli, true)
            assertThrows(IllegalArgumentException::class.java) { NativeCliRuntimePolicy.requireRestartConsent(cli, false) }
        }
        listOf("Codex", "OpenCode", "ShellService", "unknown").forEach { cli ->
            assertThrows(IllegalArgumentException::class.java) { NativeCliRuntimePolicy.requireRestartConsent(cli, true) }
        }
        NativeCliRuntimePolicy.requireRestartConsent("Grok Build", true)
        assertTrue(NativeCliRuntimePolicy.restartWarning.contains("所有正在进行的任务"))
        assertTrue(NativeCliRuntimePolicy.restartWarning.contains("无法确认"))
        assertTrue(NativeCliRuntimePolicy.restartWarning.contains("记录和草稿保留"))
        assertEquals("luma-acp-cli-gui", NativeCliRuntimePolicy.task("Grok Build"))

        LumaI18n.overrideLanguage = "en"
        val enFailure = assertThrows(NativeCliRuntimePolicy.CarrierUpdateRequired::class.java) {
            NativeCliRuntimePolicy.acceptHealth(
                "Grok Build",
                JSONObject().put("protocol", 1).put("clis", org.json.JSONArray().put("Grok Build")).put("carrierRevision", "cli-bridge-v17"),
            )
        }
        assertEquals("CLI service update required; restart after the current task finishes", enFailure.message)
        assertTrue(NativeCliRuntimePolicy.restartWarning.contains("active tasks"))
        assertTrue(NativeCliRuntimePolicy.restartWarning.contains("Session history and drafts are preserved"))
    }

    @Test fun conditionalDestroyRequiresExplicitProtocolCapabilityOnRunningService() {
        val oldV120 = JSONObject("""{"protocol":1,"deliveryProtocol":2,"queueTakebackProtocol":1,"clis":["pi"],"carrierRevision":"cli-bridge-v120"}""")
        val oldV121 = JSONObject("""{"protocol":1,"deliveryProtocol":2,"queueTakebackProtocol":1,"clis":["pi"],"carrierRevision":"cli-bridge-v121"}""")
        assertFalse(NativeCliRuntimePolicy.supportsConditionalDestroy(oldV120))
        assertFalse(NativeCliRuntimePolicy.supportsConditionalDestroy(oldV121))
        assertThrows(NativeCliRuntimePolicy.CarrierUpdateRequired::class.java) {
            NativeCliRuntimePolicy.requireConditionalDestroy(oldV120)
        }
        assertThrows(NativeCliRuntimePolicy.CarrierUpdateRequired::class.java) {
            NativeCliRuntimePolicy.requireConditionalDestroy(oldV121)
        }
        assertThrows(IllegalStateException::class.java) {
            NativeCliRuntimePolicy.requireConditionalDestroy(JSONObject("""{"protocol":2,"conditionalDestroyProtocol":1}"""))
        }
        val current = JSONObject("""{"protocol":1,"deliveryProtocol":2,"queueTakebackProtocol":1,"conditionalDestroyProtocol":1,"clis":["pi"],"carrierRevision":"cli-bridge-v123"}""")
        assertTrue(NativeCliRuntimePolicy.supportsConditionalDestroy(current))
        NativeCliRuntimePolicy.requireConditionalDestroy(current)
    }

}
