package dev.jpkeyboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class EngineConfigTest {
    // 設定画面は Preset から先に読み込む。その順でも組み合わせが null にならないこと
    @Test fun presetsAreInitialized() {
        for (p in EngineConfig.Preset.entries) {
            if (p != EngineConfig.Preset.CUSTOM) assertNotNull(p.name, p.config)
        }
        assertEquals(EngineConfig.DEFAULT, EngineConfig.Preset.LOOP_MATQUANT.config)
        assertEquals(true, EngineConfig.DEFAULT.useLoopModel)
        assertEquals(LoopModel.M25_V5, EngineConfig.DEFAULT.loopModel)
        assertEquals(true, EngineConfig.DEFAULT.loopModel.supportsRightContext)
        assertEquals(true, EngineConfig.DEFAULT.loopModel.omitEmptyLctx)
        assertEquals(true, EngineConfig.DEFAULT.loopModel.standalone)
        assertEquals(true, EngineConfig.Preset.LOOP_MATQUANT_76M.config!!.useLoopModel)
        assertEquals(LoopModel.M76_V32, EngineConfig.Preset.LOOP_MATQUANT_76M.config!!.loopModel)
        assertEquals(false, EngineConfig.Preset.LOOP_MATQUANT_76M.config!!.loopModel.supportsRightContext)
        assertEquals(false, EngineConfig.Preset.LOOP_MATQUANT_76M.config!!.loopModel.omitEmptyLctx)
        assertEquals(false, EngineConfig.Preset.LOOP_MATQUANT_76M.config!!.loopModel.standalone)
        assertEquals(emptySet<ZenzModel>(), EngineConfig.DEFAULT.models)
        assertEquals(emptySet<ZenzModel>(), EngineConfig.Preset.LOOP_MATQUANT_76M.config!!.models)
        assertEquals(EngineConfig.ZENZ_DEFAULT, EngineConfig.Preset.XSMALL_SMALL.config)
    }

    @Test fun liteDoesNotLoadXsmall() {
        assertEquals(setOf(ZenzModel.SMALL), EngineConfig.Preset.DICT_SMALL_LITE.config!!.models)
    }
}
