package com.dshmobile.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/** DeepSeek 风格 UI 小组件工厂。颜色走资源（values-night 自动切深色）。 */
public final class Ui {

    public static final int PRIMARY = Color.parseColor("#4D6BFE");

    /** 对话框单行输入组件集合（供 SettingsActivity / FileManagerActivity 复用）。 */
    public static final class DialogInput {
        public final FrameLayout container;
        public final TextInputLayout layout;
        public final TextInputEditText editText;

        DialogInput(FrameLayout container, TextInputLayout layout, TextInputEditText editText) {
            this.container = container;
            this.layout = layout;
            this.editText = editText;
        }
    }

    private Ui() {
    }

    // 夜间模式适配：颜色从资源解析，values-night/colors.xml 在系统深色时自动覆盖
    public static int bg(Context c) {
        return c.getColor(R.color.ds_bg);
    }

    public static int bgSoft(Context c) {
        return c.getColor(R.color.ds_bg_soft);
    }

    public static int text(Context c) {
        return c.getColor(R.color.ds_text);
    }

    public static int textSecondary(Context c) {
        return c.getColor(R.color.ds_text_secondary);
    }

    public static int border(Context c) {
        return c.getColor(R.color.ds_border);
    }

    public static int m3Color(Context ctx, int attr, int fallback) {
        return MaterialColors.getColor(ctx, attr, fallback);
    }

    public static int selectableItemBackground(Context ctx) {
        TypedValue out = new TypedValue();
        ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true);
        return out.resourceId;
    }

    public static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    public static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    public static TextView title(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(text(ctx));
        tv.setTextSize(22);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    public static TextView hint(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(textSecondary(ctx));
        tv.setTextSize(13);
        return tv;
    }

    public static Button primaryButton(Context ctx, String text) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackgroundResource(R.drawable.btn_primary);
        b.setMinHeight(dp(ctx, 48));
        return b;
    }

    /** 白底圆角卡片容器。 */
    public static LinearLayout card(Context ctx) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.card_bg);
        int p = dp(ctx, 16);
        card.setPadding(p, p, p, p);
        return card;
    }

    /** 浅灰圆角块（日志区等）。 */
    public static GradientDrawable softBg(Context ctx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(bgSoft(ctx));
        g.setCornerRadius(dp(ctx, 12));
        return g;
    }

    public static MaterialToolbar toolbar(Context ctx, String title, int textColor, int bgColor) {
        MaterialToolbar toolbar = new MaterialToolbar(ctx);
        toolbar.setTitle(title);
        toolbar.setTitleTextColor(textColor);
        toolbar.setBackgroundColor(bgColor);
        return toolbar;
    }

    public static MaterialCardView filledCard(Context ctx, int bgColor, int radiusPx) {
        MaterialCardView card = new MaterialCardView(
                ctx, null, com.google.android.material.R.attr.materialCardViewFilledStyle);
        card.setRadius(radiusPx);
        card.setCardElevation(0f);
        card.setStrokeWidth(0);
        card.setCardBackgroundColor(bgColor);
        return card;
    }

    public static DialogInput dialogInput(Context ctx, String hint) {
        TextInputLayout til = new TextInputLayout(
                ctx, null, com.google.android.material.R.attr.textInputFilledStyle);
        til.setHint(hint);
        TextInputEditText et = new TextInputEditText(til.getContext());
        et.setSingleLine(true);
        til.addView(et, matchWrap());
        FrameLayout box = new FrameLayout(ctx);
        int h = dp(ctx, 24);
        box.setPadding(h, dp(ctx, 8), h, 0);
        box.addView(til, matchWrap());
        return new DialogInput(box, til, et);
    }

    /** 显式同步最近任务卡片的标题与图标（缓解 HyperOS 等系统覆盖更新后的多任务缓存残留）。 */
    @SuppressWarnings("deprecation")
    public static void applyTaskDescription(Activity activity) {
        String label = activity.getString(R.string.app_name);
        ActivityManager.TaskDescription td;
        if (Build.VERSION.SDK_INT >= 33) {
            td = new ActivityManager.TaskDescription.Builder()
                    .setLabel(label)
                    .setIcon(R.mipmap.ic_launcher)
                    .build();
        } else if (Build.VERSION.SDK_INT >= 28) {
            td = new ActivityManager.TaskDescription(label, R.mipmap.ic_launcher);
        } else {
            td = new ActivityManager.TaskDescription(label);
        }
        activity.setTaskDescription(td);
    }

    /** 适配 targetSdk 35/36 强制 Edge-to-Edge：为根视图补齐状态栏、导航栏与软键盘安全内边距。 */
    @SuppressWarnings("deprecation")
    public static void applySystemBarInsets(View root) {
        final int baseLeft = root.getPaddingLeft();
        final int baseTop = root.getPaddingTop();
        final int baseRight = root.getPaddingRight();
        final int baseBottom = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars()
                                | WindowInsets.Type.displayCutout()
                                | WindowInsets.Type.ime());
                l = bars.left;
                t = bars.top;
                r = bars.right;
                b = bars.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(baseLeft + l, baseTop + t, baseRight + r, baseBottom + b);
            return insets;
        });
        root.requestApplyInsets();
    }
}
