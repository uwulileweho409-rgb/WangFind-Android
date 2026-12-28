package com.wangfind.android.ops;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Opt-in, hosted SDK emulators only. The external cache belongs to this app. */
@RunWith(AndroidJUnit4.class)
public final class NominalFileDeviceTest {
    private Instrumentation runner;
    private Context app;

    @Before public void requireSyntheticEmulator() throws IOException {
        assumeTrue("Enable with -e wfNominal true",
            "true".equals(InstrumentationRegistry.getArguments().getString("wfNominal")));
        assertTrue(Build.VERSION.SDK_INT == 26 || Build.VERSION.SDK_INT == 31);
        assertTrue("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        assertTrue(Build.PRODUCT.startsWith("sdk") && Build.FINGERPRINT.contains("/sdk"));
        assertTrue(Arrays.asList(Build.SUPPORTED_ABIS).contains("x86_64"));
        runner = InstrumentationRegistry.getInstrumentation();
        ParcelFileDescriptor property = runner.getUiAutomation()
            .executeShellCommand("getprop ro.kernel.qemu");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(property), StandardCharsets.UTF_8))) {
            assertEquals("1", reader.readLine());
            assertNull(reader.readLine());
        }
        app = runner.getTargetContext();
        assertEquals("com.wangfind.android", app.getPackageName());
    }

    private void report(String scope, File ownCache) throws IOException {
        assertNotNull("App cache is unavailable", ownCache);
        String result = NominalFileContract.run(ownCache);
        Bundle payload = new Bundle();
        payload.putString("stream", "WF_NOMINAL api=" + Build.VERSION.SDK_INT +
            " scope=" + scope + " " + result + "\n");
        runner.sendStatus(2, payload);
    }

    @Test public void privateCache() throws IOException {
        report("private", app.getCacheDir());
    }

    @Test public void appExternalCache() throws IOException {
        File cache = app.getExternalCacheDir();
        assertNotNull("App external cache is unavailable", cache);
        assertTrue("Emulated app cache required", Environment.isExternalStorageEmulated(cache));
        report("app_external_emulated", cache);
    }
}
