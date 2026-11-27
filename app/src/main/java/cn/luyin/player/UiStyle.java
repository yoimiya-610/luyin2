package cn.luyin.player;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.Button;

final class UiStyle {
    static final int BG = 0xfff3f6f2;
    static final int INK = 0xff152e28;
    static final int MUTED = 0xff51675e;
    static final int TEAL = 0xff20634f;
    static final int LINE = 0xffdce6df;
    static final int SOFT = 0xffeaf1ec;
    static final int SELECTED = 0xffd9eee1;
    static final int FOREST = 0xff163e34;
    static final int MINT = 0xffb9eed1;

    private UiStyle() {}

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable shape(Context context, int color, int radius, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radius));
        if (border != Color.TRANSPARENT) shape.setStroke(dp(context, 1), border);
        return shape;
    }

    static GradientDrawable darkCard(Context context) {
        GradientDrawable shape = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff225447, FOREST});
        shape.setCornerRadius(dp(context, 24));
        return shape;
    }

    static RippleDrawable ripple(Context context, int fill, int radius, int border) {
        return new RippleDrawable(ColorStateList.valueOf(0x2920634f),
                shape(context, fill, radius, border), shape(context, Color.WHITE, radius, Color.TRANSPARENT));
    }

    static Button button(Context context, String label, Runnable action, boolean primary) {
        Button button = new Button(context);
        button.setText(label);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(context, 48));
        button.setMinimumHeight(dp(context, 48));
        button.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        button.setGravity(Gravity.CENTER);
        button.setSingleLine(true);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setIncludeFontPadding(false);
        button.setStateListAnimator(null);
        button.setElevation(0);
        button.setOnClickListener(view -> action.run());
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{0xff7c8b82, primary ? Color.WHITE : TEAL}));
        int radius = primary ? 15 : 13;
        GradientDrawable background = shape(context, primary ? TEAL : SOFT, radius, Color.TRANSPARENT);
        background.setColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{0xffe8eeea, primary ? TEAL : SOFT}));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x30ffffff : 0x2920634f), background, null));
        return button;
    }
}
