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
        assertEquals(LoopModel.M76, EngineConfig.DEFAULT.loopModel)
        assertEquals(true, EngineConfig.Preset.LOOP_MATQUANT_25M.config!!.useLoopModel)
        assertEquals(LoopModel.M25, EngineConfig.Preset.LOOP_MATQUANT_25M.config!!.loopModel)
        assertEquals(emptySet<ZenzModel>(), EngineConfig.DEFAULT.models)
        assertEquals(emptySet<ZenzModel>(), EngineConfig.Preset.LOOP_MATQUANT_25M.config!!.models)
        assertEquals(EngineConfig.ZENZ_DEFAULT, EngineConfig.Preset.XSMALL_SMALL.config)
    }

    @Test fun liteDoesNotLoadXsmall() {
        assertEquals(setOf(ZenzModel.SMALL), EngineConfig.Preset.DICT_SMALL_LITE.config!!.models)
    }
}
