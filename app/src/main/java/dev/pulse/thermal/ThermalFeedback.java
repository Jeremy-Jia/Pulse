package dev.pulse.thermal;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import dev.pulse.monitor.R;

/** A short confirmation on the current screen, independent of the ongoing thermal notification. */
final class ThermalFeedback {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable HIDE = ThermalFeedback::hide;
    private static WindowManager windows;
    private static View banner;

    static void show(Context context, String text) {
        MAIN.removeCallbacks(HIDE);
        hide();
        Display display = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null && Settings.canDrawOverlays(context)) {
            int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            Context displayContext = context.createDisplayContext(display);
            Context windowContext = Build.VERSION.SDK_INT >= 30 ?
                displayContext.createWindowContext(type, null) : displayContext;
            WindowManager manager = windowContext.getSystemService(WindowManager.class);
            LinearLayout view = makeBanner(windowContext, text);
            WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
            layout.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            layout.y = dp(windowContext, 76);
            // Keep the confirmation within Android's default opacity limit for touch-through overlays.
            layout.alpha = 0.8f;
            layout.setTitle("PulseThermalFeedback");
            try {
                manager.addView(view, layout);
                windows = manager;
                banner = view;
                MAIN.postDelayed(HIDE, 2000);
                return;
            } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException unavailable) {
                // The permission or display can change before the window is added.
            }
        }
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
    }

    private static LinearLayout makeBanner(Context context, String text) {
        boolean dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
        LinearLayout view = new LinearLayout(context);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(dark ? 0xFF404043 : 0xFFFAFAFC);
        shape.setCornerRadius(dp(context, 18));
        view.setBackground(shape);

        ImageView icon = new ImageView(context);
        icon.setImageResource(R.drawable.ic_pulse);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.addView(icon, new LinearLayout.LayoutParams(dp(context, 24), dp(context, 24)));

        TextView label = new TextView(context);
        label.setText(text);
        label.setTextColor(dark ? 0xFFFFFFFF : 0xFF17171B);
        label.setTextSize(14);
        label.setMaxLines(2);
        label.setMaxWidth(dp(context, 224));
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams labelLayout = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLayout.setMarginStart(dp(context, 10));
        view.addView(label, labelLayout);
        return view;
    }

    private static void hide() {
        if (banner != null) {
            try {
                windows.removeViewImmediate(banner);
            } catch (IllegalArgumentException alreadyDetached) {
                // A display or permission change can detach the window first.
            }
            banner = null;
            windows = null;
        }
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
