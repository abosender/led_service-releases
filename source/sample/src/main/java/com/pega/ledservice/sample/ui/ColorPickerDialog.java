package com.pega.ledservice.sample.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import com.pega.ledservice.sample.R;

import java.util.Locale;

/**
 * Hue-wheel colour picker for a single LED.
 *
 * The wheel is the HSV {@link ColorWheelView} (value fixed at 1), so it returns
 * vivid colours; overall dimming stays on the device brightness. Plain widgets
 * only — no Material dialog, no colour-picker dependency.
 */
public final class ColorPickerDialog {

    public interface OnColorPicked {
        void onColor(int color);
    }

    private ColorPickerDialog() {
    }

    /**
     * Shows the picker seeded with {@code initialColor}.
     *
     * @return the dialog, so the caller can watch {@code setOnDismissListener}
     */
    public static Dialog show(Context context, int initialColor, OnColorPicked listener) {
        Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        View view = LayoutInflater.from(context).inflate(R.layout.dialog_color_picker, null);
        ColorWheelView wheel = view.findViewById(R.id.colorWheel);
        View previewSwatch = view.findViewById(R.id.previewSwatch);

        wheel.setColor(initialColor);
        previewSwatch.setBackgroundTintList(ColorStateList.valueOf(wheel.getColor()));
        // Keep the preview in sync while dragging; the wheel owns the gesture.
        wheel.setOnColorChangedListener(color ->
                previewSwatch.setBackgroundTintList(ColorStateList.valueOf(color)));

        view.findViewById(R.id.cancelButton).setOnClickListener(v -> dialog.dismiss());
        view.findViewById(R.id.applyButton).setOnClickListener(v -> {
            listener.onColor(wheel.getColor());
            dialog.dismiss();
        });

        dialog.setContentView(view);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(dp(context, 420), dp(context, 460));
            window.setGravity(Gravity.CENTER);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.dimAmount = 0.6f;
            window.setAttributes(attrs);
        }

        dialog.show();
        return dialog;
    }

    /** Debug/log helper: the same {@code #RRGGBB} the AIDL writes carry. */
    static String formatHex(int color) {
        return String.format(Locale.US, "#%06X", 0xFFFFFF & color);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
