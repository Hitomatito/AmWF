/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PixieDustStageTest {

    @Test
    fun `las etapas normales se aplican mientras el ataque esta activo`() {
        assertTrue(
            shouldApplyStageUpdate(
                isAttacking = true,
                cleanupInProgress = false,
                newStage = PixieDustStage.CAPTURING_M3
            )
        )
        assertTrue(
            shouldApplyStageUpdate(
                isAttacking = true,
                cleanupInProgress = true,
                newStage = PixieDustStage.ANALYZING
            )
        )
    }

    @Test
    fun `la consola reconoce solo adiciones contiguas para render incremental`() {
        val first = String(charArrayOf('a'))
        val second = String(charArrayOf('b'))
        val previous = listOf(first)
        val appended = listOf(first, second)
        val reset = listOf(String(charArrayOf('a')), second)

        assertTrue(canAppendConsoleLine(previous, appended))
        assertFalse(canAppendConsoleLine(previous, reset))
        assertFalse(canAppendConsoleLine(previous, listOf(first, second, "c")))
    }

    @Test
    fun `la consola reconoce el desplazamiento del anillo al llegar a 500 lineas`() {
        val previous = (0 until 500).map { String(charArrayOf(('a'.code + it % 26).toChar())) + it }
        val shifted = previous.drop(1) + "last"
        val reset = (0 until 500).map { "line-$it" }

        assertTrue(canTrimAndAppendConsoleLine(previous, shifted))
        assertFalse(canTrimAndAppendConsoleLine(previous, reset))
    }

    @Test
    fun `no se aplican etapas cuando el ataque ya no esta activo`() {
        assertFalse(
            shouldApplyStageUpdate(
                isAttacking = false,
                cleanupInProgress = false,
                newStage = PixieDustStage.ANALYZING
            )
        )
        assertFalse(
            shouldApplyStageUpdate(
                isAttacking = false,
                cleanupInProgress = true,
                newStage = PixieDustStage.RESTORING
            )
        )
    }

    @Test
    fun `RESTORING se ignora durante la cancelacion`() {
        assertFalse(
            shouldApplyStageUpdate(
                isAttacking = true,
                cleanupInProgress = true,
                newStage = PixieDustStage.RESTORING
            )
        )
    }

    @Test
    fun `RESTORING se aplica cuando no hay cancelacion en curso`() {
        assertTrue(
            shouldApplyStageUpdate(
                isAttacking = true,
                cleanupInProgress = false,
                newStage = PixieDustStage.RESTORING
            )
        )
    }

    @Test
    fun `la fase capturada antes de detener manda sobre RESTORING`() {
        assertEquals(
            PixieDustStage.CAPTURING_M3,
            stageForCancelledSession(
                stageBeforeStop = PixieDustStage.CAPTURING_M3,
                currentStage = PixieDustStage.RESTORING
            )
        )
    }

    @Test
    fun `sin fase previa se conserva la etapa actual`() {
        assertEquals(
            PixieDustStage.RESTORING,
            stageForCancelledSession(
                stageBeforeStop = null,
                currentStage = PixieDustStage.RESTORING
            )
        )
        assertEquals(
            PixieDustStage.ANALYZING,
            stageForCancelledSession(
                stageBeforeStop = null,
                currentStage = PixieDustStage.ANALYZING
            )
        )
    }

    @Test
    fun `sin ninguna referencia se cae a RESTORING`() {
        assertEquals(
            PixieDustStage.RESTORING,
            stageForCancelledSession(stageBeforeStop = null, currentStage = null)
        )
    }
}
