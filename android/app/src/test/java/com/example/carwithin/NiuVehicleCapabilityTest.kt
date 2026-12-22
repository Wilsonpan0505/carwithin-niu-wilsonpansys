package com.example.carwithin

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NiuVehicleCapabilityTest {
    @Test
    fun skuMappingAcceptsColourAndTrimSuffixes() {
        assertEquals(InstrumentModel.NIU_FXPRO, NiuVehiclePolicy.modelForSku("FX 顶配版 电光蓝"))
        assertEquals(InstrumentModel.NIU_FXPRO, NiuVehiclePolicy.modelForSku("小牛 FX Pro 2025"))
        assertEquals(InstrumentModel.NIU_NX_PRO_2025, NiuVehiclePolicy.modelForSku("NX Pro 2025"))
        assertEquals(InstrumentModel.NIU_NX_PRO_2025, NiuVehiclePolicy.modelForSku("NX Pro 2025 5寸"))
        assertEquals(InstrumentModel.NIU_NXT_ULTRA_2025, NiuVehiclePolicy.modelForSku("NXT 大师版 2025"))
        assertNull(NiuVehiclePolicy.modelForSku("U MAX 动力版"))
    }

    @Test
    fun fxCloudFlagsArePhoneWifiEvenWithBluetoothTextPrompt() {
        val features = mapOf(
            "wifi_navigation" to true,
            "bluetooth_pic_navigation" to false,
            "bluetooth_navigation" to true,
            "p2p_navigation" to false,
            "sup_conf_network" to false,
            "dashboard_ble" to true,
        )
        val kind = NiuVehiclePolicy.classify(features)
        assertEquals(NiuProjectionKind.PHONE_WIFI, kind)
        val option = NiuVehicleOption(
            sn = "FDPBD6BAAB24000445AM",
            name = "交警蜀黍的最愛",
            sku = "FX 顶配版 电光蓝",
            panel = "800x480",
            features = features,
            model = InstrumentModel.NIU_FXPRO,
            kind = kind,
        )
        assertTrue(option.supported)
        assertEquals("FX 顶配版 电光蓝", option.displayName)
        assertEquals("交警蜀黍的最愛", option.nickname)
        assertNull(NiuVehiclePolicy.preflightMessage(option))
        assertTrue(NiuVehiclePolicy.panelMatches(InstrumentModel.NIU_FXPRO, "800x480"))
    }

    @Test
    fun qualityTiersKeepThreeExplicitSteps() {
        assertEquals(15, NiuQualityTier.LOW.fps)
        assertEquals(1_000_000, NiuQualityTier.LOW.bitrate)
        assertEquals(30, NiuQualityTier.BALANCED.fps)
        assertEquals(4_000_000, NiuQualityTier.BALANCED.bitrate)
        assertEquals(60, NiuQualityTier.HIGH.fps)
        assertEquals(6_000_000, NiuQualityTier.HIGH.bitrate)
        assertEquals(NiuQualityTier.HIGH, NiuQualityTier.fromStored(null, true))
        assertEquals(NiuQualityTier.LOW, NiuQualityTier.fromStored(null, false))
    }

    @Test
    fun bluetoothOnlyVehiclesAreBlocked() {
        val image = NiuVehiclePolicy.classify(mapOf(
            "wifi_navigation" to false,
            "bluetooth_pic_navigation" to true,
        ))
        assertEquals(NiuProjectionKind.BLUETOOTH_IMAGE, image)
        val option = NiuVehicleOption(
            sn = "TEST",
            name = "测试车",
            sku = "FX 风速 2026",
            panel = "345×255",
            features = mapOf("bluetooth_pic_navigation" to true),
            model = null,
            kind = image,
        )
        assertFalse(option.supported)
        assertTrue(NiuVehiclePolicy.preflightMessage(option)!!.contains("蓝牙图片"))
    }

    @Test
    fun phoneHotspotDoesNotRequireSupConfNetwork() {
        val features = mapOf("wifi_navigation" to true, "p2p_navigation" to false)
        val option = NiuVehicleOption(
            sn = "NXPRO",
            name = "我的 NX",
            sku = "NX Pro 2025 5寸",
            panel = "800x480",
            features = features,
            model = InstrumentModel.NIU_NX_PRO_2025,
            kind = NiuVehiclePolicy.classify(features),
        )
        assertTrue(option.supported)
        assertNull(NiuVehiclePolicy.preflightMessage(option))
    }

    @Test
    fun wifiFlagWinsEvenWhenTheModelNameIsUnrecognized() {
        val features = mapOf("wifi_navigation" to true, "p2p_navigation" to false)
        val option = NiuVehicleOption(
            sn = "UNKNOWN",
            name = "未知车型",
            sku = "某个自定义名称",
            panel = "800x480",
            features = features,
            model = null,
            kind = NiuVehiclePolicy.classify(features),
        )
        assertTrue(option.supported)
        assertTrue(option.statusLabel.contains("FX Pro 800×336"))
    }

    @Test
    fun p2pTakesPriorityAndIsNeverFlownAsFxPro() {
        // 规则1/2：p2p=true 一律判为 P2P，绝不当 FX Pro 手机热点流程。
        val p2pOnly = mapOf("wifi_navigation" to true, "p2p_navigation" to true)
        assertEquals(NiuProjectionKind.WIFI_DIRECT, NiuVehiclePolicy.classify(p2pOnly))
        // 未知 P2P 车型（model 不是 U3）：判 P2P，不可用，不会被误当成 FX Pro。
        val unknown = NiuVehicleOption(
            sn = "P2P", name = "任意名称", sku = "任意车型", panel = "800x480",
            features = p2pOnly, model = InstrumentModel.NIU_FXPRO,
            kind = NiuVehiclePolicy.classify(p2pOnly),
        )
        assertFalse(unknown.supported)
        assertTrue(NiuVehiclePolicy.preflightMessage(unknown)!!.contains("P2P"))
        // U3 Pro 是 P2P（手机连仪表热点）：走内置车机热点流程，算可用。
        val u3 = NiuVehicleOption(
            sn = "U3", name = "我的 U3", sku = "U3 Pro 2026", panel = "480x192",
            features = p2pOnly, model = InstrumentModel.NIU_U3_PRO_2026,
            kind = NiuVehiclePolicy.classify(p2pOnly),
        )
        assertTrue(u3.supported)
        assertTrue(u3.statusLabel.contains("P2P"))
        assertNull(NiuVehiclePolicy.preflightMessage(u3))
        // 规则3：wifi=true 且 p2p=false（即使带蓝牙图片提示）仍是 FX Pro 手机热点。
        val fx = mapOf("wifi_navigation" to true, "p2p_navigation" to false, "bluetooth_pic_navigation" to true)
        assertEquals(NiuProjectionKind.PHONE_WIFI, NiuVehiclePolicy.classify(fx))
    }

    @Test
    fun wifiFalseWithP2POrBluetoothPicIsBlocked() {
        for (flags in listOf(
            mapOf("wifi_navigation" to false, "p2p_navigation" to true),
            mapOf("wifi_navigation" to false, "bluetooth_pic_navigation" to true),
        )) {
            val option = NiuVehicleOption(
                sn = "BLOCK",
                name = "任意名称",
                sku = "任意车型",
                panel = null,
                features = flags,
                model = null,
                kind = NiuVehiclePolicy.classify(flags),
            )
            assertFalse(option.supported)
            assertTrue(NiuVehiclePolicy.preflightMessage(option)!!.contains("不可用于此软件"))
        }
    }

    @Test
    fun parserHandlesFeaturesAndFeatureDictionary() {
        val features = NiuCloudClient.parseProjectionFeatures(JSONObject("""
            {
              "data": {
                "features": [
                  {"featureName": "wifi_navigation", "isSupport": true},
                  {"featureName": "bluetooth_pic_navigation", "isSupport": 0},
                  {"featureName": "dashboard_ble", "isSupport": "1"}
                ],
                "featureDic": {
                  "17": {"isSupport": "1"},
                  "18": {"isSupport": "0"},
                  "52": {"isSupport": "0"},
                  "54": {"isSupport": "1"}
                }
              }
            }
        """))
        assertEquals(true, features["wifi_navigation"])
        assertEquals(false, features["bluetooth_pic_navigation"])
        assertEquals(false, features["sup_conf_network"])
        assertEquals(true, features["p2p_navigation"])
        assertEquals(true, features["dashboard_ble"])
    }
}
