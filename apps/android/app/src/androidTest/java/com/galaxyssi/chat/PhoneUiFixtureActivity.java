package com.galaxyssi.chat;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Runs separately from instrumentation without relying on the target APK's Kotlin runtime. */
public class PhoneUiFixtureActivity extends Activity {
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        TextView status = new TextView(this);
        status.setText("Fixture idle");
        status.setTextSize(20f);
        if (getIntent().getBooleanExtra("pinch_surface", false)) {
            android.widget.FrameLayout canvas = new android.widget.FrameLayout(this);
            canvas.addView(status, new android.widget.FrameLayout.LayoutParams(-2, -2));
            android.view.ScaleGestureDetector detector = new android.view.ScaleGestureDetector(this,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    private float factor;
                    private int gestures;
                    @Override public boolean onScaleBegin(android.view.ScaleGestureDetector detector) {
                        factor = 1f;
                        return true;
                    }
                    @Override public boolean onScale(android.view.ScaleGestureDetector detector) {
                        factor *= detector.getScaleFactor();
                        return true;
                    }
                    @Override public void onScaleEnd(android.view.ScaleGestureDetector detector) {
                        String effect = factor > 1.1f ? "in" : factor < 0.9f ? "out" : "unchanged";
                        status.setText("Zoom " + effect + " " + (++gestures));
                    }
                });
            // This surface handles real touch events but exposes no clickable or scrollable control.
            canvas.setOnTouchListener((v, event) -> {
                detector.onTouchEvent(event);
                return true;
            });
            setContentView(canvas);
            return;
        }
        if (getIntent().getBooleanExtra("visual_button", false)) {
            showVisualButton(status);
            return;
        }
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(20, 20, 20, 20);
        content.addView(status);
        Button button = new Button(this);
        button.setText("Fixture click");
        button.setOnClickListener(view -> status.setText("Fixture clicked"));
        button.setOnLongClickListener(view -> { status.setText("Fixture long clicked"); return true; });
        boolean opaque = getIntent().getBooleanExtra("opaque_page", false);
        if (!opaque) content.addView(button);
        EditText input = new EditText(this);
        input.setHint("Fixture input");
        input.setContentDescription("Fixture input");
        if (!opaque) content.addView(input);
        EditText password = new EditText(this);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setContentDescription("Fixture private field");
        password.setText("test-secret-never-export");
        if (!getIntent().getBooleanExtra("page_capture", false)) content.addView(password);
        for (int index = 1; index <= 80; index++) {
            TextView row = new TextView(this);
            row.setText("Fixture row " + index);
            row.setTextSize(18f);
            row.setPadding(0, 16, 0, 16);
            content.addView(row);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        if (opaque) scroll.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setContentView(scroll);
    }

    // Canvas-only label. Android reports a clickable View with neither text nor contentDescription.
    private void showVisualButton(TextView status) {
        android.widget.FrameLayout page = new android.widget.FrameLayout(this);
        page.setBackgroundColor(0xfff3f6fc);
        int h = Math.round(46 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout surface = page;
        boolean layered = getIntent().getBooleanExtra("layered", false);
        if (layered) {
            TextView misses = new TextView(this);
            misses.setText("Background count 0");
            android.view.View.OnClickListener miss = new android.view.View.OnClickListener() {
                int count;
                @Override public void onClick(android.view.View view) {
                    misses.setText("Background count " + (++count));
                }
            };
            android.widget.FrameLayout rear = new android.widget.FrameLayout(this);
            rear.setContentDescription("Panel");
            rear.setOnClickListener(miss);
            page.addView(rear);
            android.view.View card = new android.view.View(this);
            card.setContentDescription("Card");
            card.setOnClickListener(miss);
            rear.addView(card, new android.widget.FrameLayout.LayoutParams(4 * h, 3 * h,
                android.view.Gravity.BOTTOM | android.view.Gravity.END));
            page.addView(misses, new android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER));
            TextView ticker = new TextView(this);
            page.addView(ticker, new android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER_VERTICAL));
            ticker.post(new Runnable() {
                int ticks;
                @Override public void run() {
                    if (!ticker.isAttachedToWindow()) return;
                    ticker.setText("Tick " + (++ticks));
                    ticker.postDelayed(this, 130);
                }
            });
            surface = new android.widget.FrameLayout(this);
            surface.setBackgroundColor(0xffffffff);
            surface.setContentDescription("Toolbar");
            surface.setOnClickListener(miss);
            page.addView(surface, new android.widget.FrameLayout.LayoutParams(-1, 2 * h + 12, android.view.Gravity.BOTTOM));
        }
        page.addView(status, new android.widget.FrameLayout.LayoutParams(-2, -2));
        android.view.View target = new android.view.View(this) {
            final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            final String[] labels = {"开始导航", "查看详情", "打开示例", "完成测试"};
            int count;
            @Override public boolean performClick() {
                super.performClick();
                status.setText("Fixture count " + (++count));
                invalidate();
                return true;
            }
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                paint.setColor(count % 2 == 0 ? 0xff3378ff : 0xff11715e);
                float h = getHeight();
                canvas.drawRoundRect(0, 0, getWidth(), h, h / 2, h / 2, paint);
                paint.setColor(android.graphics.Color.WHITE);
                paint.setTextAlign(android.graphics.Paint.Align.CENTER);
                paint.setTextSize(h * 0.37f);
                canvas.drawText(labels[count % labels.length], getWidth() / 2f,
                    (h - paint.ascent() - paint.descent()) / 2, paint);
            }
        };
        target.setClickable(true);
        target.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        if (layered) target.setId(android.R.id.button1);
        android.widget.FrameLayout.LayoutParams params = new android.widget.FrameLayout.LayoutParams(
            3 * h, h, android.view.Gravity.BOTTOM | android.view.Gravity.END);
        params.setMargins(0, 0, h / 3, h);
        surface.addView(target, params);
        setContentView(page);
    }
}
