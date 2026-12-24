package dev.ide.applog;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Debug-only crash recovery screen injected into the isolated {@code :ide_crash} process.
 * Built purely programmatically (zero XML layout resources) so it works inside any user debug app without
 * touching {@code R} or {@code aapt2} resources. Never included in release or minified builds.
 *
 * <p>Offers three actions:
 * <ul>
 *   <li><b>Open in Code Assist</b> — wakes the IDE (even if previously killed) directly onto the Crashes tab.</li>
 *   <li><b>Copy Trace</b> — copies the crash summary and stack trace to the clipboard.</li>
 *   <li><b>Restart App</b> — relaunches the app's main launcher activity.</li>
 * </ul>
 */
public final class IdeCrashActivity extends Activity {

    static final String EXTRA_EXCEPTION_CLASS = "dev.ide.applog.extra.EXCEPTION_CLASS";
    static final String EXTRA_MESSAGE = "dev.ide.applog.extra.MESSAGE";
    static final String EXTRA_STACK_TRACE = "dev.ide.applog.extra.STACK_TRACE";
    static final String EXTRA_IS_LAUNCH = "dev.ide.applog.extra.IS_LAUNCH";
    static final String EXTRA_TOP_LOCATION = "dev.ide.applog.extra.TOP_LOCATION";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            Intent in = getIntent();
            final String pkg = safe(in != null ? in.getStringExtra(IdeLogBridge.EXTRA_PACKAGE_NAME) : null, getPackageName());
            final String crashJson = safe(in != null ? in.getStringExtra(IdeLogBridge.EXTRA_CRASH_JSON) : null, "");
            final String excClass = safe(in != null ? in.getStringExtra(EXTRA_EXCEPTION_CLASS) : null, "Unhandled Exception");
            final String message = safe(in != null ? in.getStringExtra(EXTRA_MESSAGE) : null, "");
            final String trace = safe(in != null ? in.getStringExtra(EXTRA_STACK_TRACE) : null, "");
            final String topLoc = safe(in != null ? in.getStringExtra(EXTRA_TOP_LOCATION) : null, "");
            final boolean isLaunch = in != null && in.getBooleanExtra(EXTRA_IS_LAUNCH, false);

            int pad = dp(16);
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Color.parseColor("#0F1115"));
            root.setPadding(pad, dp(28), pad, pad);

            // Kind badge
            TextView badge = new TextView(this);
            badge.setText(isLaunch ? "LAUNCH CRASH" : "APP CRASHED");
            badge.setTextColor(Color.parseColor("#FF6B6B"));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding(dp(10), dp(4), dp(10), dp(4));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#33FF5252"));
            badgeBg.setCornerRadius(dp(99));
            badge.setBackgroundDrawable(badgeBg);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            badgeLp.bottomMargin = dp(10);
            root.addView(badge, badgeLp);

            // Title
            TextView title = new TextView(this);
            int lastDot = excClass.lastIndexOf('.');
            title.setText(lastDot >= 0 && lastDot + 1 < excClass.length() ? excClass.substring(lastDot + 1) : excClass);
            title.setTextColor(Color.parseColor("#F3F4F6"));
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            root.addView(title);

            if (topLoc.length() > 0) {
                TextView loc = new TextView(this);
                loc.setText("at " + topLoc);
                loc.setTextColor(Color.parseColor("#7AB8FF"));
                loc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                loc.setTypeface(Typeface.MONOSPACE);
                LinearLayout.LayoutParams locLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                locLp.topMargin = dp(4);
                root.addView(loc, locLp);
            }

            if (message.length() > 0) {
                TextView msgView = new TextView(this);
                msgView.setText(message);
                msgView.setTextColor(Color.parseColor("#FF8E8E"));
                msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                msgView.setTextIsSelectable(true);
                LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                msgLp.topMargin = dp(8);
                root.addView(msgView, msgLp);
            }

            // Stack trace card
            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setColor(Color.parseColor("#181B22"));
            cardBg.setCornerRadius(dp(10));
            cardBg.setStroke(dp(1), Color.parseColor("#2A2F3A"));

            ScrollView vScroll = new ScrollView(this);
            vScroll.setBackgroundDrawable(cardBg);
            HorizontalScrollView hScroll = new HorizontalScrollView(this);
            TextView traceView = new TextView(this);
            traceView.setText(trace.length() > 0 ? trace : excClass);
            traceView.setTextColor(Color.parseColor("#C9D1D9"));
            traceView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            traceView.setTypeface(Typeface.MONOSPACE);
            traceView.setPadding(dp(12), dp(12), dp(12), dp(12));
            traceView.setTextIsSelectable(true);
            hScroll.addView(traceView);
            vScroll.addView(hScroll);

            LinearLayout.LayoutParams traceLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            );
            traceLp.topMargin = dp(14);
            traceLp.bottomMargin = dp(14);
            root.addView(vScroll, traceLp);

            // Primary action: Open in Code Assist
            Button openIde = makeButton("Open in Code Assist", "#2563EB", "#FFFFFF");
            openIde.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    openInCodeAssist(pkg, crashJson);
                }
            });
            LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            openLp.bottomMargin = dp(8);
            root.addView(openIde, openLp);

            // Secondary row: Copy Trace + Restart App
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            final String fullReport = (isLaunch ? "[LAUNCH CRASH] " : "[CRASH] ")
                + excClass + (message.length() > 0 ? ": " + message : "")
                + (topLoc.length() > 0 ? "\nLocation: " + topLoc : "")
                + "\n\n" + trace;

            Button copyBtn = makeButton("Copy Trace", "#272C36", "#E5E7EB");
            copyBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        Object cm = getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm instanceof ClipboardManager) {
                            ((ClipboardManager) cm).setPrimaryClip(ClipData.newPlainText("Crash Trace", fullReport));
                            Toast.makeText(IdeCrashActivity.this, "Crash trace copied", Toast.LENGTH_SHORT).show();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            LinearLayout.LayoutParams halfLp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            halfLp1.rightMargin = dp(6);
            row.addView(copyBtn, halfLp1);

            Button restartBtn = makeButton("Restart App", "#272C36", "#E5E7EB");
            restartBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    restartHostApp(pkg);
                }
            });
            LinearLayout.LayoutParams halfLp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            halfLp2.leftMargin = dp(6);
            row.addView(restartBtn, halfLp2);

            root.addView(row);

            TextView hint = new TextView(this);
            hint.setText("Debug-only crash screen from RebyB Code Assist (no ADB required).");
            hint.setTextColor(Color.parseColor("#6B7280"));
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            hint.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            hintLp.topMargin = dp(10);
            root.addView(hint, hintLp);

            setContentView(root);
        } catch (Throwable ignored) {
            finish();
        }
    }

    private void openInCodeAssist(String pkg, String crashJson) {
        try {
            Intent openIntent = new Intent(IdeLogBridge.OPEN_CRASH_ACTION);
            ResolveInfo sinkRi = getPackageManager().resolveService(new Intent(IdeLogBridge.SINK_ACTION), 0);
            if (sinkRi != null && sinkRi.serviceInfo != null) {
                openIntent.setPackage(sinkRi.serviceInfo.packageName);
            }
            openIntent.putExtra(IdeLogBridge.EXTRA_PACKAGE_NAME, pkg);
            openIntent.putExtra(IdeLogBridge.EXTRA_CRASH_JSON, crashJson);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(openIntent);
        } catch (Throwable t) {
            Toast.makeText(this, "Could not open RebyB Code Assist", Toast.LENGTH_SHORT).show();
        }
    }

    private void restartHostApp(String pkg) {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivity(launch);
            }
        } catch (Throwable ignored) {
        } finally {
            finish();
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    private Button makeButton(String label, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgHex));
        bg.setCornerRadius(dp(8));
        b.setBackgroundDrawable(bg);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        return b;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()
        ));
    }

    private static String safe(String s, String fallback) {
        return s != null ? s : fallback;
    }
}
