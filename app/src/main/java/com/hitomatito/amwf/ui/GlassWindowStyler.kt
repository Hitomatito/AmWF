/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import com.hitomatito.amwf.R
import java.util.function.Consumer

/** Shared window styling for AmWF's translucent sheets and credential dialog. */
object GlassWindowStyler {
    private const val DIM_AMOUNT = 0.18f
    private const val BLUR_RADIUS_DP = 10
    private const val SHEET_SURFACE_ALPHA = 0x9E
    private const val DIALOG_SURFACE_ALPHA = 0xD9
    private const val STROKE_ALPHA = 0x24
    private const val SURFACE_LIFT = 0.05f
    private const val SHEEN_ALPHA = 0x0F
    private const val BOTTOM_SHEEN_ALPHA = 0x0A
    private const val CORNER_RADIUS_DP = 28f

    /** Applies edge-to-edge insets, the shared glass surface and system blur. */
    fun styleBottomSheet(
        context: Context,
        windowManager: WindowManager,
        dialog: BottomSheetDialog,
        content: View,
        imeAware: Boolean = false
    ): AutoCloseable {
        val window = dialog.window ?: return AutoCloseable { }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        if (imeAware) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val imeBottom = if (imeAware) {
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            } else {
                0
            }
            view.updatePadding(bottom = maxOf(bars.bottom, imeBottom))
            insets
        }
        window.setDimAmount(DIM_AMOUNT)
        window.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())

        dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            ?.background?.mutate()?.let { background ->
                val radius = CORNER_RADIUS_DP * context.resources.displayMetrics.density
                val surface = translucentSurface(context, SHEET_SURFACE_ALPHA)
                if (background is MaterialShapeDrawable) {
                    background.fillColor = ColorStateList.valueOf(surface)
                    background.strokeColor = ColorStateList.valueOf(
                        Color.argb(STROKE_ALPHA, 255, 255, 255)
                    )
                    background.strokeWidth = context.resources.displayMetrics.density
                    background.shapeAppearanceModel = ShapeAppearanceModel.builder()
                        .setTopLeftCornerSize(radius)
                        .setTopRightCornerSize(radius)
                        .setBottomLeftCornerSize(0f)
                        .setBottomRightCornerSize(0f)
                        .build()
                } else {
                    background.alpha = SHEET_SURFACE_ALPHA
                }
            }
        content.background = sheetSheen(context)
        return observeBlur(window, windowManager)
    }

    /** Glass background for the compact credential dialog; QR content stays opaque. */
    fun credentialDialogBackground(context: Context): Drawable {
        val shape = MaterialShapeDrawable()
        shape.fillColor = ColorStateList.valueOf(translucentSurface(context, DIALOG_SURFACE_ALPHA))
        shape.strokeColor = ColorStateList.valueOf(Color.argb(STROKE_ALPHA, 255, 255, 255))
        shape.strokeWidth = context.resources.displayMetrics.density
        val radius = CORNER_RADIUS_DP * context.resources.displayMetrics.density
        shape.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setAllCornerSizes(radius)
            .build()
        return shape
    }

    /** Adds blur to a centered dialog and returns a handle that must be closed on dismiss. */
    fun styleDialogWindow(window: Window, windowManager: WindowManager): AutoCloseable {
        window.setDimAmount(DIM_AMOUNT)
        return observeBlur(window, windowManager)
    }

    private fun observeBlur(window: Window, windowManager: WindowManager): AutoCloseable {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return AutoCloseable { }
        window.attributes = window.attributes.also {
            it.flags = it.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            it.blurBehindRadius = (BLUR_RADIUS_DP * window.contextDensity()).toInt()
        }
        val listener = Consumer<Boolean> { enabled ->
            window.attributes = window.attributes.also {
                it.flags = if (enabled) {
                    it.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                } else {
                    it.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
                }
            }
        }
        windowManager.addCrossWindowBlurEnabledListener(listener)
        return AutoCloseable {
            windowManager.removeCrossWindowBlurEnabledListener(listener)
        }
    }

    private fun Window.contextDensity(): Float =
        decorView.resources.displayMetrics.density

    private fun translucentSurface(context: Context, alpha: Int): Int =
        ColorUtils.setAlphaComponent(
            ColorUtils.blendARGB(
                ContextCompat.getColor(context, R.color.md_theme_surface),
                Color.WHITE,
                SURFACE_LIFT
            ),
            alpha
        )

    private fun sheetSheen(context: Context): GradientDrawable {
        val radius = CORNER_RADIUS_DP * context.resources.displayMetrics.density
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                Color.argb(SHEEN_ALPHA, 255, 255, 255),
                Color.TRANSPARENT,
                Color.argb(BOTTOM_SHEEN_ALPHA, 255, 255, 255)
            )
        ).apply {
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        }
    }
}
