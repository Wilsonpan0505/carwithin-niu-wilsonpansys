package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Test

class CarLifeCanvasPlanTest {
    @Test
    fun nuiAutoPlanRequestsNativeSizeOnly() {
        val plan = carLifeCanvasPlan(
            CarLifeResolutionMode.AUTO,
            InstrumentModel.NIU_FXPRO,
            1440,
            3200,
        )
        assertEquals(listOf(800 to 336), plan.map { it.width to it.height })
    }

    @Test
    fun nuiAutoStartsAtNativeCanvas() {
        assertEquals(
            800 to 336,
            resolveCarLifeCanvas(CarLifeResolutionMode.AUTO, InstrumentModel.NIU_FXPRO, 1440, 3200),
        )
    }

    @Test
    fun wideCanvasesKeepInstrumentAspect() {
        assertEquals(960 to 400, resolveCarLifeCanvas(
            CarLifeResolutionMode.WIDE_960, InstrumentModel.NIU_FXPRO, 1440, 3200,
        ))
        assertEquals(1024 to 430, resolveCarLifeCanvas(
            CarLifeResolutionMode.WIDE_1024, InstrumentModel.NIU_FXPRO, 1440, 3200,
        ))
    }

    @Test
    fun pathShowsFallbackAndHostOverride() {
        val wide = CarLifeCanvasChoice(
            CarLifeResolutionMode.WIDE_960, 960, 400, "宽屏 960×400",
        )
        assertEquals(
            "小米 CarWith · 第 2/4 档 · 宽屏 960×400 → 800×336（缩放填充）",
            carLifeCanvasPath("小米 CarWith", wide, 960, 400, 800, 336, 1, 4),
        )
        assertEquals(
            "小米 CarWith · 第 2/4 档 · 宽屏 960×400 · 宿主覆盖 848×480 → 800×336（FIT）",
            carLifeCanvasPath("小米 CarWith", wide, 848, 480, 800, 336, 1, 4),
        )
    }
}
