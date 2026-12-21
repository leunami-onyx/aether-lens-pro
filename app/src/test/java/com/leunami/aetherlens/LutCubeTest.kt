package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class LutCubeTest {

    @Test
    fun parsesCubeAndSamplesIdentity() {
        val sb = StringBuilder()
        sb.appendLine("TITLE \"identity\"")
        sb.appendLine("LUT_3D_SIZE 2")
        for (b in 0..1) for (g in 0..1) for (r in 0..1) {
            sb.appendLine("$r $g $b")
        }
        val lut = LutCube.parse(
            ByteArrayInputStream(sb.toString().toByteArray())
        )
        assertEquals(2, lut.size)
        val mid = LutCube.sample(lut, 0.25f, 0.5f, 0.75f)
        assertEquals(0.25f, mid[0], 0.001f)
        assertEquals(0.5f, mid[1], 0.001f)
        assertEquals(0.75f, mid[2], 0.001f)
    }

    @Test
    fun everyPresetHasBundledLutAsset() {
        val names = LogPreset.values().map {
            LutCube.assetName(it)
        }
        assertEquals(11, names.size)
        assertEquals(11, names.toSet().size)
        assertTrue(names.all { it.endsWith(".cube") })
    }
}
