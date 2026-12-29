package com.anima.npu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each model's own LoRA set on Create, and when a drawing with LoRAs is refused. */
class LoraPerModelTest {
    @Test fun eachModelKeepsItsOwnSet() {
        val s = CreateState()
        s.loras("anima").add(LoraUse("a.safetensors", 1f))
        s.loras("klein").add(LoraUse("k.safetensors", 0.5f))
        assertEquals(listOf("a.safetensors"), s.loras("anima").map { it.name })
        assertEquals(listOf("k.safetensors"), s.loras("klein").map { it.name })
        s.model = "klein"
        assertEquals(listOf("k.safetensors"), s.loras().map { it.name })
        assertTrue(s.loras("wan").isEmpty())
    }

    @Test fun aJobCarriesTheSetOnlyForModelsThatTakeLoras() {
        val s = CreateState()
        s.loras("qwen").add(LoraUse("q.safetensors", 1f))
        assertEquals(1, s.jobLoras("qwen").size)
        s.loras("ling").add(LoraUse("x.safetensors", 1f))
        assertTrue(s.jobLoras("ling").isEmpty())
    }

    @Test fun drawingRefusesWhatItCannotDrawYet() {
        assertNull(Loras.refusal("anima", onGpu = true))
        // Anima on the AI chip: fine when its download has LoRA slots, else it says to update or switch
        assertEquals("このAnimaはAIチップ版LoRAに対応していません。モデル管理でAnimaを更新するかグラフィックスチップに切り替えてください",
            Loras.refusal("anima", onGpu = false))
        assertNull(Loras.refusal("anima", onGpu = false, npuSlots = true))
        assertEquals("LoRAを使うには FLUX.2 klein 4B をグラフィックスチップ版に切り替えてください（モデル管理）", Loras.refusal("klein", onGpu = false))
        assertEquals("Toy のLoRAにはまだ対応していません", Loras.refusal(ModelSpec("toy", 128, emptyList(), "Toy"), onGpu = true))
        for (m in listOf("klein", "krea", "qwen", "fibo", "moss", "wan", "ideogram")) assertNull(m, Loras.refusal(m, onGpu = true))
        assertEquals("ling はLoRAに対応していません", Loras.refusal("ling", onGpu = true))
    }

    @Test fun aModelWithoutAGraphicsChipBuildIsNotSentThere() {
        // a model with only AI-chip downloads: without LoRA slots there is no graphics chip to switch to
        val aiOnly = ModelSpec("toy", 128, emptyList(), "Toy", checked = true, gpuBuild = false)
        assertEquals("この Toy はLoRAに対応していません", Loras.refusal(aiOnly, onGpu = false))
    }

    // Ideogram draws on the graphics chip too, with the same LoRAs as on the AI chip
    @Test fun ideogramTakesLorasOnEitherChip() {
        assertNull(Loras.refusal("ideogram", onGpu = true))
        assertEquals("LoRAを使うには Ideogram 4.6 をグラフィックスチップ版に切り替えてください（モデル管理）", Loras.refusal("ideogram", onGpu = false))
        assertNull(Loras.refusal("ideogram", onGpu = false, npuSlots = true))
    }

    // MOSS Base draws on the graphics chip too, with MOSS's LoRAs, as MOSS does
    @Test fun mossBaseTakesLorasOnTheGraphicsChip() {
        assertNull(Loras.refusal("moss-base", onGpu = true))
        assertEquals("LoRAを使うには MOSS Base をグラフィックスチップ版に切り替えてください（モデル管理）", Loras.refusal("moss-base", onGpu = false))
        assertNull(Loras.refusal("moss-base", onGpu = false, npuSlots = true))
    }
}
