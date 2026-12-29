package com.wangfind.android.benchmark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Debug;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Drives the optimized target without linking the test APK against Kotlin or Compose symbols. */
@RunWith(AndroidJUnit4.class)
@SuppressWarnings("deprecation") // API 31 requires recycling accessibility nodes.
public final class MeasureRenderDeviceTest {
    private static final String[][] QUERIES = {
        {"initials", "bysj"}, {"frequent", "资料"}, {"polyphone", "cqyh"},
        {"latin", "Document"}, {"pinyin", "biyesheji"}, {"hanzi", "概率"}
    };
    private static final String[] METRICS = {
        "dispatch", "queue", "load", "read", "project", "prepare", "return_main",
        "layout_draw", "ready", "draw", "commit", "present"
    };
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();

    @Test public void inputToPopulatedFrame() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        for (String flag : new String[]{"wfRender", "wfMeasure", "wfDedicatedAvd"}) {
            assertEquals("Explicit opt-in required for " + flag, "true", args.getString(flag));
        }
        UiAutomation automation = instrumentation.getUiAutomation();
        assertNotNull(automation);
        ParcelFileDescriptor property = automation.executeShellCommand("getprop ro.kernel.qemu");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(property), StandardCharsets.UTF_8))) {
            assertEquals("A dedicated emulator is required", "1", reader.readLine());
        }
        Set<Integer> sizes = new LinkedHashSet<>();
        for (String value : args.getString("wfSizes", "10000,100000,500000").split(",", -1)) {
            int n = Integer.parseInt(value.trim());
            assertTrue(n == 512 || n == 10000 || n == 100000 || n == 500000);
            sizes.add(n);
        }
        for (int n : sizes) {
            int repeats = Integer.parseInt(args.getString("wfRenderRepeats", n == 512 ? "2" : "21"));
            assertTrue(repeats >= 1 && repeats <= 100);
            benchmark(args, n, repeats);
        }
    }

    private void report(String line) {
        Bundle status = new Bundle();
        status.putString("stream", "WF_RENDER " + line + "\n");
        instrumentation.sendStatus(2, status);
    }

    private void benchmark(Bundle args, int n, int repeats) {
        Map<String, List<Bundle>> samples = new LinkedHashMap<>();
        Map<String, List<Bundle>> memory = new LinkedHashMap<>();
        try (MeasureRenderBridge bridge = new MeasureRenderBridge(context, args, n)) {
            report(bridge.prepare(repeats));
            Intent intent = Intent.makeMainActivity(new ComponentName(context, "androidx.activity.ComponentActivity"));
            try (ActivityScenario<Activity> activity = ActivityScenario.launch(intent)) {
                activity.onActivity(bridge::attach);
                findNode(null).recycle();
                activity.onActivity(owner -> {
                    View view = owner.getWindow().getDecorView();
                    assertTrue(owner.hasWindowFocus() && view.isHardwareAccelerated());
                    report("kind=window n=" + n + " width=" + view.getWidth() + " height=" + view.getHeight()
                            + " hardware_accel=true refresh_hz=" + view.getDisplay().getRefreshRate());
                });
                for (int round = -2; round < repeats; round++) {
                    for (String[] query : QUERIES) {
                        AccessibilityNodeInfo field = findNode(null);
                        try {
                            Bundle text = new Bundle();
                            text.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query[1]);
                            bridge.startSearch(query[0], query[1]);
                            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, text));
                        } finally {
                            field.recycle();
                        }
                        observe(bridge, query[0], round, samples);
                    }
                    if (round >= 0) recordMemory("search", memory);
                }
                for (int round = -2; round < repeats; round++) {
                    for (String key : new String[]{"indexed", "live"}) {
                        boolean live = key.equals("live");
                        activity.onActivity(owner -> bridge.folder(live));
                        observe(bridge, key, round, samples);
                    }
                    if (round >= 0) recordMemory("directories", memory);
                }
            }
            assertEquals(QUERIES.length + 2, samples.size());
            assertEquals(2, memory.size());
            samples.forEach((key, values) -> summary(n, repeats, key, values, false));
            memory.forEach((key, values) -> summary(n, repeats, key, values, true));
            String[] numeric = bridge.numericSearch(repeats);
            assertEquals(2, numeric.length);
            for (String line : numeric) {
                Bundle status = new Bundle();
                status.putString("stream", "WF_NUMERIC " + line + "\n");
                instrumentation.sendStatus(2, status);
            }
        }
    }

    private void observe(MeasureRenderBridge bridge, String key, int round, Map<String, List<Bundle>> samples) {
        Bundle result = bridge.awaitSample();
        // Outside the timer, require a visible first result even during warmup.
        String expected = result.getString("firstStem");
        assertTrue(expected != null && !expected.isEmpty());
        findNode(expected).recycle();
        result.remove("firstStem");
        if (round >= 0) {
            List<Bundle> series = samples.computeIfAbsent(key, ignored -> new ArrayList<>());
            if (!series.isEmpty()) assertEquals(series.get(0).getInt("rows"), result.getInt("rows"));
            series.add(result);
        }
    }

    private void recordMemory(String key, Map<String, List<Bundle>> memory) {
        instrumentation.waitForIdleSync();
        Runtime runtime = Runtime.getRuntime();
        Bundle values = new Bundle();
        values.putLong("pss", Debug.getPss());
        values.putLong("heap", (runtime.totalMemory() - runtime.freeMemory()) / 1024);
        values.putLong("native", Debug.getNativeHeapAllocatedSize() / 1024);
        memory.computeIfAbsent(key, ignored -> new ArrayList<>()).add(values);
    }

    private boolean matches(AccessibilityNodeInfo node, String expected) {
        if (expected == null) {
            return node.isEditable() && node.isEnabled() && node.getActionList().stream()
                    .anyMatch(action -> action.getId() == AccessibilityNodeInfo.ACTION_SET_TEXT);
        }
        CharSequence text = node.getText();
        CharSequence description = node.getContentDescription();
        return (text != null && text.toString().contains(expected))
                || (description != null && description.toString().contains(expected));
    }

    private AccessibilityNodeInfo findNode(String expected) {
        long end = SystemClock.elapsedRealtime() + 10000;
        UiAutomation automation = instrumentation.getUiAutomation();
        String target = context.getPackageName();
        while (SystemClock.elapsedRealtime() < end) {
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            if (root != null) queue.add(root);
            try {
                int visited = 0;
                while (!queue.isEmpty() && visited++ < 512) {
                    AccessibilityNodeInfo node = queue.removeFirst();
                    boolean keep = false;
                    try {
                        if (node.getPackageName() == null || !target.contentEquals(node.getPackageName())) continue;
                        if (node.isVisibleToUser() && matches(node, expected)) {
                            keep = true;
                            return node;
                        }
                        for (int i = 0; i < node.getChildCount(); i++) {
                            AccessibilityNodeInfo child = node.getChild(i);
                            if (child != null) queue.add(child);
                        }
                    } finally {
                        if (!keep) node.recycle();
                    }
                }
            } finally {
                queue.forEach(AccessibilityNodeInfo::recycle);
            }
            SystemClock.sleep(16);
        }
        throw new AssertionError("Missing accessible editor or first result in the synthetic Activity");
    }

    private void summary(int n, int repeats, String key, List<Bundle> samples, boolean memory) {
        assertEquals(repeats, samples.size());
        StringBuilder line = new StringBuilder(memory
                ? "kind=memory n=" + n + " phase=" + key + " samples=" + repeats
                : "kind=latency n=" + n + " case=" + key + " frame=hardware_commit samples=" + repeats
                        + " rows=" + samples.get(0).getInt("rows"));
        for (String metric : memory ? new String[]{"pss", "heap", "native"} : METRICS) {
            long[] values = new long[repeats];
            StringBuilder series = new StringBuilder();
            for (int i = 0; i < repeats; i++) {
                assertTrue(samples.get(i).containsKey(metric));
                values[i] = samples.get(i).getLong(metric);
                if (i > 0) series.append(',');
                series.append(values[i]);
            }
            if (!memory) report("kind=series n=" + n + " case=" + key + " metric=" + metric + " ns=" + series);
            // Preserve the round order above, then calculate the nearest rank for each metric.
            Arrays.sort(values);
            for (int p : new int[]{50, 95}) {
                long value = values[(repeats * p + 99) / 100 - 1];
                line.append(' ').append(metric).append("_p").append(p);
                if (memory) line.append("_kib=").append(value);
                else line.append("_ms=").append(String.format(Locale.ROOT, "%.3f", value / 1e6));
            }
            if (memory) line.append(' ').append(metric).append("_max_kib=").append(values[repeats - 1]);
        }
        report(line.toString());
    }
}
